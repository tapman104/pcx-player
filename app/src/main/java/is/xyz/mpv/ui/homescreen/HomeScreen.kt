package `is`.xyz.mpv.ui.homescreen

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import `is`.xyz.mpv.feature.library.MediaFile
import `is`.xyz.mpv.feature.library.MediaLibraryEvent
import `is`.xyz.mpv.feature.library.MediaLibraryViewModel
import `is`.xyz.mpv.feature.library.PermissionStatus
import kotlinx.coroutines.launch

enum class LibraryViewMode { GRID, LIST }

@Immutable
data class LibrarySelectionState(
    val selectedIds: Set<Long> = emptySet(),
) {
    val isSelectionMode: Boolean
        get() = selectedIds.isNotEmpty()

    val count: Int
        get() = selectedIds.size

    fun toggleSelection(id: Long): LibrarySelectionState =
        copy(
            selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id,
        )

    fun selectAll(allIds: Collection<Long>): LibrarySelectionState =
        copy(selectedIds = allIds.toSet())

    fun clearSelection(): LibrarySelectionState =
        LibrarySelectionState()

    fun retainOnly(validIds: Set<Long>): LibrarySelectionState =
        if (selectedIds.all { it in validIds }) this
        else copy(selectedIds = selectedIds.intersect(validIds))
}

val LibrarySelectionStateSaver: Saver<LibrarySelectionState, LongArray> = Saver(
    save = { it.selectedIds.toLongArray() },
    restore = { LibrarySelectionState(it.toSet()) },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenFileClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onVideoClick: (MediaFile) -> Unit,
    viewModel: MediaLibraryViewModel = viewModel(
        factory = MediaLibraryViewModel.factory(LocalContext.current)
    ),
) {
    val uiState by viewModel.uiState.collectAsState()

    var isSearching by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val context = LocalContext.current
    val appContext = context.applicationContext
    val filterPreferences = remember(appContext) {
        LibraryFilterPreferences(appContext)
    }
    var filterState by rememberSaveable(stateSaver = LibraryFilterStateSaver) {
        mutableStateOf(filterPreferences.load())
    }

    // Persist each change, including Reset, so the selection survives app relaunch.
    LaunchedEffect(filterState) {
        filterPreferences.save(filterState)
    }
    var isFilterSheetOpen by remember { mutableStateOf(false) }
    var viewMode by rememberSaveable { mutableStateOf(filterPreferences.loadViewMode()) }
    LaunchedEffect(viewMode) {
        filterPreferences.saveViewMode(viewMode)
    }

    var selectionState by rememberSaveable(stateSaver = LibrarySelectionStateSaver) {
        mutableStateOf(LibrarySelectionState())
    }
    var renameDialogVideoId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleteDialogVideoIds by rememberSaveable { mutableStateOf<List<Long>>(emptyList()) }

    val snackbarHostState = remember { SnackbarHostState() }

    val filteredAndSortedVideos by remember {
        derivedStateOf { applyLibraryFilter(uiState.videos, filterState) }
    }

    val displayedVideos by remember {
        derivedStateOf {
            if (!isSearching || searchQuery.isBlank()) {
                filteredAndSortedVideos
            } else {
                filteredAndSortedVideos.filter {
                    it.displayName.contains(searchQuery, ignoreCase = true)
                }
            }
        }
    }

    val renameDialogVideo = renameDialogVideoId?.let { id ->
        uiState.videos.firstOrNull { it.id == id }
    }
    val deleteDialogVideos = remember(deleteDialogVideoIds, uiState.videos) {
        val idSet = deleteDialogVideoIds.toSet()
        uiState.videos.filter { it.id in idSet }
    }
    val selectedVideos = remember(selectionState.selectedIds, displayedVideos) {
        displayedVideos.filter { it.id in selectionState.selectedIds }
    }

    // Prune stale IDs if videos are deleted, filtered, or searched out.
    LaunchedEffect(displayedVideos) {
        selectionState = selectionState.retainOnly(displayedVideos.map { it.id }.toSet())
    }

    fun closeSearch() {
        isSearching = false
        searchQuery = ""
    }

    BackHandler(enabled = selectionState.isSelectionMode) {
        selectionState = selectionState.clearSelection()
    }
    BackHandler(enabled = isSearching && !selectionState.isSelectionMode) {
        closeSearch()
    }

    val permissionsToRequest = remember {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                arrayOf(
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                )
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            }

            else -> {
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.loadVideos()
    }

    val copyFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        viewModel.onCopyDestinationSelected(treeUri)
    }

    val intentSenderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        viewModel.onIntentSenderResult(result.resultCode == Activity.RESULT_OK)
    }

    val writePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onWriteStoragePermissionResult(granted)
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is MediaLibraryEvent.LaunchIntentSender -> {
                    try {
                        intentSenderLauncher.launch(
                            IntentSenderRequest.Builder(event.intentSender).build()
                        )
                    } catch (e: Exception) {
                        viewModel.onExternalActionError("Unable to open system permission dialog")
                    }
                }

                is MediaLibraryEvent.RequestWriteStoragePermission -> {
                    writePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }

                is MediaLibraryEvent.ShowMessage -> {
                    launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(event.message)
                    }
                }

                is MediaLibraryEvent.ClearSelection -> {
                    selectionState = selectionState.clearSelection()
                }
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onResume()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .navigationBarsPadding()
                    .padding(bottom = 84.dp),
            )
        },
        topBar = {
            when {
                selectionState.isSelectionMode -> {
                    SelectionTopBar(
                        selectedCount = selectionState.count,
                        totalCount = displayedVideos.size,
                        onCloseClick = { selectionState = selectionState.clearSelection() },
                        onSelectAllClick = {
                            selectionState = selectionState.selectAll(displayedVideos.map { it.id })
                        },
                        onDeselectAllClick = {
                            selectionState = selectionState.clearSelection()
                        },
                        onShareClick = {
                            shareVideos(
                                context = context,
                                videos = selectedVideos,
                                onError = { viewModel.onExternalActionError(it) },
                            )
                        },
                    )
                }

                isSearching -> {
                    TopAppBar(
                        navigationIcon = {
                            IconButton(onClick = { closeSearch() }) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Close search",
                                )
                            }
                        },
                        title = {
                            LibrarySearchField(
                                query = searchQuery,
                                onQueryChange = { searchQuery = it },
                            )
                        },
                        actions = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        imageVector = Icons.Filled.Clear,
                                        contentDescription = "Clear search",
                                    )
                                }
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                            titleContentColor = MaterialTheme.colorScheme.onBackground,
                            actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                        ),
                    )
                }

                else -> {
                    TopAppBar(
                        title = {
                            Text(
                                text = "Library",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        actions = {
                            IconButton(onClick = { isSearching = true }) {
                                Icon(
                                    imageVector = Icons.Filled.Search,
                                    contentDescription = "Search",
                                )
                            }
                            IconButton(onClick = { isFilterSheetOpen = true }) {
                                Icon(
                                    imageVector = Icons.Filled.FilterList,
                                    contentDescription = "Filter and sort",
                                    tint = if (!filterState.isDefault) MaterialTheme.colorScheme.primary
                                    else LocalContentColor.current,
                                )
                            }
                            IconButton(onClick = onOpenFileClick) {
                                Icon(
                                    imageVector = Icons.Filled.FileOpen,
                                    contentDescription = "Open video",
                                )
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            titleContentColor = MaterialTheme.colorScheme.onBackground,
                            actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                        ),
                    )
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.surfaceVariant,
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when {
                    uiState.isLoading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }

                    uiState.permissionStatus == PermissionStatus.DENIED -> {
                        LibraryStatusState(
                            icon = Icons.Filled.Lock,
                            title = "Permission Required",
                            message = "Allow access to your video library to view and play videos.",
                            actionLabel = "Grant Permission",
                            onAction = { permissionLauncher.launch(permissionsToRequest) },
                        )
                    }

                    uiState.permissionStatus == PermissionStatus.PARTIAL && uiState.videos.isEmpty() -> {
                        LibraryStatusState(
                            icon = Icons.Filled.VideoLibrary,
                            title = "Limited Access Granted",
                            message = "No videos are currently selected. Grant full access or select videos to display.",
                            actionLabel = "Select Videos",
                            onAction = { permissionLauncher.launch(permissionsToRequest) },
                        )
                    }

                    uiState.videos.isEmpty() -> {
                        LibraryStatusState(
                            icon = Icons.Filled.VideoLibrary,
                            title = "No videos found",
                            message = "Videos stored on this device will appear here.",
                        )
                    }

                    uiState.videos.isNotEmpty() && displayedVideos.isEmpty() -> {
                        LibraryStatusState(
                            icon = Icons.Filled.Search,
                            title = "No matching videos",
                            message = "Try adjusting your search or filter.",
                        )
                    }

                    else -> {
                        val handleItemClick: (MediaFile) -> Unit = { video ->
                            if (selectionState.isSelectionMode) {
                                selectionState = selectionState.toggleSelection(video.id)
                            } else {
                                onVideoClick(video)
                            }
                        }
                        val handleItemLongClick: (MediaFile) -> Unit = { video ->
                            selectionState = selectionState.toggleSelection(video.id)
                        }
                        when (viewMode) {
                            LibraryViewMode.GRID -> VideoGrid(
                                videos = displayedVideos,
                                selectedIds = selectionState.selectedIds,
                                isSelectionMode = selectionState.isSelectionMode,
                                onVideoClick = handleItemClick,
                                onVideoLongClick = handleItemLongClick,
                                contentPadding = PaddingValues(
                                    start = 16.dp,
                                    top = 12.dp,
                                    end = 16.dp,
                                    bottom = 96.dp,
                                ),
                            )

                            LibraryViewMode.LIST -> VideoList(
                                videos = displayedVideos,
                                selectedIds = selectionState.selectedIds,
                                isSelectionMode = selectionState.isSelectionMode,
                                onVideoClick = handleItemClick,
                                onVideoLongClick = handleItemLongClick,
                                contentPadding = PaddingValues(
                                    start = 8.dp,
                                    top = 6.dp,
                                    end = 8.dp,
                                    bottom = 96.dp,
                                ),
                            )
                        }
                    }
                }

                if (uiState.isOperating) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter),
                    )
                }

                if (selectionState.isSelectionMode) {
                    SelectionActionBar(
                        canRename = selectionState.count == 1,
                        onCopyClick = {
                            if (viewModel.prepareCopy(selectedVideos)) {
                                try {
                                    copyFolderLauncher.launch(null)
                                } catch (e: Exception) {
                                    viewModel.onExternalActionError("No folder picker available on this device")
                                }
                            }
                        },
                        onRenameClick = {
                            renameDialogVideoId = selectedVideos.firstOrNull()?.id
                        },
                        onDeleteClick = {
                            // On Android 11+ (API 30+), MediaStore.createDeleteRequest shows the system
                            // confirmation dialog directly, so only show an in-app confirmation on API < 30.
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                viewModel.deleteVideos(selectedVideos)
                            } else {
                                deleteDialogVideoIds = selectedVideos.map { it.id }
                            }
                        },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                } else {
                    FloatingPillNav(
                        selectedTab = 0,
                        onHomeClick = { /* Already on Home */ },
                        onSettingsClick = onSettingsClick,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }

    if (renameDialogVideo != null) {
        RenameVideoDialog(
            mediaFile = renameDialogVideo,
            onDismiss = { renameDialogVideoId = null },
            onConfirm = { newFullName ->
                renameDialogVideoId = null
                selectionState = selectionState.clearSelection()
                viewModel.renameVideo(renameDialogVideo, newFullName)
            },
        )
    }

    if (deleteDialogVideos.isNotEmpty()) {
        DeleteConfirmDialog(
            mediaFiles = deleteDialogVideos,
            onDismiss = { deleteDialogVideoIds = emptyList() },
            onConfirm = {
                deleteDialogVideoIds = emptyList()
                viewModel.deleteVideos(deleteDialogVideos)
            },
        )
    }

    LibraryFilterSheet(
        visible = isFilterSheetOpen,
        filterState = filterState,
        viewMode = viewMode,
        onFilterChange = { filterState = it },
        onViewModeChange = { viewMode = it },
        onDismiss = { isFilterSheetOpen = false },
    )
}

@Composable
private fun RenameVideoDialog(
    mediaFile: MediaFile,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val (initialBaseName, extension) = remember(mediaFile.id, mediaFile.displayName) {
        splitFileName(mediaFile.displayName)
    }
    var nameInput by remember(mediaFile.id, mediaFile.displayName) {
        mutableStateOf(initialBaseName)
    }

    val trimmed = nameInput.trim()
    val hasInvalidChars = trimmed.any { it == '/' || it == '\\' || it == '\u0000' } ||
        trimmed == "." || trimmed == ".."
    val newFullName = trimmed + extension
    val isUnchanged = newFullName == mediaFile.displayName
    val isError = hasInvalidChars || (nameInput.isNotEmpty() && trimmed.isEmpty())
    val canSubmit = trimmed.isNotEmpty() && !hasInvalidChars && !isUnchanged

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename video") },
        text = {
            OutlinedTextField(
                value = nameInput,
                onValueChange = { nameInput = it },
                label = { Text("File name") },
                suffix = if (extension.isNotEmpty()) {
                    { Text(extension) }
                } else {
                    null
                },
                singleLine = true,
                isError = isError,
                supportingText = if (hasInvalidChars) {
                    { Text("File name contains invalid characters") }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(newFullName) },
                enabled = canSubmit,
            ) {
                Text("Rename")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun DeleteConfirmDialog(
    mediaFiles: List<MediaFile>,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = if (mediaFiles.size == 1) "Delete video?" else "Delete ${mediaFiles.size} videos?"
    val message = if (mediaFiles.size == 1) {
        "Delete \"${mediaFiles.first().displayName}\"? This will permanently remove the video from your device."
    } else {
        "Delete ${mediaFiles.size} selected videos? This will permanently remove them from your device."
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

private fun splitFileName(displayName: String): Pair<String, String> {
    val dotIndex = displayName.lastIndexOf('.')
    return if (dotIndex > 0 && dotIndex < displayName.length - 1) {
        displayName.substring(0, dotIndex) to displayName.substring(dotIndex)
    } else {
        displayName to ""
    }
}

@Composable
private fun LibraryStatusState(
    icon: ImageVector,
    title: String,
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, top = 16.dp, end = 24.dp, bottom = 88.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (actionLabel != null && onAction != null) {
            Spacer(modifier = Modifier.height(24.dp))
            Button(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

private fun shareVideos(
    context: Context,
    videos: List<MediaFile>,
    onError: (String) -> Unit,
) {
    if (videos.isEmpty()) return

    val sendIntent = if (videos.size == 1) {
        Intent(Intent.ACTION_SEND).apply {
            type = "video/*"
            putExtra(Intent.EXTRA_STREAM, videos.first().uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "video/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(videos.map { it.uri }))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    val title = if (videos.size == 1) "Share video" else "Share ${videos.size} videos"
    val chooserIntent = Intent.createChooser(sendIntent, title).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    try {
        context.startActivity(chooserIntent)
    } catch (e: Exception) {
        onError("Unable to open share sheet")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionTopBar(
    selectedCount: Int,
    totalCount: Int,
    onCloseClick: () -> Unit,
    onSelectAllClick: () -> Unit,
    onDeselectAllClick: () -> Unit,
    onShareClick: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onCloseClick) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Exit selection mode",
                )
            }
        },
        title = {
            Box {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { menuExpanded = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "$selectedCount / $totalCount Selected",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        imageVector = Icons.Filled.ArrowDropDown,
                        contentDescription = "Selection options",
                    )
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Select all") },
                        enabled = selectedCount < totalCount,
                        onClick = {
                            menuExpanded = false
                            onSelectAllClick()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Deselect all") },
                        enabled = selectedCount > 0,
                        onClick = {
                            menuExpanded = false
                            onDeselectAllClick()
                        },
                    )
                }
            }
        },
        actions = {
            IconButton(onClick = onShareClick) {
                Icon(
                    imageVector = Icons.Filled.Share,
                    contentDescription = "Share",
                )
            }
            // Reserved for future selection actions (Play, Info, Lock).
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
            titleContentColor = MaterialTheme.colorScheme.onBackground,
            actionIconContentColor = MaterialTheme.colorScheme.onBackground,
        ),
    )
}

@Composable
private fun SelectionActionBar(
    canRename: Boolean,
    onCopyClick: () -> Unit,
    onRenameClick: () -> Unit,
    onDeleteClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .padding(bottom = 24.dp)
            .navigationBarsPadding(),
        shape = RoundedCornerShape(percent = 50),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f),
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            SelectionActionButton(
                icon = Icons.Filled.ContentCopy,
                label = "Copy",
                enabled = true,
                onClick = onCopyClick,
            )
            SelectionActionButton(
                icon = Icons.Filled.Edit,
                label = "Rename",
                enabled = canRename,
                onClick = onRenameClick,
            )
            SelectionActionButton(
                icon = Icons.Filled.Delete,
                label = "Delete",
                enabled = true,
                tint = MaterialTheme.colorScheme.error,
                onClick = onDeleteClick,
            )
        }
    }
}

@Composable
private fun SelectionActionButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val contentColor = if (enabled) tint else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    Surface(
        shape = RoundedCornerShape(percent = 50),
        color = Color.Transparent,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = contentColor,
            )
        }
    }
}

@Composable
private fun FloatingPillNav(
    selectedTab: Int,
    onHomeClick: () -> Unit,
    onSettingsClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .padding(bottom = 24.dp)
            .navigationBarsPadding(),
        shape = RoundedCornerShape(percent = 50),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f),
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(percent = 50),
                color = if (selectedTab == 0) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                modifier = Modifier.clickable(onClick = onHomeClick),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Home,
                        contentDescription = "Home",
                        tint = if (selectedTab == 0) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Home",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selectedTab == 0) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(percent = 50),
                color = if (selectedTab == 1) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                modifier = Modifier.clickable(onClick = onSettingsClick),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = "Settings",
                        tint = if (selectedTab == 1) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selectedTab == 1) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

}