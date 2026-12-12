package com.firestream.chat.ui.settings

import android.content.Context
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import android.content.Intent
import com.firestream.chat.data.call.FullScreenIntentAccess
import com.firestream.chat.data.util.ApkInstaller
import com.firestream.chat.data.worker.MediaBackfillWorker
import com.firestream.chat.data.local.AppTheme
import com.firestream.chat.data.local.AutoDownloadOption
import com.firestream.chat.domain.model.ChatFontSize
import com.firestream.chat.data.local.DictationLanguage
import com.firestream.chat.data.local.NotificationSound
import com.firestream.chat.data.local.PreferencesDataStore
import com.firestream.chat.data.local.VideoQualityOption
import com.firestream.chat.domain.model.AppError
import com.firestream.chat.domain.model.AppUpdate
import com.firestream.chat.domain.model.ImageQuality
import com.firestream.chat.domain.model.LocalBackupStatus
import com.firestream.chat.domain.model.UpdateCheckResult
import com.firestream.chat.domain.model.User
import com.firestream.chat.domain.repository.AppUpdateRepository
import com.firestream.chat.domain.repository.AuthRepository
import com.firestream.chat.domain.repository.BackupRepository
import com.firestream.chat.domain.repository.DownloadProgress
import com.firestream.chat.domain.repository.UserRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data object UpToDate : UpdateUiState
    data class Available(val update: AppUpdate) : UpdateUiState
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long) : UpdateUiState
    data class ReadyToInstall(val apkFile: File) : UpdateUiState
    data class NeedsInstallPermission(val apkFile: File) : UpdateUiState
    data class Failed(val message: String) : UpdateUiState
}

data class SettingsUiState(
    val currentUser: User? = null,
    val appTheme: AppTheme = AppTheme.SYSTEM,
    val isLoading: Boolean = true,
    val error: AppError? = null,
    // Privacy
    val readReceipts: Boolean = true,
    val lastSeenVisible: Boolean = true,
    val screenSecurity: Boolean = false,
    // Notifications
    val messageNotifications: Boolean = true,
    val groupNotifications: Boolean = true,
    val mentionOnlyNotifications: Boolean = false,
    val notificationSound: NotificationSound = NotificationSound.DEFAULT,
    val vibration: Boolean = true,
    /** The access *Full screen notifications*. Null below Android 14, where the row is hidden. */
    val fullScreenAlerts: Boolean? = null,
    // Storage
    val cacheSize: Long = 0L,
    val autoDownload: AutoDownloadOption = AutoDownloadOption.WIFI_ONLY,
    val imageQuality: ImageQuality = ImageQuality.STANDARD,
    val keepOriginalImages: Boolean = false,
    val includePhotoMetadata: Boolean = false,
    val videoQuality: VideoQualityOption = VideoQualityOption.STANDARD,
    // Chat
    val dictationLanguage: DictationLanguage = DictationLanguage.GERMAN,
    val chatFontSizeSp: Float = ChatFontSize.DEFAULT_SP,
    // App update auto-download (opt-in, Wi-Fi only)
    val autoDownloadUpdates: Boolean = false,
    // Media backfill
    val mediaBackfillProgress: Pair<Int, Int>? = null,
    val mediaBackfillRunning: Boolean = false,
    // App update
    val update: UpdateUiState = UpdateUiState.Idle,
    // Chat backup
    val backupStatus: LocalBackupStatus = LocalBackupStatus(),
)

private const val WORK_MEDIA_BACKFILL = "media_backfill"

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val userRepository: UserRepository,
    private val preferencesDataStore: PreferencesDataStore,
    private val appUpdateRepository: AppUpdateRepository,
    private val apkInstaller: ApkInstaller,
    private val fullScreenIntentAccess: FullScreenIntentAccess,
    private val backupRepository: BackupRepository,
    @ApplicationContext private val appContext: Context
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            fullScreenAlerts = readFullScreenAlerts(),
            backupStatus = LocalBackupStatus(isSupported = backupRepository.isSupported),
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private var backfillObserver: Observer<List<WorkInfo>>? = null
    private var backfillLiveData: androidx.lifecycle.LiveData<List<WorkInfo>>? = null

    init {
        loadCurrentUser()
        observePreferences()
        calculateCacheSize()
        observeBackfillProgress()
        observeInFlightUpdateDownload()
    }

    private fun loadCurrentUser() {
        val uid = authRepository.currentUserId ?: return
        viewModelScope.launch {
            userRepository.observeUser(uid)
                .catch { e -> _uiState.value = _uiState.value.copy(error = AppError.from(e), isLoading = false) }
                .collect { user ->
                    _uiState.value = _uiState.value.copy(currentUser = user, isLoading = false)
                }
        }
    }

    private fun observePreferences() {
        viewModelScope.launch {
            preferencesDataStore.appThemeFlow.collect { theme ->
                _uiState.value = _uiState.value.copy(appTheme = theme)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.readReceiptsFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(readReceipts = enabled)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.lastSeenVisibleFlow.collect { visible ->
                _uiState.value = _uiState.value.copy(lastSeenVisible = visible)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.screenSecurityFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(screenSecurity = enabled)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.messageNotificationsFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(messageNotifications = enabled)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.groupNotificationsFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(groupNotifications = enabled)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.mentionOnlyNotificationsFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(mentionOnlyNotifications = enabled)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.notificationSoundFlow.collect { sound ->
                _uiState.value = _uiState.value.copy(notificationSound = sound)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.vibrationFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(vibration = enabled)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.autoDownloadFlow.collect { option ->
                _uiState.value = _uiState.value.copy(autoDownload = option)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.imageQualityFlow.collect { quality ->
                _uiState.value = _uiState.value.copy(imageQuality = quality)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.keepOriginalImagesFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(keepOriginalImages = enabled)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.includePhotoMetadataFlow.collect { include ->
                _uiState.value = _uiState.value.copy(includePhotoMetadata = include)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.videoQualityFlow.collect { option ->
                _uiState.value = _uiState.value.copy(videoQuality = option)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.chatFontSizeFlow.collect { sizeSp ->
                _uiState.value = _uiState.value.copy(chatFontSizeSp = sizeSp)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.dictationLanguageFlow.collect { language ->
                _uiState.value = _uiState.value.copy(dictationLanguage = language)
            }
        }
        viewModelScope.launch {
            preferencesDataStore.autoDownloadUpdatesFlow.collect { enabled ->
                _uiState.value = _uiState.value.copy(autoDownloadUpdates = enabled)
            }
        }
        viewModelScope.launch {
            backupRepository.localStatus.collect { status ->
                _uiState.value = _uiState.value.copy(backupStatus = status)
            }
        }
    }

    fun setTheme(theme: AppTheme) {
        viewModelScope.launch { preferencesDataStore.setAppTheme(theme) }
    }

    // Privacy
    fun setReadReceipts(enabled: Boolean) {
        viewModelScope.launch {
            preferencesDataStore.setReadReceipts(enabled)
            userRepository.updateReadReceipts(enabled)
        }
    }

    fun setLastSeenVisible(visible: Boolean) {
        viewModelScope.launch { preferencesDataStore.setLastSeenVisible(visible) }
    }

    fun setScreenSecurity(enabled: Boolean) {
        viewModelScope.launch { preferencesDataStore.setScreenSecurity(enabled) }
    }

    // Notifications
    fun setMessageNotifications(enabled: Boolean) {
        viewModelScope.launch { preferencesDataStore.setMessageNotifications(enabled) }
    }

    fun setGroupNotifications(enabled: Boolean) {
        viewModelScope.launch { preferencesDataStore.setGroupNotifications(enabled) }
    }

    fun setMentionOnlyNotifications(enabled: Boolean) {
        viewModelScope.launch { preferencesDataStore.setMentionOnlyNotifications(enabled) }
    }

    fun setNotificationSound(sound: NotificationSound) {
        viewModelScope.launch { preferencesDataStore.setNotificationSound(sound) }
    }

    fun setVibration(enabled: Boolean) {
        viewModelScope.launch { preferencesDataStore.setVibration(enabled) }
    }

    // Storage
    fun setAutoDownload(option: AutoDownloadOption) {
        viewModelScope.launch { preferencesDataStore.setAutoDownload(option) }
    }

    fun setImageQuality(quality: ImageQuality) {
        viewModelScope.launch { preferencesDataStore.setImageQuality(quality) }
    }

    fun setKeepOriginalImages(enabled: Boolean) {
        viewModelScope.launch { preferencesDataStore.setKeepOriginalImages(enabled) }
    }

    fun setIncludePhotoMetadata(include: Boolean) {
        viewModelScope.launch { preferencesDataStore.setIncludePhotoMetadata(include) }
    }

    fun setVideoQuality(option: VideoQualityOption) {
        viewModelScope.launch { preferencesDataStore.setVideoQuality(option) }
    }

    // Chat
    fun setDictationLanguage(language: DictationLanguage) {
        viewModelScope.launch { preferencesDataStore.setDictationLanguage(language) }
    }

    fun setChatFontSize(sizeSp: Float) {
        viewModelScope.launch { preferencesDataStore.setChatFontSize(sizeSp) }
    }

    // App update
    fun setAutoDownloadUpdates(enabled: Boolean) {
        viewModelScope.launch { preferencesDataStore.setAutoDownloadUpdates(enabled) }
    }

    fun startMediaBackfill() {
        val request = OneTimeWorkRequestBuilder<MediaBackfillWorker>()
            .setInputData(workDataOf(MediaBackfillWorker.KEY_MANUAL to true))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(appContext)
            .enqueueUniqueWork(WORK_MEDIA_BACKFILL, ExistingWorkPolicy.REPLACE, request)
    }

    fun clearCache() {
        viewModelScope.launch {
            try {
                appContext.cacheDir.deleteRecursively()
                appContext.cacheDir.mkdirs()
                calculateCacheSize()
            } catch (_: Exception) { }
        }
    }

    private fun calculateCacheSize() {
        viewModelScope.launch {
            val size = getDirSize(appContext.cacheDir)
            _uiState.value = _uiState.value.copy(cacheSize = size)
        }
    }

    private fun observeBackfillProgress() {
        try {
            val liveData = WorkManager.getInstance(appContext)
                .getWorkInfosForUniqueWorkLiveData(WORK_MEDIA_BACKFILL)
            val observer = Observer<List<WorkInfo>> { workInfos ->
                val workInfo = workInfos?.firstOrNull()
                if (workInfo == null) {
                    _uiState.value = _uiState.value.copy(
                        mediaBackfillRunning = false,
                        mediaBackfillProgress = null
                    )
                    return@Observer
                }
                when (workInfo.state) {
                    WorkInfo.State.ENQUEUED -> {
                        _uiState.value = _uiState.value.copy(
                            mediaBackfillRunning = true,
                            mediaBackfillProgress = null
                        )
                    }
                    WorkInfo.State.RUNNING -> {
                        val done = workInfo.progress.getInt("done", 0)
                        val total = workInfo.progress.getInt("total", 0)
                        _uiState.value = _uiState.value.copy(
                            mediaBackfillRunning = true,
                            mediaBackfillProgress = if (total > 0) Pair(done, total) else null
                        )
                    }
                    else -> {
                        _uiState.value = _uiState.value.copy(
                            mediaBackfillRunning = false,
                            mediaBackfillProgress = null
                        )
                    }
                }
            }
            backfillObserver = observer
            backfillLiveData = liveData
            liveData.observeForever(observer)
        } catch (_: IllegalStateException) {
            // WorkManager not initialized (e.g., in unit tests)
        }
    }

    override fun onCleared() {
        super.onCleared()
        backfillObserver?.let { observer ->
            try {
                backfillLiveData?.removeObserver(observer)
            } catch (_: IllegalStateException) { }
        }
    }

    private fun getDirSize(dir: File): Long {
        var size = 0L
        dir.listFiles()?.forEach { file ->
            size += if (file.isDirectory) getDirSize(file) else file.length()
        }
        return size
    }

    fun signOut() {
        viewModelScope.launch {
            authRepository.signOut()
        }
    }

    fun checkForUpdate() {
        _uiState.value = _uiState.value.copy(update = UpdateUiState.Checking)
        viewModelScope.launch {
            appUpdateRepository.checkForUpdate()
                .onSuccess { result ->
                    _uiState.value = _uiState.value.copy(
                        update = when (result) {
                            UpdateCheckResult.UpToDate -> UpdateUiState.UpToDate
                            is UpdateCheckResult.Available -> UpdateUiState.Available(result.update)
                        }
                    )
                }
                .onFailure { e ->
                    _uiState.value = _uiState.value.copy(
                        update = UpdateUiState.Failed(AppError.from(e).message)
                    )
                }
        }
    }

    fun downloadAndInstall(update: AppUpdate) {
        viewModelScope.launch {
            appUpdateRepository.downloadUpdate(update).collect(::handleDownloadProgress)
        }
    }

    fun cancelUpdateDownload() {
        appUpdateRepository.cancelUpdateDownload()
        _uiState.value = _uiState.value.copy(update = UpdateUiState.Idle)
    }

    fun dismissUpdateState() {
        _uiState.value = _uiState.value.copy(update = UpdateUiState.Idle)
    }

    /**
     * Tap-to-install entry point used by the row when state is
     * [UpdateUiState.ReadyToInstall] or [UpdateUiState.NeedsInstallPermission].
     * Re-checks the install-unknown-apps permission each time so a user who
     * just granted it via the system settings screen can return and install
     * without having to retrigger the download.
     */
    fun installNow() {
        val apkFile = when (val s = _uiState.value.update) {
            is UpdateUiState.ReadyToInstall -> s.apkFile
            is UpdateUiState.NeedsInstallPermission -> s.apkFile
            else -> return
        }
        if (!apkInstaller.canRequestInstall()) {
            _uiState.value = _uiState.value.copy(
                update = UpdateUiState.NeedsInstallPermission(apkFile)
            )
            return
        }
        viewModelScope.launch {
            appUpdateRepository.installUpdate(apkFile)
                .onSuccess {
                    _uiState.value = _uiState.value.copy(update = UpdateUiState.Idle)
                }
                .onFailure { e ->
                    _uiState.value = _uiState.value.copy(
                        update = UpdateUiState.Failed(AppError.from(e).message)
                    )
                }
        }
    }

    /**
     * Open the system "Install unknown apps" screen for this package.
     * `appContext.startActivity` requires `FLAG_ACTIVITY_NEW_TASK` since we're
     * launching from a non-activity context.
     */
    fun requestInstallPermission() {
        val intent = apkInstaller.installPermissionIntent()
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
    }

    /**
     * Called from a lifecycle ON_RESUME observer in SettingsScreen. When the
     * user returns from the system "Install unknown apps" screen, this
     * re-checks the permission and transitions from [NeedsInstallPermission]
     * → [ReadyToInstall] so the row immediately offers tap-to-install
     * instead of staying stuck on "Allow installs…".
     */
    fun recheckInstallPermission() {
        val state = _uiState.value.update
        if (state is UpdateUiState.NeedsInstallPermission && apkInstaller.canRequestInstall()) {
            _uiState.value = _uiState.value.copy(
                update = UpdateUiState.ReadyToInstall(state.apkFile)
            )
        }
    }

    private fun readFullScreenAlerts(): Boolean? =
        if (fullScreenIntentAccess.isSupported) fullScreenIntentAccess.isGranted() else null

    /**
     * Called from the same ON_RESUME observer. The access changes only on its page in the
     * system settings, so the row is read again when the user comes back.
     */
    fun recheckFullScreenAccess() {
        _uiState.update { it.copy(fullScreenAlerts = readFullScreenAlerts()) }
    }

    fun openFullScreenAccessSettings() = fullScreenIntentAccess.openSettings()

    /**
     * On Settings re-entry during an in-flight download, snap the dialog back
     * to its current byte count instead of restarting from byte 0. The flow
     * stays empty when no worker is running.
     */
    private fun observeInFlightUpdateDownload() {
        viewModelScope.launch {
            appUpdateRepository.observeUpdateDownload().collect(::handleDownloadProgress)
        }
    }

    private fun handleDownloadProgress(progress: DownloadProgress) {
        when (progress) {
            is DownloadProgress.InProgress -> {
                _uiState.value = _uiState.value.copy(
                    update = UpdateUiState.Downloading(progress.bytesDownloaded, progress.totalBytes)
                )
            }
            is DownloadProgress.Done -> {
                // No auto-install — user explicitly confirms via the row tap
                // (or the persistent notification's tap-to-install action).
                _uiState.value = _uiState.value.copy(
                    update = UpdateUiState.ReadyToInstall(progress.apkFile)
                )
            }
            is DownloadProgress.Failed -> {
                _uiState.value = _uiState.value.copy(
                    update = UpdateUiState.Failed(progress.message)
                )
            }
        }
    }
}
