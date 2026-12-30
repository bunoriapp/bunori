package com.halovoid.bunori.data.handlers

import androidx.core.net.toUri
import com.halovoid.bunori.api.core.crawler.Crawler
import com.halovoid.bunori.api.core.crawler.CrawlerFactory
import com.halovoid.bunori.api.core.network.interceptor.CloudflareBypassException
import com.halovoid.bunori.data.db.entities.TaskEntity
import com.halovoid.bunori.data.handlers.utility.parsedMetadata
import com.halovoid.bunori.data.indexing.ChapterFileHeader
import com.halovoid.bunori.data.indexing.StorageIndexManager
import com.halovoid.bunori.data.indexing.buildChapterFileName
import com.halovoid.bunori.data.indexing.prependChapterHeader
import com.halovoid.bunori.data.repository.ChapterRepository
import com.halovoid.bunori.data.repository.DownloadRepository
import com.halovoid.bunori.data.repository.NovelRepository
import com.halovoid.bunori.data.repository.StorageRepository
import com.halovoid.bunori.data.scheduler.jobs.JobHandler
import com.halovoid.bunori.data.scheduler.jobs.JobResult
import com.halovoid.bunori.domain.models.Chapter
import com.halovoid.bunori.domain.models.Download
import com.halovoid.bunori.utils.Logger
import com.halovoid.bunori.wasm.WamrHttpBridge
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class ChapterHandler(
    private val chapterRepository: ChapterRepository,
    private val storageRepository: StorageRepository,
    private val crawlerFactory: CrawlerFactory,
    private val downloadRepository: DownloadRepository,
    private val novelRepository: NovelRepository,
    private val storageIndexManager: StorageIndexManager? = null
) : JobHandler {
    override suspend fun handle(task: TaskEntity): JobResult {
        val metadata = task.parsedMetadata
        val chapterId = metadata.chapterId
            ?: return JobResult.Failure(Exception("Failure to complete request: missing chapter ID"))

        val chapter = try {
            chapterRepository.getChapterById(chapterId)
        } catch (e: Exception) {
            return JobResult.Failure(Exception("Chapter not found for ID: $chapterId", e))
        }

        val chapterSource = chapter.scanlationSource.takeIf {
            it.isNotBlank() && it != "NotProvided" && it != "Not Provided"
        }
        val crawlerName = chapterSource
            ?: metadata.crawlerName?.takeIf { it.isNotBlank() }
            ?: return JobResult.Failure(Exception("No Crawler Found"), isRecoverable = false)

        val crawler = crawlerFactory.getCrawler(crawlerName)
            ?: metadata.crawlerName?.let { crawlerFactory.getCrawler(it) }
            ?: return JobResult.Failure(Exception("Extension not installed: $crawlerName"), isRecoverable = false)

        val novel = novelRepository.getNovelByUrl(chapter.novelUrl)
        val novelTitle = novel?.title ?: "Novel"

        // Cache Promotion: Check if valid cached version is already available locally
        val existingDownload = downloadRepository.getDownload(chapter.novelUrl, chapter.url)
        if (existingDownload != null) {
            if (!existingDownload.isCache) {
                // it's like saying the thing is in the download still I am redownloading
                // I don't know how and since its there and is not a cache I consider it downloaded
                return JobResult.Success
            }
            val now = System.currentTimeMillis()
            val isExpired = existingDownload.expirationTime?.let { it < now } ?: false
            if (!isExpired) {
                val cachedContent = try {
                    storageRepository.read(existingDownload.fileLocation.toUri()) // cached file location is stored as direct String URI no need to convert
                } catch (_: Exception) {
                    null
                }

                if (!cachedContent.isNullOrBlank() && cachedContent.trim().length > 50) {
                    val relativeLocation = saveChapterFile(
                        crawler = crawler,
                        novelTitle = novelTitle,
                        chapter = chapter,
                        rawContent = cachedContent
                    )

                    downloadRepository.saveDownload(
                        existingDownload.copy(
                            fileLocation = relativeLocation,
                            isCache = false,
                            expirationTime = null,
                            downloadedAt = System.currentTimeMillis()
                        )
                    )

                    try {
                        storageIndexManager?.recordDownload(
                            novelUrl = chapter.novelUrl,
                            novelTitle = novelTitle,
                            crawlerName = crawlerName,
                            chapter = chapter,
                            fileLocation = relativeLocation
                        )
                    } catch (ex: Exception) {
                        Logger.e("ChapterHandler: Failed to record cache promotion in storage index", ex)
                    }

                    android.util.Log.e("ChapterHandler", "Cache promotion SUCCESS: saved to $relativeLocation")
                    return JobResult.Success
                }
            }
        }

        val targetUrl = task.url?.takeIf { it.isNotBlank() } ?: return JobResult.Failure(Exception("No valid URL found for chapter ${chapter.title}"))

        return try {
            val fileLocation = loadAndSaveFile(targetUrl, crawler, chapter, novelTitle)

            downloadRepository.saveDownload(
                Download(
                    novelUrl = chapter.novelUrl,
                    chapterUrl = chapter.url,
                    fileLocation = fileLocation,
                    chapterIndex = chapter.index,
                    chapterTitle = chapter.title,
                    scanlationSource = chapter.scanlationSource,
                    novelTitle = novelTitle
                )
            )

            try {
                storageIndexManager?.recordDownload(
                    novelUrl = chapter.novelUrl,
                    novelTitle = novelTitle,
                    crawlerName = crawlerName,
                    chapter = chapter,
                    fileLocation = fileLocation
                )
            } catch (ex: Exception) {
                Logger.e("ChapterHandler: Failed to record download in storage index", ex)
            }

            JobResult.Success
        } catch (e: Exception) {
            val isCloudflare = crawler.webviewNeeded == true || 
                WamrHttpBridge.consumeCloudflareBlocked() ||
                e is CloudflareBypassException ||
                e.cause is CloudflareBypassException ||
                e.message?.contains("Cloudflare", ignoreCase = true) == true

            if (isCloudflare) {
                JobResult.Blocked
            } else {
                JobResult.Failure(e)
            }
        }
    }

    suspend fun loadAndSaveFile(
        url: String,
        crawler: Crawler,
        chapter: Chapter,
        novelTitle: String = "Novel"
    ): String {
        if (url.startsWith("novels/")) {
            return url
        }

        val chapterContent = crawler.getChapterContent(url)
        if (chapterContent.isNullOrBlank()) {
            throw IllegalStateException("Empty content returned from source for chapter ${chapter.title}")
        }
        if (chapterContent.trim().length <= 10) {
            throw IllegalStateException("Content too short (${chapterContent.trim().length} chars) for chapter ${chapter.title}")
        }

        return saveChapterFile(
            crawler = crawler,
            novelTitle = novelTitle,
            chapter = chapter,
            rawContent = chapterContent
        )
    }

    private suspend fun saveChapterFile(
        crawler: Crawler,
        novelTitle: String,
        chapter: Chapter,
        rawContent: String
    ): String {
        val novelKey = crawler.getNovelKey(chapter.novelUrl)
        val fileName = buildChapterFileName(chapter.index, chapter.url)
        val relativeDir = "novels/$novelKey/chapters"
        val relativeLocation = "$relativeDir/$fileName"

        val targetDirUri = storageRepository.ensureDirectory(relativeDir)
            ?: throw IllegalStateException("Failed to ensure directory : $relativeDir")

        val header = ChapterFileHeader(
            novelUrl = chapter.novelUrl,
            novelTitle = novelTitle,
            url = chapter.url,
            index = chapter.index,
            title = chapter.title,
            source = chapter.scanlationSource.ifBlank { crawler.name }
        )
        val bytes = prependChapterHeader(rawContent, header).gzip()

        val existingUri = storageRepository.relativeToUri(relativeLocation)
        if (existingUri != null) {
            if (!storageRepository.write(existingUri, bytes)) {
                throw IllegalStateException("Failed to overwrite file: $fileName")
            }
        } else {
            storageRepository.createFile(
                parentUri = targetDirUri,
                name = fileName,
                mime = "application/gzip",
                data = bytes
            ) ?: throw IllegalStateException("Failed to create file: $fileName")
        }

        return relativeLocation
    }
}

fun String.gzip(): ByteArray {
    val byteStream = ByteArrayOutputStream()
    GZIPOutputStream(byteStream).use { gzip ->
        gzip.write(this.toByteArray(Charsets.UTF_8))
    }
    return byteStream.toByteArray();
}