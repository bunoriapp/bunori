package com.halovoid.bunori.ui.feature.settings

import android.app.Application
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.halovoid.bunori.BuildConfig
import com.halovoid.bunori.data.scheduler.workers.BackgroundMaintenanceScheduler
import com.halovoid.bunori.api.loader.AppUpdateManager
import com.halovoid.bunori.api.loader.UpdateDownloader
import com.halovoid.bunori.api.loader.UpdateInstaller
import com.halovoid.bunori.data.repository.PreferenceRepository
import com.halovoid.bunori.data.repository.UpdateRepository
import com.halovoid.bunori.data.repository.NovelRepository
import com.halovoid.bunori.data.repository.DownloadRepositoryImpl
import java.io.File
import com.halovoid.bunori.domain.models.CustomFont
import com.halovoid.bunori.domain.models.ReaderSettings
import com.halovoid.bunori.domain.models.ReaderTextAlign
import com.halovoid.bunori.domain.models.ReaderTheme
import com.halovoid.bunori.domain.models.ReadingMode
import com.halovoid.bunori.extension.api.models.ExtensionRepo
import com.halovoid.bunori.extension.manager.ExtensionManager
import com.halovoid.bunori.ui.core.theme.ThemeMode
import com.halovoid.bunori.ui.feature.novel.DownloadFilter
import com.halovoid.bunori.ui.feature.novel.SortOrder
import com.halovoid.bunori.ui.feature.novel.SortType
import com.halovoid.bunori.ui.feature.onboarding.UriUtils
import com.halovoid.bunori.api.backup.BackupService
import com.halovoid.bunori.api.backup.RestoreService
import com.halovoid.bunori.data.indexing.StorageIndexManager
import com.halovoid.bunori.data.scheduler.jobs.JobResult
import com.halovoid.bunori.data.scheduler.jobs.MaintenanceActivity
import com.halovoid.bunori.data.scheduler.jobs.MaintenanceScheduler
import com.halovoid.bunori.data.scheduler.notification.IndexNotificationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class AppUpdateState {
    object Idle : AppUpdateState()
    object Loading : AppUpdateState()
    data class UpdateAvailable(
        val tagName: String,
        val releaseUrl: String,
        val apkDownloadUrl: String?,
        val releaseNotes: String? = null,
        val publishedAt: String? = null
    ) : AppUpdateState()
    object Downloading : AppUpdateState()
    data class ReadyToInstall(val uri: String) : AppUpdateState()
    object Installing : AppUpdateState()
    object UpToDate : AppUpdateState()
    data class Error(val message: String) : AppUpdateState()
}

sealed class BackupEvent {
    data object BackupSuccess : BackupEvent()
    data class BackupFailure(val message: String) : BackupEvent()
    data object RestoreSuccess : BackupEvent()
    data class RestoreFailure(val message: String) : BackupEvent()
    data class Message(val message: String) : BackupEvent()
}

class SettingsViewModel(
    application: Application,
    private val preferenceRepository: PreferenceRepository = PreferenceRepository.getInstance(application),
    private val updateRepository: UpdateRepository = UpdateRepository.getInstance(application)
) : AndroidViewModel(application) {
    private val updateDownloader = UpdateDownloader(application)

    private val _refreshing = MutableStateFlow(false)
    private val _downloadUri = MutableStateFlow<String?>(null)
    private val _isDownloading = MutableStateFlow(false)
    private val _isInstalling = MutableStateFlow(false)
    private val _error = MutableStateFlow<String?>(null)

    val currentMaintenance: StateFlow<MaintenanceActivity> = MaintenanceScheduler.currentActivity

    private fun checkMaintenanceAvailable(): Boolean {
        val active = MaintenanceScheduler.currentActivity.value
        if (active != MaintenanceActivity.NONE) {
            Toast.makeText(
                getApplication(),
                "Another operation is already running (${active.name.lowercase()})",
                Toast.LENGTH_SHORT
            ).show()
            return false
        }
        return true
    }

    private val indexNotificationManager = IndexNotificationManager(application)

    private val _backupMetadata = MutableStateFlow(getLatestBackupMetadata(application))
    val backupMetadata: StateFlow<BackupMetadata> = _backupMetadata.asStateFlow()

    private val _backupEvents = MutableSharedFlow<BackupEvent>()
    val backupEvents: SharedFlow<BackupEvent> = _backupEvents.asSharedFlow()

    val betaModeApp: StateFlow<Boolean> = preferenceRepository.betaModeApp.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val showWasmSlowModeToast: StateFlow<Boolean> = preferenceRepository.showWasmSlowModeToast.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = true
    )

    val customUserAgent: StateFlow<String?> = preferenceRepository.customUserAgent.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null
    )

    val extensionRepos: StateFlow<List<ExtensionRepo>> = preferenceRepository.extensionRepos.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = com.halovoid.bunori.data.repository.DEFAULT_EXTENSION_REPOS
    )

    val enabledExtensionLanguages: StateFlow<Set<String>> = preferenceRepository.enabledExtensionLanguages.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = setOf("en", "english")
    )

    val availableExtensionLanguages: StateFlow<List<String>> = combine(
        extensionRepos,
        ExtensionManager.getInstance(getApplication()).installedExtensions,
        ExtensionManager.getInstance(getApplication()).catalogUpdatedTrigger
    ) { repos, installedMap, _ ->
        val app = getApplication<Application>()
        val installedLangs = installedMap.values.map { it.manifest.lang }
        val catalogLangs = ExtensionManager.getInstance(app).getAllCachedRepoCatalogs(repos).map { it.lang }
        val allLangs = (installedLangs + catalogLangs)
            .map { it.lowercase().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        allLangs.ifEmpty { listOf("all", "en") }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = listOf("all", "en")
    )

    fun setExtensionLanguageEnabled(language: String, enabled: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setExtensionLanguageEnabled(language, enabled)
            ExtensionManager.getInstance(getApplication()).syncWithCrawlerFactory()
        }
    }

    fun addExtensionRepo(repo: ExtensionRepo) {
        viewModelScope.launch {
            preferenceRepository.addExtensionRepo(repo)
            val extManager = ExtensionManager.getInstance(getApplication())
            extManager.syncWithCrawlerFactory()
            val result = extManager.fetchRepoCatalog(repo, forceNetwork = true)
            result.onSuccess { entries ->
                val newLangs = entries.map { it.lang.lowercase().trim() }.filter { it.isNotBlank() }.toSet()
                if (newLangs.isNotEmpty()) {
                    val currentEnabled = preferenceRepository.enabledExtensionLanguages.first()
                    preferenceRepository.setEnabledExtensionLanguages(currentEnabled + newLangs)
                }
            }
        }
    }

    fun removeExtensionRepo(name: String) {
        viewModelScope.launch {
            val repoToRemove = extensionRepos.value.firstOrNull { it.name.equals(name, ignoreCase = true) }
            preferenceRepository.removeExtensionRepo(name)
            repoToRemove?.let { repo ->
                ExtensionManager.getInstance(getApplication()).deleteRepoCatalogCache(repo)
            }
            ExtensionManager.getInstance(getApplication()).syncWithCrawlerFactory()
        }
    }

    fun setExtensionRepoEnabledByName(name: String, enabled: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setExtensionRepoEnabled(name, enabled)
            ExtensionManager.getInstance(getApplication()).syncWithCrawlerFactory()
        }
    }

    val ignoreImages: StateFlow<Boolean> = preferenceRepository.ignoreImages.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val maxConcurrentJobs: StateFlow<Int> = preferenceRepository.maxConcurrentJobs.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 3
    )

    val searchCompactView: StateFlow<Boolean> = preferenceRepository.searchCompactView.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val libraryCompactView: StateFlow<Boolean> = preferenceRepository.libraryCompactView.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val showAllSavedNovels: StateFlow<Boolean> = preferenceRepository.showAllSavedNovels.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    fun setShowAllSavedNovels(show: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setShowAllSavedNovels(show)
        }
    }

    val activityCompactView: StateFlow<Boolean> = preferenceRepository.activityCompactView.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val defaultChapterDownloadFilter: StateFlow<DownloadFilter> = preferenceRepository.defaultChapterDownloadFilter
        .map { filterName ->
            runCatching { DownloadFilter.valueOf(filterName) }.getOrDefault(DownloadFilter.ALL)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = DownloadFilter.ALL
        )

    val defaultChapterSortType: StateFlow<SortType> = preferenceRepository.defaultChapterSortType
        .map { sortTypeName ->
            runCatching { SortType.valueOf(sortTypeName) }.getOrDefault(SortType.CHAPTER_NUMBER)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SortType.CHAPTER_NUMBER
        )

    val defaultChapterSortOrder: StateFlow<SortOrder> = preferenceRepository.defaultChapterSortOrder
        .map { orderName ->
            runCatching { SortOrder.valueOf(orderName) }.getOrDefault(SortOrder.ASCENDING)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SortOrder.ASCENDING
        )

    val defaultSourceFilter: StateFlow<String> = preferenceRepository.defaultSourceFilter.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "ALL"
    )

    val backupFrequency: StateFlow<String> = preferenceRepository.backupFrequency.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "Off"
    )

    val novelPruneFrequency: StateFlow<String> = preferenceRepository.novelPruneFrequency.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "Every 10 Days"
    )

    val cacheClearFrequency: StateFlow<String> = preferenceRepository.cacheClearFrequency.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "Every 4 Days"
    )

    val themeMode: StateFlow<ThemeMode> = preferenceRepository.themeMode
        .map { modeName ->
            runCatching { ThemeMode.valueOf(modeName) }.getOrDefault(ThemeMode.SYSTEM)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = ThemeMode.SYSTEM
        )

    val selectedThemeId: StateFlow<String> = preferenceRepository.selectedThemeId.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = "DEFAULT"
    )

    val isAmoledMode: StateFlow<Boolean> = preferenceRepository.isAmoledMode.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = false
    )

    val exportFolderUri: StateFlow<Uri?> = preferenceRepository.exportFolderUri.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null
    )

    val friendlyPath: Flow<String> = exportFolderUri.map { uri ->
        if (uri == null) "" else UriUtils.getFriendlyPath(getApplication(), uri)
    }

    private val localUpdateState: Flow<AppUpdateState?> = combine(
        _isDownloading, _downloadUri, _isInstalling, _error
    ) { downloading, uri, installing, error ->
        when {
            error != null -> AppUpdateState.Error(error)
            installing -> AppUpdateState.Installing
            uri != null -> AppUpdateState.ReadyToInstall(uri)
            downloading -> AppUpdateState.Downloading
            else -> null
        }
    }

    val updateState: StateFlow<AppUpdateState> = combine(
        updateRepository.latestAppRelease,
        _refreshing,
        localUpdateState
    ) { latest, refreshing, localState ->
        localState ?: when {
            refreshing -> AppUpdateState.Loading
            latest != null -> {
                val currentVersion = BuildConfig.VERSION_NAME
                if (AppUpdateManager.isUpdateAvailable(currentVersion, latest.tagName)) {
                    AppUpdateState.UpdateAvailable(
                        latest.tagName,
                        latest.releaseUrl,
                        latest.apkDownloadUrl,
                        latest.body,
                        latest.publishedAt
                    )
                } else {
                    AppUpdateState.UpToDate
                }
            }
            else -> AppUpdateState.Idle
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AppUpdateState.Idle
    )

    init {
        checkForUpdates()
    }

    fun checkForUpdates() {
        viewModelScope.launch {
            _refreshing.value = true
            _error.value = null
            try {
                updateRepository.checkForUpdates()
            } catch (_: Exception) {
                _error.value = "Failed to check for updates"
            } finally {
                _refreshing.value = false
            }
        }
    }

    fun startUpdateDownload(url: String) {
        viewModelScope.launch {
            _isDownloading.value = true
            _error.value = null
            try {
                val downloadId = updateDownloader.downloadUpdate(url, "Bunori_update.apk")
                updateDownloader.getDownloadStatus(downloadId).collect { status ->
                    when (status) {
                        is UpdateDownloader.DownloadStatus.Success -> {
                            _downloadUri.value = status.uri
                            _isDownloading.value = false
                        }
                        is UpdateDownloader.DownloadStatus.Error -> {
                            _error.value = status.message
                            _isDownloading.value = false
                        }
                    }
                }
            } catch (e: Exception) {
                _error.value = "Download failed: ${e.message}"
                _isDownloading.value = false
            }
        }
    }

    fun installUpdate(context: Context, uri: String) {
        viewModelScope.launch {
            try {
                _error.value = null
                UpdateInstaller.installApk(context, uri)
                _isInstalling.value = false
            } catch (e: Exception) {
                _error.value = "Failed to launch installer: ${e.message}"
                _isInstalling.value = false
            }
        }
    }

    fun setBetaModeApp(enabled: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setBetaModeApp(enabled)
            checkForUpdates()
        }
    }

    fun setShowWasmSlowModeToast(enabled: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setShowWasmSlowModeToast(enabled)
        }
    }

    fun setIgnoreImages(enabled: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setIgnoreImages(enabled)
        }
    }

    fun setMaxConcurrentJobs(jobs: Int) {
        viewModelScope.launch {
            preferenceRepository.setMaxConcurrentJobs(jobs)
        }
    }

    fun setExportFolder(uri: Uri) {
        viewModelScope.launch {
            preferenceRepository.setExportFolder(uri)
        }
    }

    fun setSearchCompactView(compact: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setSearchCompactView(compact)
        }
    }

    fun setLibraryCompactView(compact: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setLibraryCompactView(compact)
        }
    }

    fun setActivityCompactView(compact: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setActivityCompactView(compact)
        }
    }

    fun setDefaultChapterDownloadFilter(filter: DownloadFilter) {
        viewModelScope.launch {
            preferenceRepository.setDefaultChapterDownloadFilter(filter.name)
        }
    }

    fun setDefaultChapterSortType(sortType: SortType) {
        viewModelScope.launch {
            preferenceRepository.setDefaultChapterSortType(sortType.name)
        }
    }

    fun setDefaultChapterSortOrder(sortOrder: SortOrder) {
        viewModelScope.launch {
            preferenceRepository.setDefaultChapterSortOrder(sortOrder.name)
        }
    }

    fun setDefaultSourceFilter(sourceFilter: String) {
        viewModelScope.launch {
            preferenceRepository.setDefaultSourceFilter(sourceFilter)
        }
    }

    fun setBackupFrequency(frequency: String) {
        viewModelScope.launch {
            preferenceRepository.setBackupFrequency(frequency)
            BackgroundMaintenanceScheduler.scheduleBackupWork(getApplication(), frequency)
        }
    }

    fun createBackup(
        backupDatabase: Boolean = true,
        backupChapters: Boolean = true,
        backupCovers: Boolean = true
    ) {
        if (!checkMaintenanceAvailable()) return
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    BackupService(getApplication()).handle(
                        backupDatabase = backupDatabase,
                        backupChapters = backupChapters,
                        backupCovers = backupCovers
                    )
                }
                when (result) {
                    is JobResult.Success -> {
                        _backupMetadata.value = getLatestBackupMetadata(getApplication())
                        _backupEvents.emit(BackupEvent.BackupSuccess)
                    }
                    is JobResult.Failure -> {
                        _backupEvents.emit(BackupEvent.BackupFailure(result.error.message ?: "Unknown error"))
                    }
                    else -> Unit
                }
            } catch (e: Exception) {
                _backupEvents.emit(BackupEvent.BackupFailure(e.message ?: "Unknown error"))
            }
        }
    }

    fun restoreBackup(uri: Uri) {
        if (!checkMaintenanceAvailable()) return
        viewModelScope.launch {
            try {
                val success = withContext(Dispatchers.IO) {
                    RestoreService(getApplication()).restoreBackup(uri)
                }
                if (success) {
                    _backupMetadata.value = getLatestBackupMetadata(getApplication())
                    _backupEvents.emit(BackupEvent.RestoreSuccess)
                } else {
                    _backupEvents.emit(BackupEvent.RestoreFailure("Failed to restore backup. Please ensure the file is valid."))
                }
            } catch (e: Exception) {
                _backupEvents.emit(BackupEvent.RestoreFailure("Error restoring backup: ${e.message}"))
            }
        }
    }

    fun triggerReindex() {
        if (!checkMaintenanceAvailable()) return
        viewModelScope.launch {
            indexNotificationManager.showProgress(
                title = "Reindexing Downloads",
                message = "Scanning storage manifests...",
                isIndeterminate = true
            )
            try {
                val (novels, chapters) = withContext(Dispatchers.IO) {
                    StorageIndexManager.getInstance(getApplication()).reIndex { current, total, name ->
                        indexNotificationManager.showProgress(
                            title = "Reindexing Downloads",
                            message = "$name ($current/$total)",
                            current = current,
                            max = total
                        )
                    }
                }
                val msg = if (novels > 0 || chapters > 0) {
                    "Reindex complete: $novels novels, $chapters chapters synced."
                } else {
                    "Reindex complete: No unlinked downloads found."
                }
                indexNotificationManager.showCompletion("Reindex Completed", msg)
                _backupEvents.emit(BackupEvent.Message(msg))
            } catch (e: Exception) {
                indexNotificationManager.showCompletion("Reindex Failed", "Error: ${e.message}")
                _backupEvents.emit(BackupEvent.BackupFailure("Reindex failed: ${e.message}"))
            } finally {
                indexNotificationManager.dismissProgress()
            }
        }
    }

    fun triggerForceRebuildIndex() {
        if (!checkMaintenanceAvailable()) return
        viewModelScope.launch {
            indexNotificationManager.showProgress(
                title = "Rebuilding Storage Index",
                message = "Scanning files and rebuilding manifests...",
                isIndeterminate = true
            )
            try {
                val result = withContext(Dispatchers.IO) {
                    StorageIndexManager.getInstance(getApplication()).forceRebuildIndex { current, total, name ->
                        indexNotificationManager.showProgress(
                            title = "Rebuilding Storage Index",
                            message = "$name ($current/$total)",
                            current = current,
                            max = total
                        )
                    }
                }
                val msg = if (result.skipped > 0) {
                    "Index rebuild complete: ${result.novels} novels, ${result.chapters} chapters indexed (${result.skipped} unresolved skipped)."
                } else {
                    "Index rebuild complete: ${result.novels} novels, ${result.chapters} chapters indexed."
                }
                indexNotificationManager.showCompletion("Index Rebuild Completed", msg)
                _backupEvents.emit(BackupEvent.Message(msg))
            } catch (e: Exception) {
                indexNotificationManager.showCompletion("Index Rebuild Failed", "Error: ${e.message}")
                _backupEvents.emit(BackupEvent.BackupFailure("Index rebuild failed: ${e.message}"))
            } finally {
                indexNotificationManager.dismissProgress()
            }
        }
    }

    fun triggerDeepIndex() = triggerForceRebuildIndex()

    fun triggerCheckIndex() {
        if (!checkMaintenanceAvailable()) return
        viewModelScope.launch {
            indexNotificationManager.showProgress(
                title = "Checking Storage Index",
                message = "Validating chapter files against manifests...",
                isIndeterminate = true
            )
            try {
                val (succ, fail) = withContext(Dispatchers.IO) {
                    StorageIndexManager.getInstance(getApplication()).checkIndex { current, total, status ->
                        indexNotificationManager.showProgress(
                            title = "Checking Storage Index",
                            message = "$status ($current/$total)",
                            current = current,
                            max = total
                        )
                    }
                }
                val msg = "Index check complete: $succ chapters verified, $fail missing."
                indexNotificationManager.showCompletion("Check Index Completed", msg)
                _backupEvents.emit(BackupEvent.Message(msg))
            } catch (e: Exception) {
                indexNotificationManager.showCompletion("Check Index Failed", "Error: ${e.message}")
                _backupEvents.emit(BackupEvent.BackupFailure("Check index failed: ${e.message}"))
            } finally {
                indexNotificationManager.dismissProgress()
            }
        }
    }

    fun triggerGenerateMetadata() = triggerCheckIndex()

    fun setNovelPruneFrequency(frequency: String) {
        viewModelScope.launch {
            preferenceRepository.setNovelPruneFrequency(frequency)
            BackgroundMaintenanceScheduler.scheduleNovelPruningWork(getApplication(), frequency)
        }
    }

    fun setCacheClearFrequency(frequency: String) {
        viewModelScope.launch {
            preferenceRepository.setCacheClearFrequency(frequency)
            BackgroundMaintenanceScheduler.scheduleCacheClearWork(getApplication(), frequency)
        }
    }

    fun pruneNovelsNow(onComplete: (Int) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val novelRepo = NovelRepository.getInstance(getApplication())
                val prunable = novelRepo.getPrunableNovels()
                if (prunable.isNotEmpty()) {
                    novelRepo.deleteNovelsByUrl(prunable.map { it.url })
                }
                preferenceRepository.setLastNovelPruneTime(System.currentTimeMillis())
                onComplete(prunable.size)
            } catch (_: Exception) {
                onComplete(0)
            }
        }
    }

    fun clearCacheNow(onComplete: (Int) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val downloadRepo = DownloadRepositoryImpl.getInstance(getApplication())
                val cached = downloadRepo.getAllCachedDownloads()
                var count = 0
                cached.forEach { dl ->
                    if (dl.fileLocation.isNotBlank()) {
                        val file = File(dl.fileLocation)
                        if (file.exists() && file.delete()) count++
                    }
                }
                val cacheDir = File(getApplication<Application>().cacheDir, "chapter_cache")
                if (cacheDir.exists() && cacheDir.isDirectory) {
                    cacheDir.listFiles()?.forEach { file ->
                        if (file.isFile && file.delete()) count++
                    }
                }
                downloadRepo.deleteAllCachedDownloads()
                preferenceRepository.setLastCacheClearTime(System.currentTimeMillis())
                onComplete(cached.size.coerceAtLeast(count))
            } catch (_: Exception) {
                onComplete(0)
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferenceRepository.setThemeMode(mode.name)
        }
    }

    fun setSelectedThemeId(themeId: String) {
        viewModelScope.launch {
            preferenceRepository.setSelectedThemeId(themeId)
        }
    }

    fun setAmoledMode(enabled: Boolean) {
        viewModelScope.launch {
            preferenceRepository.setAmoledMode(enabled)
        }
    }

    fun installExtensionFromUri(uri: Uri, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val extensionManager = ExtensionManager.getInstance(getApplication())
            val result = extensionManager.installFromUri(uri)
            result.onSuccess { loaded ->
                onResult(true, "Installed ${loaded.manifest.name}")
            }.onFailure { err ->
                onResult(false, "Failed to install: ${err.message}")
            }
        }
    }

    fun setCustomUserAgent(userAgent: String?) {
        viewModelScope.launch {
            preferenceRepository.setCustomUserAgent(userAgent)
            com.halovoid.bunori.api.core.network.NetworkClient.currentUserAgent =
                userAgent?.takeIf { it.isNotBlank() } ?: com.halovoid.bunori.api.core.network.NetworkClient.DEFAULT_USER_AGENT
        }
    }

    // --- Reader Settings & Custom Fonts ---
    val readerSettings: StateFlow<ReaderSettings> = preferenceRepository.readerSettings.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ReaderSettings()
    )

    val customFonts: StateFlow<List<CustomFont>> = preferenceRepository.customFonts.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    fun updateReaderTheme(theme: ReaderTheme) = viewModelScope.launch {
        preferenceRepository.updateReaderTheme(theme)
    }

    fun updateReadingMode(mode: ReadingMode) = viewModelScope.launch {
        preferenceRepository.updateReadingMode(mode)
    }

    fun updateFontFamily(fontFamily: String) = viewModelScope.launch {
        preferenceRepository.updateReaderFont(fontFamily)
    }

    fun updateFontSize(sizeSp: Int) = viewModelScope.launch {
        preferenceRepository.updateReaderFontSize(sizeSp)
    }

    fun updateLineHeight(lineHeight: Float) = viewModelScope.launch {
        preferenceRepository.updateReaderLineHeight(lineHeight)
    }

    fun updateHorizontalPadding(paddingDp: Int) = viewModelScope.launch {
        preferenceRepository.updateReaderPadding(paddingDp)
    }

    fun updateTextAlign(align: ReaderTextAlign) = viewModelScope.launch {
        preferenceRepository.updateReaderTextAlign(align)
    }

    fun updateVolumeKeyPageTurn(enabled: Boolean) = viewModelScope.launch {
        preferenceRepository.updateVolumeKeyPageTurn(enabled)
    }

    fun updateKeepScreenAwake(enabled: Boolean) = viewModelScope.launch {
        preferenceRepository.updateKeepScreenAwake(enabled)
    }

    fun updateDimImages(enabled: Boolean) = viewModelScope.launch {
        preferenceRepository.updateDimImages(enabled)
    }

    fun updateShowTapZoneOverlay(enabled: Boolean) = viewModelScope.launch {
        preferenceRepository.updateShowTapZoneOverlay(enabled)
    }

    fun updateCustomCode(css: String, js: String) = viewModelScope.launch {
        preferenceRepository.updateCustomCode(css, js)
    }

    fun addCustomFont(font: CustomFont) = viewModelScope.launch {
        preferenceRepository.addCustomFont(font)
    }

    fun removeCustomFont(font: CustomFont) = viewModelScope.launch {
        preferenceRepository.removeCustomFont(font)
    }
}
