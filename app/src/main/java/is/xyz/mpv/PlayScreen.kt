package `is`.xyz.mpv

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import `is`.xyz.mpv.state.VideoDisplayMode
import `is`.xyz.mpv.ui.player.AudioTrackSheet
import `is`.xyz.mpv.ui.player.GestureIndicator
import `is`.xyz.mpv.ui.player.GestureIndicatorOverlay
import `is`.xyz.mpv.ui.player.MoreOptionsSheet
import `is`.xyz.mpv.ui.player.PlayerBottomBar
import `is`.xyz.mpv.ui.player.PlayerTopBar
import `is`.xyz.mpv.ui.player.SeekSource
import `is`.xyz.mpv.ui.player.SlideToUnlock
import `is`.xyz.mpv.ui.player.SubtitleTrackSheet
import `is`.xyz.mpv.ui.player.VideoSurface
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private val SUBTITLE_PICKER_MIME_TYPES = arrayOf(
    "application/x-subrip",
    "text/vtt",
    "text/x-ssa",
    "application/x-ssa",
    "text/x-ass",
    "application/x-ass",
    "text/plain",
    "application/octet-stream",
    "*/*",
)

private enum class TrackDialogType {
    NONE,
    AUDIO,
    SUBTITLE,
    MORE_OPTIONS
}

private data class GestureState(
    val indicator: GestureIndicator? = null,
    val isLongPressActive: MutableState<Boolean> = mutableStateOf(false),
    val doubleTapAccumulatedDelta: Double = 0.0,
    val doubleTapStartSec: Double = 0.0,
    val seekStartSec: Double = 0.0,
    val seekAccumulatedDelta: Double = 0.0,
)

@Composable
fun PlayScreen(
    onOpenFileClick: (() -> Unit)? = null,
    onBackClick: (() -> Unit)? = null,
    onControlsVisibilityChanged: ((Boolean) -> Unit)? = null,
    isPipMode: Boolean = false,
    onPipClick: (() -> Unit)? = null,
    viewModel: PlayerViewModel = viewModel(
        factory = PlayerViewModel.factory(
            LocalContext.current
        )
    )
) {
    val uiState by viewModel.uiState.collectAsState()
    val orientationState by viewModel.orientationState.collectAsState()
    val subFontSize by viewModel.subFontSize.collectAsState()
    val subPos by viewModel.subPos.collectAsState()
    val decoderMode by viewModel.decoderMode.collectAsState()
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher

    val subtitlePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.addExternalSubtitle(uri)
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.subtitleError.collect { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    // Brightness gesture overrides window.attributes.screenBrightness, which otherwise
    // stays overridden (system auto-brightness stays disabled) after leaving this screen.
    // Reset it to "follow system" on dispose.
    DisposableEffect(Unit) {
        onDispose {
            var ctx: android.content.Context? = context
            while (ctx is android.content.ContextWrapper && ctx !is Activity) {
                ctx = ctx.baseContext
            }
            (ctx as? Activity)?.window?.let { window ->
                val params = window.attributes
                params.screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = params
            }
        }
    }

    var isLocked by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(false) }
    var activeDialog by remember { mutableStateOf(TrackDialogType.NONE) }
    val gestureState = remember { mutableStateOf(GestureState()) }
    var hideTimerTrigger by remember { mutableStateOf(0) }
    var isSeekBarDragging by remember { mutableStateOf(false) }
    var topBarHeight by remember { mutableStateOf(0.dp) }
    var bottomBarHeight by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current

    fun resetHideTimer() {
        hideTimerTrigger++
    }

    // Single owner of the auto-hide control-visibility countdown.
    LaunchedEffect(
        isPipMode,
        isLocked,
        controlsVisible,
        uiState.isPlaying,
        activeDialog,
        gestureState.value.indicator,
        isSeekBarDragging,
        hideTimerTrigger,
    ) {
        if (
            !isPipMode &&
            !isLocked &&
            controlsVisible &&
            uiState.isPlaying == true &&
            activeDialog == TrackDialogType.NONE &&
            gestureState.value.indicator == null &&
            !isSeekBarDragging
        ) {
            delay(5_000)
            controlsVisible = false
        }
    }

    LaunchedEffect(isPipMode) {
        if (isPipMode) {
            activeDialog = TrackDialogType.NONE
            controlsVisible = false
            gestureState.value = gestureState.value.copy(indicator = null)
        }
    }

    LaunchedEffect(gestureState.value.indicator, gestureState.value.isLongPressActive.value) {
        val currentIndicator = gestureState.value.indicator
        if (currentIndicator != null) {
            controlsVisible = false
            if (gestureState.value.isLongPressActive.value || currentIndicator is GestureIndicator.Zoom) {
                return@LaunchedEffect
            }
            val timeoutMs = if (currentIndicator is GestureIndicator.Seek && currentIndicator.source == SeekSource.DOUBLE_TAP) {
                700L
            } else {
                600L
            }
            delay(timeoutMs)
            if (!gestureState.value.isLongPressActive.value) {
                gestureState.value = gestureState.value.copy(
                    indicator = null,
                    doubleTapAccumulatedDelta = 0.0,
                )
            }
        }
    }

    LaunchedEffect(controlsVisible, isSeekBarDragging, isPipMode) {
        viewModel.setProgressUiState(
            controlsVisible = controlsVisible,
            isSeekBarDragging = isSeekBarDragging,
            isPipMode = isPipMode,
        )
    }

    LaunchedEffect(controlsVisible) {
        onControlsVisibilityChanged?.invoke(controlsVisible)
        if (!controlsVisible) {
            topBarHeight = 0.dp
            bottomBarHeight = 0.dp
        }
    }

    LaunchedEffect(uiState.currentFileName) {
        controlsVisible = false
    }

    BackHandler(enabled = !isPipMode && activeDialog != TrackDialogType.NONE) {
        activeDialog = TrackDialogType.NONE
        resetHideTimer()
    }

    val handleBack: () -> Unit = onBackClick ?: {
        if (backDispatcher?.hasEnabledCallbacks() == true) {
            backDispatcher.onBackPressed()
        } else {
            (context as? Activity)?.finish()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Base layer: Fullscreen video surface
        VideoSurface(
            engine = viewModel.engine,
            modifier = Modifier.fillMaxSize()
        )

        // Opaque shutter above VideoSurface while initial/restored playback is pending.
        // Keeps SurfaceView continuously mounted and attached.
        VideoShutterHost(
            isVisibleFlow = viewModel.isShutterVisible,
            modifier = Modifier.fillMaxSize()
        )

        if (!isPipMode) {
            // Mid layer: unified gesture surface
            Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = topBarHeight, bottom = bottomBarHeight)
                .playerGestureHandler(
                    isGestureLocked = isLocked,
                    isLongPressActive = gestureState.value.isLongPressActive,
                    onSingleTap = {
                        if (activeDialog == TrackDialogType.NONE) {
                            controlsVisible = !controlsVisible
                            if (controlsVisible) resetHideTimer()
                        }
                    },
                    onSeekGestureStart = {
                        gestureState.value = gestureState.value.copy(
                            doubleTapAccumulatedDelta = 0.0,
                            seekStartSec = viewModel.currentRawPositionSec(),
                            seekAccumulatedDelta = 0.0,
                        )
                    },
                    onSeekBy = { delta, source ->
                        handleSeekByGesture(delta, source, gestureState, viewModel)
                    },
                    onSpeedChange = { speed ->
                        val state = gestureState.value
                        viewModel.setSpeed(speed.toDouble())
                        gestureState.value = state.copy(
                            doubleTapAccumulatedDelta = 0.0,
                            indicator = if (state.isLongPressActive.value) GestureIndicator.Speed(speed) else state.indicator,
                        )
                    },
                    onZoomBy = { factor ->
                        val state = gestureState.value
                        viewModel.zoomBy(factor)
                        gestureState.value = state.copy(
                            doubleTapAccumulatedDelta = 0.0,
                            indicator = if (state.indicator !is GestureIndicator.Zoom) GestureIndicator.Zoom(1f) else state.indicator,
                        )
                    },
                    onDoubleTap = {
                        controlsVisible = !controlsVisible
                        if (controlsVisible) resetHideTimer()
                    },
                    getCurrentSpeed = { viewModel.getCurrentSpeed() },
                    onVolumeChange = { level, max ->
                        gestureState.value = gestureState.value.copy(
                            doubleTapAccumulatedDelta = 0.0,
                            indicator = GestureIndicator.Volume(level, max),
                        )
                    },
                    onBrightnessChange = { level ->
                        gestureState.value = gestureState.value.copy(
                            doubleTapAccumulatedDelta = 0.0,
                            indicator = GestureIndicator.Brightness(level),
                        )
                    },
                )
        )

        // Overlay: Center play/pause button
        Box(
            modifier = Modifier.align(Alignment.Center)
        ) {
            AnimatedVisibility(
                visible = controlsVisible,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                IconButton(
                    onClick = {
                        resetHideTimer()
                        viewModel.togglePlayPause()
                    },
                    enabled = uiState.isEngineReady && uiState.isPlaying != null,
                    modifier = Modifier.size(80.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                color = Color.Black.copy(alpha = 0.4f),
                                shape = CircleShape
                            )
                    ) {
                        when (uiState.isPlaying) {
                            true -> Icon(
                                imageVector = Icons.Filled.Pause,
                                contentDescription = "Pause",
                                tint = Color.White,
                                modifier = Modifier.size(52.dp)
                            )
                            false -> Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = "Play",
                                tint = Color.White,
                                modifier = Modifier.size(52.dp)
                            )
                            null -> CircularProgressIndicator(
                                modifier = Modifier.size(40.dp),
                                color = Color.White,
                                strokeWidth = 3.dp
                            )
                        }
                    }
                }
            }
        }

        // Overlay: Top app bar with back navigation and title
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .onGloballyPositioned {
                    if (controlsVisible) {
                        topBarHeight = with(density) { it.size.height.toDp() }
                    }
                }
        ) {
            PlayerTopBar(
                title = uiState.currentFileName,
                isEngineReady = uiState.isEngineReady,
                onBackClick = {
                    resetHideTimer()
                    handleBack()
                },
                onOpenFileClick = onOpenFileClick?.let { onClick ->
                    {
                        resetHideTimer()
                        onClick()
                    }
                },
                onAudioTrackClick = {
                    activeDialog = TrackDialogType.AUDIO
                },
                onSubtitleTrackClick = {
                    activeDialog = TrackDialogType.SUBTITLE
                },
                onMoreClick = {
                    activeDialog = TrackDialogType.MORE_OPTIONS
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Overlay: Bottom app bar with seek bar
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .onGloballyPositioned {
                    if (controlsVisible) {
                        bottomBarHeight = with(density) { it.size.height.toDp() }
                    }
                }
        ) {
            PlayerBottomBarHost(
                playbackProgressFlow = viewModel.playbackProgress,
                isEnabled = uiState.isEngineReady,
                displayModeFlow = viewModel.displayMode,
                controlsVisible = controlsVisible,
                onSeek = { pos ->
                    isSeekBarDragging = false
                    viewModel.seekTo(pos)
                    controlsVisible = true
                    resetHideTimer()
                },
                onSeekStarted = {
                    isSeekBarDragging = true
                },
                onSeekCancelled = {
                    isSeekBarDragging = false
                },
                onRotateClick = {
                    viewModel.toggleOrientationOverride { configuration.orientation }
                    resetHideTimer()
                },
                onDisplayModeClick = {
                    viewModel.toggleDisplayMode()
                    resetHideTimer()
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Overlay: Gesture indicators
        // Calculate the actual rendered video content rectangle to account for letterboxing / pillarboxing.
        // We obtain the video's intrinsic dimensions and rotation from viewModel.orientationState
        // (sourced directly from mpv's reported width, height, and video-rotate properties)
        // and container dimensions from BoxWithConstraints (maxWidth, maxHeight).
        val rotation = ((orientationState.videoRotationDegrees % 360) + 360) % 360
        val isSwapped = rotation == 90 || rotation == 270
        val effectiveVideoWidth = if (isSwapped) orientationState.videoHeight else orientationState.videoWidth
        val effectiveVideoHeight = if (isSwapped) orientationState.videoWidth else orientationState.videoHeight

        val containerWidth = maxWidth
        val containerHeight = maxHeight
        val (visibleVideoWidth, pillarboxPadding) = if (effectiveVideoWidth > 0 && effectiveVideoHeight > 0 && containerHeight.value > 0f) {
            val videoAspect = effectiveVideoWidth.toFloat() / effectiveVideoHeight.toFloat()
            val containerAspect = containerWidth.value / containerHeight.value
            if (containerAspect > videoAspect) {
                // Container is wider than the video: pillarboxed with black bars on left and right.
                val visibleW = containerHeight * videoAspect
                val pillarbox = (containerWidth - visibleW) / 2f
                visibleW to pillarbox
            } else {
                // Container is taller than (or equal to) the video: letterboxed with black bars on top and bottom.
                // Horizontally, the video spans the full container width.
                containerWidth to 0.dp
            }
        } else {
            containerWidth to 0.dp
        }
        val doubleTapSidePadding = pillarboxPadding + (visibleVideoWidth * 0.11f)

        GestureIndicatorHost(
            indicator = gestureState.value.indicator,
            currentZoomFlow = viewModel.currentZoom,
            onDismissZoom = {
                gestureState.value = gestureState.value.copy(indicator = null)
            },
            doubleTapSidePadding = doubleTapSidePadding
        )
        AudioTrackSheet(
            visible = activeDialog == TrackDialogType.AUDIO,
            tracks = uiState.trackState.audioTracks,
            selectedTrackId = uiState.trackState.selectedAudioId,
            onSelect = { trackId ->
                viewModel.selectAudioTrack(trackId)
                activeDialog = TrackDialogType.NONE
                resetHideTimer()
            },
            onDismiss = {
                activeDialog = TrackDialogType.NONE
                resetHideTimer()
            }
        )

        SubtitleTrackSheet(
            visible = activeDialog == TrackDialogType.SUBTITLE,
            tracks = uiState.trackState.subtitleTracks,
            selectedTrackId = uiState.trackState.selectedSubtitleId,
            onSelect = { trackId ->
                viewModel.selectSubtitleTrack(trackId)
                activeDialog = TrackDialogType.NONE
                resetHideTimer()
            },
            onAddSubtitleClick = {
                resetHideTimer()
                try {
                    subtitlePickerLauncher.launch(SUBTITLE_PICKER_MIME_TYPES)
                } catch (e: Exception) {
                    AppLogger.e("PlayScreen", "Failed to launch subtitle picker", e)
                    Toast.makeText(context, "Unable to open file picker", Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = {
                activeDialog = TrackDialogType.NONE
                resetHideTimer()
            },
            subFontSize = subFontSize,
            subPos = subPos,
            onFontSizeChange = { viewModel.previewSubFontSize(it) },
            onFontSizeCommit = { viewModel.commitSubFontSize(it) },
            onPosChange = { viewModel.previewSubPos(it) },
            onPosCommit = { viewModel.commitSubPos(it) },
        )

        MoreOptionsSheet(
            visible = activeDialog == TrackDialogType.MORE_OPTIONS,
            onDismiss = {
                activeDialog = TrackDialogType.NONE
                resetHideTimer()
            },
            isPipModeActive = isPipMode,
            onLockClick = {
                isLocked = true
                controlsVisible = false
                activeDialog = TrackDialogType.NONE
                gestureState.value = gestureState.value.copy(indicator = null)
            },
            onPipModeClick = {
                activeDialog = TrackDialogType.NONE
                onPipClick?.invoke()
            },
            decoderMode = decoderMode,
            onDecoderModeChange = { mode ->
                viewModel.setDecoderMode(mode)
                resetHideTimer()
            }
        )

        LockOverlay(
            isLocked = isLocked,
            onUnlock = {
                isLocked = false
                controlsVisible = true
                resetHideTimer()
            }
        )
        }
    }
}

private fun handleSeekByGesture(
    delta: Double,
    source: SeekSource,
    gestureState: MutableState<GestureState>,
    viewModel: PlayerViewModel,
) {
    val state = gestureState.value
    val progress = viewModel.playbackProgress.value
    when (source) {
        SeekSource.DOUBLE_TAP -> {
            val currentIndicator = state.indicator
            val isCurrentDoubleTap = currentIndicator is GestureIndicator.Seek &&
                currentIndicator.source == SeekSource.DOUBLE_TAP
            val isSameDirection = isCurrentDoubleTap && (
                (delta > 0 && state.doubleTapAccumulatedDelta > 0) ||
                (delta < 0 && state.doubleTapAccumulatedDelta < 0)
            )

            val anchorSec = when {
                isSameDirection -> state.doubleTapStartSec
                isCurrentDoubleTap -> (currentIndicator as GestureIndicator.Seek).targetPositionSec
                else -> viewModel.currentRawPositionSec()
            }

            val nextAccumulated = if (isSameDirection) {
                state.doubleTapAccumulatedDelta + delta
            } else {
                delta
            }
            val durationSec = progress.durationSec
            val rawTarget = anchorSec + nextAccumulated
            val target = if (durationSec > 0.0) {
                rawTarget.coerceIn(0.0, durationSec)
            } else {
                rawTarget.coerceAtLeast(0.0)
            }
            val effectiveDelta = target - anchorSec

            gestureState.value = state.copy(
                doubleTapStartSec = anchorSec,
                doubleTapAccumulatedDelta = effectiveDelta,
                indicator = if (effectiveDelta != 0.0) {
                    GestureIndicator.Seek(
                        deltaSec = effectiveDelta,
                        targetPositionSec = target,
                        source = SeekSource.DOUBLE_TAP,
                    )
                } else {
                    null
                },
            )
            viewModel.seekTo(target)
        }
        SeekSource.SWIPE -> {
            val nextAccumulated = state.seekAccumulatedDelta + delta
            val target = (state.seekStartSec + nextAccumulated).coerceIn(0.0, progress.durationSec)
            gestureState.value = state.copy(
                doubleTapAccumulatedDelta = 0.0,
                seekAccumulatedDelta = nextAccumulated,
                indicator = GestureIndicator.Seek(
                    deltaSec = target - state.seekStartSec,
                    targetPositionSec = target,
                    source = SeekSource.SWIPE,
                ),
            )
            viewModel.seekBy(delta)
        }
    }
}

@Composable
private fun BoxScope.LockOverlay(
    isLocked: Boolean,
    onUnlock: () -> Unit,
) {
    var lockControlsVisible by remember { mutableStateOf(false) }

    LaunchedEffect(isLocked) {
        if (isLocked) {
            lockControlsVisible = false
        }
    }

    BackHandler(enabled = isLocked) {
    }

    if (isLocked) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        down.consume()
                        val slop = viewConfiguration.touchSlop
                        var isTap = true
                        var totalMove = 0f
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } > 1) {
                                isTap = false
                            }
                            var anyPressed = false
                            for (change in event.changes) {
                                if (change.pressed) {
                                    anyPressed = true
                                    totalMove += (change.position - change.previousPosition).getDistance()
                                    if (totalMove > slop) isTap = false
                                }
                                change.consume()
                            }
                            if (!anyPressed) {
                                val upMillis = event.changes.firstOrNull { it.id == down.id }?.uptimeMillis
                                    ?: down.uptimeMillis
                                if (isTap && upMillis - down.uptimeMillis <= viewConfiguration.longPressTimeoutMillis) {
                                    lockControlsVisible = !lockControlsVisible
                                }
                                break
                            }
                        }
                    }
                }
        ) {
            AnimatedVisibility(
                visible = lockControlsVisible,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 24.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.Black.copy(alpha = 0.5f))
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = "Locked",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "Locked",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White
                            )
                        }
                    }

                    SlideToUnlock(
                        onUnlock = {
                            lockControlsVisible = false
                            onUnlock()
                        }
                    )
                }
            }
        }
    }
}

/**
 * Narrow collection point for high-frequency playback progress and display-mode state.
 * Only this wrapper (and PlayerBottomBar) recomposes on position ticks or display-mode toggles;
 * PlayScreen, VideoSurface, and PlayerTopBar do not.
 */
@Composable
private fun PlayerBottomBarHost(
    playbackProgressFlow: StateFlow<PlaybackProgress>,
    isEnabled: Boolean,
    displayModeFlow: StateFlow<VideoDisplayMode>,
    controlsVisible: Boolean,
    onSeek: (Double) -> Unit,
    onSeekStarted: (() -> Unit)? = null,
    onSeekCancelled: (() -> Unit)? = null,
    onRotateClick: (() -> Unit)? = null,
    onDisplayModeClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val displayMode by displayModeFlow.collectAsState()
    val progress by if (controlsVisible) {
        playbackProgressFlow.collectAsState()
    } else {
        remember { mutableStateOf(playbackProgressFlow.value) }
    }

    PlayerBottomBar(
        isEnabled = isEnabled,
        positionSec = progress.positionSec,
        durationSec = progress.durationSec,
        onSeek = onSeek,
        onSeekStarted = onSeekStarted,
        onSeekCancelled = onSeekCancelled,
        onRotateClick = onRotateClick,
        displayMode = displayMode,
        onDisplayModeClick = onDisplayModeClick,
        modifier = modifier
    )
}

/**
 * Narrow collection point for the visual restoration shutter so shutter changes
 * do not trigger recomposition of PlayScreen or recreate VideoSurface.
 */
@Composable
private fun VideoShutterHost(
    isVisibleFlow: StateFlow<Boolean>,
    modifier: Modifier = Modifier,
) {
    val isVisible by isVisibleFlow.collectAsState()
    if (isVisible) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(Color.Black)
        )
    }
}

/**
 * Narrow collection point for zoom gesture indicator.
 * Observes currentZoom locally so pinch-zoom updates do not trigger recomposition of PlayScreen.
 */
@Composable
private fun BoxScope.GestureIndicatorHost(
    indicator: GestureIndicator?,
    currentZoomFlow: StateFlow<Float>,
    onDismissZoom: () -> Unit,
    doubleTapSidePadding: Dp = 0.dp,
    modifier: Modifier = Modifier
) {
    val currentZoom by currentZoomFlow.collectAsState()

    LaunchedEffect(currentZoom, indicator is GestureIndicator.Zoom) {
        if (indicator is GestureIndicator.Zoom) {
            delay(600L)
            onDismissZoom()
        }
    }

    val effectiveIndicator = if (indicator is GestureIndicator.Zoom) {
        GestureIndicator.Zoom(currentZoom)
    } else {
        indicator
    }

    GestureIndicatorOverlay(
        indicator = effectiveIndicator,
        doubleTapSidePadding = doubleTapSidePadding,
        modifier = modifier
    )
}