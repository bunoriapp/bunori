package com.halovoid.bunori.data.indexing

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import com.halovoid.bunori.data.db.AppDatabase
import com.halovoid.bunori.data.db.dao.DownloadDao
import com.halovoid.bunori.data.db.entities.DownloadEntity
import com.halovoid.bunori.data.repository.StorageFileInfo
import com.halovoid.bunori.data.repository.StorageRepository
import com.halovoid.bunori.data.scheduler.jobs.MaintenanceActivity
import com.halovoid.bunori.data.scheduler.jobs.MaintenanceScheduler
import com.halovoid.bunori.domain.models.Chapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/*
Indexing hierarchy (one-way):
  1. Chapter .html.gz header (<!--bunori:{...}-->) -> self-describing source of truth
  2. novels/<folder>/metadata.json               -> fast per-novel manifest cache
  3. Room `downloads` table                        -> runtime queryable index

No global novels/metadata.json is required: operations list novels/ directly.
*/

@Serializable
data class NovelMetadata(
    val name: String = "",
    val url: String = "",
    @SerialName("chapter_cnt") val chapterCnt: Int = 0,
    val chapters: List<ChapterMetadata> = emptyList()
)

@Serializable
data class ChapterMetadata(
    val index: Int = 0,
    val url: String = "",
    val loc: String = "",
    val title: String = "",
    val source: String = "Not Provided"
)

data class RebuildResult(
    val novels: Int,
    val chapters: Int,
    val skipped: Int
)

private data class ResolvedChapterFile(
    val fileInfo: StorageFileInfo,
    val relPath: String,
    val metadata: ChapterMetadata,
    val needsHeaderStamp: Boolean
)

class StorageIndexManager private constructor(
    private val context: Context,
    private val storRepo: StorageRepository = StorageRepository.getInstance(context),
    private val downloadDao: DownloadDao = AppDatabase.getDatabase(context).downloadDao()
) {
    private val folderLocks = ConcurrentHashMap<String, Mutex>()

    private fun folderLock(folderName: String): Mutex =
        folderLocks.computeIfAbsent(folderName) { Mutex() }

    @SuppressLint("StaticFieldLeak")
    companion object {
        private const val TAG = "StorageIndexManager"
        private const val ROOT_NOVELS_DIR = "novels"
        private const val MANIFEST_NAME = "metadata.json"

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: StorageIndexManager? = null

        fun getInstance(context: Context): StorageIndexManager {
            val current = instance
            if (current != null) return current

            synchronized(this) {
                if (instance == null) {
                    instance = StorageIndexManager(context.applicationContext)
                }
                return instance!!
            }
        }
    }

    suspend fun getReg(path: String): String? = withContext(Dispatchers.IO) {
        val uri = storRepo.relativeToUri(path) ?: return@withContext null
        try {
            val stream = storRepo.openInputStream(uri) ?: return@withContext null
            stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read $path", e)
            null
        }
    }

    suspend fun saveReg(path: String, content: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val bytes = content.toByteArray(Charsets.UTF_8)
            val uri = storRepo.relativeToUri(path)
            if (uri != null) {
                return@withContext storRepo.write(uri, bytes)
            }
            val parentPath = path.substringBeforeLast('/', "")
            val fileName = path.substringAfterLast('/')
            val parentUri = storRepo.ensureDirectory(parentPath) ?: return@withContext false
            storRepo.createFile(parentUri, fileName, "application/json", bytes) != null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save $path", e)
            false
        }
    }

    suspend fun createRegBak(path: String): Boolean = withContext(Dispatchers.IO) {
        val content = getReg(path) ?: return@withContext false
        saveReg("$path.bak", content)
    }

    /**
     * Rebuilds per-novel metadata.json manifests from chapter file headers,
     * falling back to existing manifests and exact-path DB entries for legacy
     * headerless files. Does not drop folders when the DB is empty.
     */
    suspend fun forceRebuildIndex(
        onProgress: (current: Int, total: Int, name: String) -> Unit = { _, _, _ -> }
    ): RebuildResult = withContext(Dispatchers.IO) {
        if (!MaintenanceScheduler.acquire(MaintenanceActivity.INDEXING)) {
            return@withContext RebuildResult(0, 0, 0)
        }
        try {
            val novelsUri = storRepo.relativeToUri(ROOT_NOVELS_DIR)
                ?: return@withContext RebuildResult(0, 0, 0)
            val novelFolders = storRepo.listChildren(novelsUri).filter { it.isDirectory }
            val totalFolders = novelFolders.size

            // Exact path map for legacy headerless files (O(1), zero cross-novel collisions)
            val downloadsByLoc = downloadDao.getAllDownloads()
                .associateBy { it.fileLocation.trimStart('/') }

            var skippedFiles = 0

            for ((foldIdx, folder) in novelFolders.withIndex()) {
                val folderName = folder.name
                folderLock(folderName).withLock {
                    val chaptersDir = storRepo.listChildren(folder.uri)
                        .find { it.isDirectory && it.name == "chapters" }
                        ?: return@withLock

                    val chapterFiles = storRepo.listChildren(chaptersDir.uri)
                        .filter { !it.isDirectory && it.name.endsWith(".gz") }
                    if (chapterFiles.isEmpty()) return@withLock

                    val manifestPath = "$ROOT_NOVELS_DIR/$folderName/$MANIFEST_NAME"
                    val existingManifest = readManifest(manifestPath)
                    val existingByLoc = existingManifest?.chapters
                        ?.associateBy { it.loc.trimStart('/') }
                        .orEmpty()

                    val resolved = mutableListOf<ResolvedChapterFile>()
                    val headerNovelUrls = mutableListOf<String>()
                    val headerNovelTitles = mutableListOf<String>()
                    val dbNovelUrls = mutableListOf<String>()
                    val dbNovelTitles = mutableListOf<String>()
                    var folderUnresolved = 0

                    for ((chIdx, chapterFile) in chapterFiles.withIndex()) {
                        val relPath = "$ROOT_NOVELS_DIR/$folderName/chapters/${chapterFile.name}"
                        if (chIdx % 5 == 0 || chIdx == chapterFiles.lastIndex) {
                            val label = existingManifest?.name?.ifBlank { folderName } ?: folderName
                            onProgress(foldIdx + 1, totalFolders, "$label (${chIdx + 1}/${chapterFiles.size})")
                        }

                        val header = readFirstLineGzip(chapterFile.uri)?.let { decodeChapterHeader(it) }
                        if (header != null) {
                            if (header.novelUrl.isNotBlank()) headerNovelUrls.add(header.novelUrl)
                            if (header.novelTitle.isNotBlank()) headerNovelTitles.add(header.novelTitle)
                            resolved.add(
                                ResolvedChapterFile(
                                    fileInfo = chapterFile,
                                    relPath = relPath,
                                    metadata = ChapterMetadata(
                                        index = header.index,
                                        url = header.url,
                                        loc = relPath,
                                        title = header.title,
                                        source = header.source
                                    ),
                                    needsHeaderStamp = false
                                )
                            )
                            continue
                        }

                        val existingEntry = existingByLoc[relPath]?.takeIf { it.url.isNotBlank() }
                        if (existingEntry != null) {
                            resolved.add(
                                ResolvedChapterFile(
                                    fileInfo = chapterFile,
                                    relPath = relPath,
                                    metadata = existingEntry.copy(loc = relPath),
                                    needsHeaderStamp = true
                                )
                            )
                            continue
                        }

                        val dbEntry = downloadsByLoc[relPath]
                        if (dbEntry != null && dbEntry.chapterUrl.isNotBlank()) {
                            if (dbEntry.novelUrl.isNotBlank()) dbNovelUrls.add(dbEntry.novelUrl)
                            if (dbEntry.novelTitle.isNotBlank()) dbNovelTitles.add(dbEntry.novelTitle)
                            resolved.add(
                                ResolvedChapterFile(
                                    fileInfo = chapterFile,
                                    relPath = relPath,
                                    metadata = ChapterMetadata(
                                        index = dbEntry.chapterIndex,
                                        url = dbEntry.chapterUrl,
                                        loc = relPath,
                                        title = dbEntry.chapterTitle,
                                        source = dbEntry.scanlationSource.ifBlank { "Not Provided" }
                                    ),
                                    needsHeaderStamp = true
                                )
                            )
                            continue
                        }

                        folderUnresolved++
                    }

                    val novelUrl = mostFrequent(headerNovelUrls)
                        ?: existingManifest?.url?.takeIf { it.isNotBlank() }
                        ?: mostFrequent(dbNovelUrls)

                    if (novelUrl.isNullOrBlank()) {
                        // Never wipe an existing manifest or guess identity from another novel
                        skippedFiles += chapterFiles.size
                        return@withLock
                    }

                    skippedFiles += folderUnresolved
                    if (resolved.isEmpty()) return@withLock

                    val novelTitle = mostFrequent(headerNovelTitles)
                        ?: existingManifest?.name?.takeIf { it.isNotBlank() }
                        ?: mostFrequent(dbNovelTitles)
                        ?: folderName

                    // Backfill v2 headers into legacy headerless files so future rebuilds don't need the DB
                    for (item in resolved) {
                        if (!item.needsHeaderStamp) continue
                        val header = ChapterFileHeader(
                            novelUrl = novelUrl,
                            novelTitle = novelTitle,
                            url = item.metadata.url,
                            index = item.metadata.index,
                            title = item.metadata.title,
                            source = item.metadata.source
                        )
                        stampHeaderIntoFile(item.fileInfo, header)
                    }

                    val sortedChapters = resolved.map { it.metadata }
                        .sortedWith(compareBy({ it.index }, { it.loc }))

                    val novelMeta = NovelMetadata(
                        name = novelTitle,
                        url = novelUrl,
                        chapterCnt = sortedChapters.size,
                        chapters = sortedChapters
                    )

                    createRegBak(manifestPath)
                    saveReg(manifestPath, PrettyIndexJson.encodeToString(novelMeta))
                }
            }

            val (novels, chapters) = reIndexInternal(onProgress)
            RebuildResult(novels = novels, chapters = chapters, skipped = skippedFiles)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to force rebuild index", e)
            RebuildResult(0, 0, 0)
        } finally {
            MaintenanceScheduler.release(MaintenanceActivity.INDEXING)
        }
    }

    suspend fun checkIndex(
        onProgress: (current: Int, total: Int, status: String) -> Unit = { _, _, _ -> }
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (!MaintenanceScheduler.acquire(MaintenanceActivity.INDEXING)) {
            return@withContext Pair(0, 0)
        }
        try {
            val novelsUri = storRepo.relativeToUri(ROOT_NOVELS_DIR)
                ?: return@withContext Pair(0, 0)
            val novelFolders = storRepo.listChildren(novelsUri).filter { it.isDirectory }
            val total = novelFolders.size

            var succLocs = 0
            var failLocs = 0

            for ((idx, folder) in novelFolders.withIndex()) {
                val manifestPath = "$ROOT_NOVELS_DIR/${folder.name}/$MANIFEST_NAME"
                val manifest = readManifest(manifestPath)
                if (manifest == null) {
                    onProgress(idx + 1, total, "${folder.name}: $succLocs found, $failLocs missing")
                    continue
                }

                val chaptersDir = storRepo.listChildren(folder.uri)
                    .find { it.isDirectory && it.name == "chapters" }
                val existingChapterNames = if (chaptersDir != null) {
                    storRepo.listChildren(chaptersDir.uri)
                        .filter { !it.isDirectory }
                        .mapTo(HashSet()) { it.name }
                } else {
                    emptySet()
                }

                val expectedPrefix = "$ROOT_NOVELS_DIR/${folder.name}/chapters/"
                for (chapter in manifest.chapters) {
                    val normLoc = chapter.loc.trimStart('/')
                    val exists = if (normLoc.startsWith(expectedPrefix)) {
                        normLoc.removePrefix(expectedPrefix) in existingChapterNames
                    } else {
                        val uri = storRepo.relativeToUri(normLoc)
                        uri != null && storRepo.exists(uri)
                    }
                    if (exists) succLocs++ else failLocs++
                }
                onProgress(idx + 1, total, "${manifest.name}: $succLocs found, $failLocs missing")
            }

            Pair(succLocs, failLocs)
        } finally {
            MaintenanceScheduler.release(MaintenanceActivity.INDEXING)
        }
    }

    /**
     * Syncs Room downloads table from per-novel metadata.json manifests.
     * Pass [bypassLock] = true only when caller already holds an exclusive
     * maintenance lock (e.g. RestoreService holding MaintenanceActivity.RESTORE).
     */
    suspend fun reIndex(
        bypassLock: Boolean = false,
        onProgress: (current: Int, total: Int, novelName: String) -> Unit = { _, _, _ -> }
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (!bypassLock && !MaintenanceScheduler.acquire(MaintenanceActivity.INDEXING)) {
            return@withContext Pair(0, 0)
        }
        try {
            reIndexInternal(onProgress)
        } finally {
            if (!bypassLock) {
                MaintenanceScheduler.release(MaintenanceActivity.INDEXING)
            }
        }
    }

    private suspend fun reIndexInternal(
        onProgress: (current: Int, total: Int, novelName: String) -> Unit = { _, _, _ -> }
    ): Pair<Int, Int> {
        val novelsUri = storRepo.relativeToUri(ROOT_NOVELS_DIR) ?: return Pair(0, 0)
        val novelFolders = storRepo.listChildren(novelsUri).filter { it.isDirectory }

        var totalNovels = 0
        var totalChapters = 0
        val total = novelFolders.size
        val validChapterLocations = HashSet<String>()

        for ((idx, folder) in novelFolders.withIndex()) {
            val manifest = readManifest("$ROOT_NOVELS_DIR/${folder.name}/$MANIFEST_NAME") ?: continue
            if (manifest.url.isBlank()) continue

            onProgress(idx + 1, total, manifest.name.ifBlank { folder.name })

            val synced = syncManifestToDb(manifest)
            if (synced > 0) {
                for (ch in manifest.chapters) {
                    if (ch.url.isNotBlank()) validChapterLocations.add(ch.loc.trimStart('/'))
                }
                totalChapters += synced
                totalNovels++
            }
        }

        // Remove stale DB entries only when their file genuinely does not exist on storage
        try {
            val currentDbDownloads = downloadDao.getAllDownloads()
            for (item in currentDbDownloads) {
                if (item.isCache) continue
                val normLoc = item.fileLocation.trimStart('/')
                if (normLoc !in validChapterLocations) {
                    val fileUri = storRepo.relativeToUri(normLoc)
                    if (fileUri == null || !storRepo.exists(fileUri)) {
                        downloadDao.deleteDownloadById(item.id)
                    }
                }
            }
        } catch (_: Exception) {}

        return Pair(totalNovels, totalChapters)
    }

    suspend fun recordDownload(
        novelUrl: String,
        novelTitle: String,
        crawlerName: String,
        chapter: Chapter,
        fileLocation: String
    ) = withContext(Dispatchers.IO) {
        try {
            val normLoc = fileLocation.trimStart('/')
            val dirName = normLoc.removePrefix("$ROOT_NOVELS_DIR/").substringBefore('/')
            if (dirName.isBlank()) return@withContext

            folderLock(dirName).withLock {
                val manifestPath = "$ROOT_NOVELS_DIR/$dirName/$MANIFEST_NAME"
                val existing = readManifest(manifestPath)
                val chapters = existing?.chapters?.toMutableList() ?: mutableListOf()

                val chapterItem = ChapterMetadata(
                    index = chapter.index,
                    url = chapter.url,
                    loc = normLoc,
                    title = chapter.title,
                    source = chapter.scanlationSource.ifBlank { crawlerName }
                )

                val existingIdx = chapters.indexOfFirst { it.url == chapter.url || it.loc == normLoc }
                if (existingIdx >= 0) {
                    chapters[existingIdx] = chapterItem
                } else {
                    chapters.add(chapterItem)
                }

                chapters.sortWith(compareBy({ it.index }, { it.loc }))

                val updated = NovelMetadata(
                    name = novelTitle.ifBlank { existing?.name.orEmpty() },
                    url = novelUrl.ifBlank { existing?.url.orEmpty() },
                    chapterCnt = chapters.size,
                    chapters = chapters
                )
                saveReg(manifestPath, PrettyIndexJson.encodeToString(updated))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to record download", e)
        }
    }

    suspend fun removeDownload(
        fileLocation: String,
        chapterUrl: String
    ) = withContext(Dispatchers.IO) {
        try {
            val normLoc = fileLocation.trimStart('/')
            val dirName = normLoc.removePrefix("$ROOT_NOVELS_DIR/").substringBefore('/')
            if (dirName.isBlank()) return@withContext

            folderLock(dirName).withLock {
                val manifestPath = "$ROOT_NOVELS_DIR/$dirName/$MANIFEST_NAME"
                val existing = readManifest(manifestPath) ?: return@withLock
                val filtered = existing.chapters.filterNot {
                    it.url == chapterUrl || it.loc.trimStart('/') == normLoc
                }
                if (filtered.size == existing.chapters.size) return@withLock

                val updated = existing.copy(
                    chapterCnt = filtered.size,
                    chapters = filtered
                )
                saveReg(manifestPath, PrettyIndexJson.encodeToString(updated))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove download from index", e)
        }
    }

    suspend fun reindexNovel(novelUrl: String): Int = withContext(Dispatchers.IO) {
        val novelsUri = storRepo.relativeToUri(ROOT_NOVELS_DIR) ?: return@withContext 0
        val novelFolders = storRepo.listChildren(novelsUri).filter { it.isDirectory }
        var totalSynced = 0

        for (folder in novelFolders) {
            val manifest = readManifest("$ROOT_NOVELS_DIR/${folder.name}/$MANIFEST_NAME") ?: continue
            if (manifest.url == novelUrl) {
                totalSynced += syncManifestToDb(manifest)
            }
        }
        totalSynced
    }

    private suspend fun syncManifestToDb(manifest: NovelMetadata): Int {
        if (manifest.url.isBlank()) return 0
        val entities = manifest.chapters
            .filter { it.url.isNotBlank() }
            .distinctBy { it.url }
            .map { ch ->
                DownloadEntity(
                    id = 0,
                    novelUrl = manifest.url,
                    chapterUrl = ch.url,
                    fileLocation = ch.loc.trimStart('/'),
                    chapterIndex = ch.index,
                    chapterTitle = ch.title.ifBlank { "Chapter ${ch.index}" },
                    scanlationSource = ch.source.ifBlank { "Not Provided" },
                    novelTitle = manifest.name,
                    isCache = false,
                    expirationTime = null
                )
            }

        if (entities.isNotEmpty()) {
            downloadDao.upsertDownloadsByUrl(manifest.url, entities)
        }
        return entities.size
    }

    private suspend fun readManifest(path: String): NovelMetadata? {
        val content = getReg(path) ?: return null
        return try {
            PrettyIndexJson.decodeFromString<NovelMetadata>(content)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readFirstLineGzip(uri: android.net.Uri): String? {
        val stream = storRepo.openInputStream(uri) ?: return null
        return try {
            stream.use { raw ->
                GZIPInputStream(raw).bufferedReader(Charsets.UTF_8).use { it.readLine() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun stampHeaderIntoFile(fileInfo: StorageFileInfo, header: ChapterFileHeader) {
        val stream = storRepo.openInputStream(fileInfo.uri) ?: return
        val content = try {
            stream.use { raw ->
                GZIPInputStream(raw).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        } catch (_: Exception) {
            return
        }

        val updated = prependChapterHeader(content, header)
        val byteOutput = ByteArrayOutputStream()
        GZIPOutputStream(byteOutput).use { gz ->
            gz.write(updated.toByteArray(Charsets.UTF_8))
        }
        if (!storRepo.write(fileInfo.uri, byteOutput.toByteArray())) {
            Log.w(TAG, "Failed to stamp header into ${fileInfo.name}")
        }
    }

    private fun mostFrequent(values: List<String>): String? {
        if (values.isEmpty()) return null
        return values.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
    }
}
