package `is`.xyz.mpv.feature.library

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PermissionStatus {
    GRANTED,
    PARTIAL,
    DENIED,
}

data class MediaLibraryUiState(
    val isLoading: Boolean = false,
    val isOperating: Boolean = false,
    val videos: List<MediaFile> = emptyList(),
    val permissionStatus: PermissionStatus = PermissionStatus.DENIED,
)

sealed interface MediaLibraryEvent {
    data class LaunchIntentSender(val intentSender: IntentSender) : MediaLibraryEvent
    data object RequestWriteStoragePermission : MediaLibraryEvent
    data class ShowMessage(val message: String) : MediaLibraryEvent
    data object ClearSelection : MediaLibraryEvent
}

class MediaLibraryViewModel(
    application: Application,
    private val repository: MediaStoreRepository = MediaStoreRepository(application),
) : AndroidViewModel(application) {

    private sealed interface PendingOperation {
        data class Rename(val mediaFile: MediaFile, val newDisplayName: String) : PendingOperation
        data class DeleteBatch(
            val mediaFiles: List<MediaFile>,
            val isSystemHandled: Boolean,
            val alreadyDeletedCount: Int = 0,
            val alreadyFailedCount: Int = 0,
            val remaining: List<MediaFile> = emptyList(),
        ) : PendingOperation
    }

    private val _uiState = MutableStateFlow(MediaLibraryUiState())
    val uiState: StateFlow<MediaLibraryUiState> = _uiState.asStateFlow()

    private val _events = Channel<MediaLibraryEvent>(Channel.BUFFERED)
    val events: Flow<MediaLibraryEvent> = _events.receiveAsFlow()

    private var queryJob: Job? = null
    private var lastSuccessfulScanElapsedMs: Long? = null
    private var pendingCopyVideos: List<MediaFile> = emptyList()
    private var pendingOperation: PendingOperation? = null

    init {
        loadVideos()
    }

    fun checkPermission(): PermissionStatus {
        val context = getApplication<Application>()
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                when {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_MEDIA_VIDEO
                    ) == PackageManager.PERMISSION_GRANTED -> PermissionStatus.GRANTED

                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                    ) == PackageManager.PERMISSION_GRANTED -> PermissionStatus.PARTIAL

                    else -> PermissionStatus.DENIED
                }
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_MEDIA_VIDEO
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    PermissionStatus.GRANTED
                } else {
                    PermissionStatus.DENIED
                }
            }

            else -> {
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_EXTERNAL_STORAGE
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    PermissionStatus.GRANTED
                } else {
                    PermissionStatus.DENIED
                }
            }
        }
    }

    fun onResume() {
        val lastScan = lastSuccessfulScanElapsedMs
        if (lastScan != null && SystemClock.elapsedRealtime() - lastScan < RESCAN_COOLDOWN_MS) {
            return
        }
        loadVideos()
    }

    fun refreshVideos() {
        loadVideos(forceRefresh = true)
    }

    fun loadVideos(forceRefresh: Boolean = false) {
        val permission = checkPermission()
        if (permission == PermissionStatus.DENIED) {
            queryJob?.cancel()
            lastSuccessfulScanElapsedMs = null
            _uiState.update {
                it.copy(
                    isLoading = false,
                    videos = emptyList(),
                    permissionStatus = PermissionStatus.DENIED,
                )
            }
            return
        }

        if (!forceRefresh && queryJob?.isActive == true) return
        if (forceRefresh) {
            queryJob?.cancel()
        }

        queryJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = it.videos.isEmpty(),
                    permissionStatus = permission,
                )
            }
            val list = withContext(Dispatchers.IO) {
                repository.getVideos()
            }
            lastSuccessfulScanElapsedMs = SystemClock.elapsedRealtime()
            _uiState.update {
                it.copy(
                    isLoading = false,
                    videos = list,
                    permissionStatus = permission,
                )
            }
        }
    }

    fun prepareCopy(mediaFiles: List<MediaFile>): Boolean {
        if (mediaFiles.isEmpty()) return false
        if (_uiState.value.isOperating) {
            viewModelScope.launch {
                _events.send(MediaLibraryEvent.ShowMessage("Another operation is in progress"))
            }
            return false
        }
        pendingCopyVideos = mediaFiles
        return true
    }

    fun onCopyDestinationSelected(treeUri: Uri?) {
        val mediaFiles = pendingCopyVideos
        pendingCopyVideos = emptyList()
        if (mediaFiles.isEmpty() || treeUri == null) return
        if (_uiState.value.isOperating) return

        viewModelScope.launch {
            _uiState.update { it.copy(isOperating = true) }
            var copiedCount = 0
            var failedCount = 0
            var lastFailureMessage: String? = null
            try {
                for (mediaFile in mediaFiles) {
                    when (val result = repository.copyVideoToTree(mediaFile, treeUri)) {
                        is MediaOperationResult.Success -> copiedCount++
                        is MediaOperationResult.Failure -> {
                            failedCount++
                            lastFailureMessage = result.message
                        }
                        is MediaOperationResult.WritePermissionRequired,
                        is MediaOperationResult.DeleteConfirmationRequired,
                        is MediaOperationResult.StoragePermissionRequired -> Unit
                    }
                }
            } finally {
                _uiState.update { it.copy(isOperating = false) }
            }

            if (copiedCount > 0) {
                refreshVideos()
                _events.send(MediaLibraryEvent.ClearSelection)
            }

            val message = when {
                mediaFiles.size == 1 && copiedCount == 1 -> "Copied \"${mediaFiles.first().displayName}\""
                mediaFiles.size == 1 -> lastFailureMessage ?: "Failed to copy video"
                failedCount == 0 -> "Copied $copiedCount videos"
                copiedCount > 0 -> "Copied $copiedCount of ${mediaFiles.size} videos ($failedCount failed)"
                else -> lastFailureMessage ?: "Failed to copy ${mediaFiles.size} videos"
            }
            _events.send(MediaLibraryEvent.ShowMessage(message))
        }
    }

    fun renameVideo(mediaFile: MediaFile, newDisplayName: String) {
        if (_uiState.value.isOperating) {
            viewModelScope.launch {
                _events.send(MediaLibraryEvent.ShowMessage("Another operation is in progress"))
            }
            return
        }
        executeRename(mediaFile, newDisplayName, allowPermissionPrompt = true)
    }

    fun deleteVideos(mediaFiles: List<MediaFile>) {
        if (mediaFiles.isEmpty()) return
        if (_uiState.value.isOperating) {
            viewModelScope.launch {
                _events.send(MediaLibraryEvent.ShowMessage("Another operation is in progress"))
            }
            return
        }
        executeDeleteBatch(
            mediaFiles = mediaFiles,
            deletedCount = 0,
            failedCount = 0,
            allowPermissionPrompt = true,
        )
    }

    fun onIntentSenderResult(granted: Boolean) {
        val pending = pendingOperation
        pendingOperation = null
        if (pending == null) return

        if (!granted) {
            when (pending) {
                is PendingOperation.Rename -> {
                    viewModelScope.launch {
                        _events.send(MediaLibraryEvent.ShowMessage("Permission denied"))
                    }
                }

                is PendingOperation.DeleteBatch -> {
                    if (!pending.isSystemHandled) {
                        val total = pending.alreadyDeletedCount + pending.alreadyFailedCount +
                            pending.mediaFiles.size + pending.remaining.size
                        viewModelScope.launch {
                            if (pending.alreadyDeletedCount > 0) {
                                refreshVideos()
                                _events.send(MediaLibraryEvent.ClearSelection)
                            }
                            val msg = if (total == 1) {
                                "Permission denied"
                            } else {
                                "Deleted ${pending.alreadyDeletedCount} of $total videos (permission denied)"
                            }
                            _events.send(MediaLibraryEvent.ShowMessage(msg))
                        }
                    }
                }
            }
            return
        }

        when (pending) {
            is PendingOperation.Rename -> {
                executeRename(
                    mediaFile = pending.mediaFile,
                    newDisplayName = pending.newDisplayName,
                    allowPermissionPrompt = false,
                )
            }

            is PendingOperation.DeleteBatch -> {
                if (pending.isSystemHandled) {
                    refreshVideos()
                    viewModelScope.launch {
                        _events.send(MediaLibraryEvent.ClearSelection)
                        _events.send(
                            MediaLibraryEvent.ShowMessage(formatDeletedMessage(pending.mediaFiles))
                        )
                    }
                } else {
                    executeDeleteBatch(
                        mediaFiles = pending.mediaFiles,
                        remainingAfterCurrent = pending.remaining,
                        deletedCount = pending.alreadyDeletedCount,
                        failedCount = pending.alreadyFailedCount,
                        allowPermissionPrompt = false,
                    )
                }
            }
        }
    }

    fun onWriteStoragePermissionResult(granted: Boolean) {
        val pending = pendingOperation
        pendingOperation = null
        if (pending == null) return

        if (!granted) {
            viewModelScope.launch {
                _events.send(
                    MediaLibraryEvent.ShowMessage("Storage write permission is required")
                )
            }
            return
        }

        when (pending) {
            is PendingOperation.Rename -> {
                executeRename(
                    mediaFile = pending.mediaFile,
                    newDisplayName = pending.newDisplayName,
                    allowPermissionPrompt = false,
                )
            }

            is PendingOperation.DeleteBatch -> {
                executeDeleteBatch(
                    mediaFiles = pending.mediaFiles,
                    remainingAfterCurrent = pending.remaining,
                    deletedCount = pending.alreadyDeletedCount,
                    failedCount = pending.alreadyFailedCount,
                    allowPermissionPrompt = false,
                )
            }
        }
    }

    fun onExternalActionError(message: String) {
        pendingCopyVideos = emptyList()
        pendingOperation = null
        viewModelScope.launch {
            _events.send(MediaLibraryEvent.ShowMessage(message))
        }
    }

    private fun executeRename(
        mediaFile: MediaFile,
        newDisplayName: String,
        allowPermissionPrompt: Boolean,
    ) {
        val trimmedName = newDisplayName.trim()
        viewModelScope.launch {
            _uiState.update { it.copy(isOperating = true) }
            val result = try {
                repository.renameVideo(
                    mediaFile = mediaFile,
                    newDisplayName = trimmedName,
                    allowPermissionPrompt = allowPermissionPrompt,
                )
            } finally {
                _uiState.update { it.copy(isOperating = false) }
            }

            when (result) {
                is MediaOperationResult.Success -> {
                    refreshVideos()
                    _events.send(MediaLibraryEvent.ShowMessage("Renamed to \"$trimmedName\""))
                }

                is MediaOperationResult.WritePermissionRequired -> {
                    pendingOperation = PendingOperation.Rename(mediaFile, trimmedName)
                    _events.send(MediaLibraryEvent.LaunchIntentSender(result.intentSender))
                }

                is MediaOperationResult.StoragePermissionRequired -> {
                    pendingOperation = PendingOperation.Rename(mediaFile, trimmedName)
                    _events.send(MediaLibraryEvent.RequestWriteStoragePermission)
                }

                is MediaOperationResult.Failure -> {
                    _events.send(MediaLibraryEvent.ShowMessage(result.message))
                }

                is MediaOperationResult.DeleteConfirmationRequired -> Unit
            }
        }
    }

    private fun executeDeleteBatch(
        mediaFiles: List<MediaFile>,
        remainingAfterCurrent: List<MediaFile> = emptyList(),
        deletedCount: Int,
        failedCount: Int,
        allowPermissionPrompt: Boolean,
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isOperating = true) }
            var currentDeleted = deletedCount
            var currentFailed = failedCount
            var lastFailureMessage: String? = null
            var pausedForPrompt = false
            val allQueue = mediaFiles + remainingAfterCurrent
            val totalCount = currentDeleted + currentFailed + allQueue.size

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    when (val result = repository.deleteVideos(allQueue, allowPermissionPrompt)) {
                        is MediaOperationResult.DeleteConfirmationRequired -> {
                            pendingOperation = PendingOperation.DeleteBatch(
                                mediaFiles = allQueue,
                                isSystemHandled = true,
                            )
                            _events.send(MediaLibraryEvent.LaunchIntentSender(result.intentSender))
                            pausedForPrompt = true
                        }
                        is MediaOperationResult.Success -> {
                            currentDeleted += allQueue.size
                        }
                        is MediaOperationResult.Failure -> {
                            currentFailed += allQueue.size
                            lastFailureMessage = result.message
                        }
                        is MediaOperationResult.WritePermissionRequired,
                        is MediaOperationResult.StoragePermissionRequired -> Unit
                    }
                } else {
                    for (index in allQueue.indices) {
                        val file = allQueue[index]
                        val allowPromptForFile = if (index < mediaFiles.size) allowPermissionPrompt else true
                        when (val result = repository.deleteVideo(file, allowPromptForFile)) {
                            is MediaOperationResult.Success -> {
                                currentDeleted++
                            }
                            is MediaOperationResult.WritePermissionRequired -> {
                                pendingOperation = PendingOperation.DeleteBatch(
                                    mediaFiles = listOf(file),
                                    isSystemHandled = false,
                                    alreadyDeletedCount = currentDeleted,
                                    alreadyFailedCount = currentFailed,
                                    remaining = allQueue.subList(index + 1, allQueue.size),
                                )
                                _events.send(MediaLibraryEvent.LaunchIntentSender(result.intentSender))
                                pausedForPrompt = true
                                break
                            }
                            is MediaOperationResult.StoragePermissionRequired -> {
                                pendingOperation = PendingOperation.DeleteBatch(
                                    mediaFiles = allQueue.subList(index, allQueue.size),
                                    isSystemHandled = false,
                                    alreadyDeletedCount = currentDeleted,
                                    alreadyFailedCount = currentFailed,
                                )
                                _events.send(MediaLibraryEvent.RequestWriteStoragePermission)
                                pausedForPrompt = true
                                break
                            }
                            is MediaOperationResult.Failure -> {
                                currentFailed++
                                lastFailureMessage = result.message
                            }
                            is MediaOperationResult.DeleteConfirmationRequired -> Unit
                        }
                    }
                }
            } finally {
                _uiState.update { it.copy(isOperating = false) }
            }

            if (pausedForPrompt) return@launch

            if (currentDeleted > 0) {
                refreshVideos()
                _events.send(MediaLibraryEvent.ClearSelection)
            }

            val message = when {
                totalCount == 1 && currentDeleted == 1 -> formatDeletedMessage(allQueue)
                totalCount == 1 -> lastFailureMessage ?: "Failed to delete video"
                currentFailed == 0 -> "Deleted $currentDeleted videos"
                currentDeleted > 0 -> "Deleted $currentDeleted of $totalCount videos ($currentFailed failed)"
                else -> lastFailureMessage ?: "Failed to delete $totalCount videos"
            }
            _events.send(MediaLibraryEvent.ShowMessage(message))
        }
    }

    private fun formatDeletedMessage(mediaFiles: List<MediaFile>): String =
        if (mediaFiles.size == 1) {
            "Deleted \"${mediaFiles.first().displayName}\""
        } else {
            "Deleted ${mediaFiles.size} videos"
        }

    companion object {
        private const val RESCAN_COOLDOWN_MS = 2_000L

        fun factory(context: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    MediaLibraryViewModel(
                        application = context.applicationContext as Application,
                        repository = MediaStoreRepository(context.applicationContext),
                    ) as T
            }
    }
}
