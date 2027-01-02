package `is`.xyz.mpv.ui.player

import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlin.math.abs
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import `is`.xyz.mpv.ui.TimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerSeekBar(
    positionSec: Double,
    durationSec: Double,
    enabled: Boolean,
    onSeek: (Double) -> Unit,
    onSeekStarted: (() -> Unit)? = null,
    onSeekCancelled: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var isDragging by remember { mutableStateOf(false) }
    var isAwaitingSeek by remember { mutableStateOf(false) }
    var dragPosition by remember { mutableFloatStateOf(0f) }
    val interactionSource = remember { MutableInteractionSource() }
    val currentOnSeekCancelled by rememberUpdatedState(onSeekCancelled)

    fun cancelDragIfActive() {
        if (isDragging) {
            val wasActiveDrag = !isAwaitingSeek
            isDragging = false
            isAwaitingSeek = false
            if (wasActiveDrag) {
                currentOnSeekCancelled?.invoke()
            }
        }
    }

    val displayPosition = if (isDragging) dragPosition.toDouble() else positionSec
    val maxDuration = durationSec.coerceAtLeast(0.0).toFloat()
    val isSeekEnabled = enabled && maxDuration > 0f
    val trackAlpha = if (isSeekEnabled) 1f else 0.4f

    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Cancel && !isAwaitingSeek) {
                cancelDragIfActive()
            }
        }
    }

    LaunchedEffect(isAwaitingSeek, dragPosition, positionSec) {
        if (isAwaitingSeek && abs(positionSec - dragPosition.toDouble()) <= SEEK_MATCH_TOLERANCE_SEC) {
            isAwaitingSeek = false
            isDragging = false
        }
    }

    LaunchedEffect(isAwaitingSeek, dragPosition) {
        if (isAwaitingSeek) {
            delay(SEEK_PENDING_TIMEOUT_MS)
            isAwaitingSeek = false
            isDragging = false
        }
    }

    LaunchedEffect(isSeekEnabled) {
        if (!isSeekEnabled) {
            cancelDragIfActive()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            cancelDragIfActive()
        }
    }

    val progress = if (maxDuration > 0f) {
        (displayPosition.toFloat() / maxDuration).coerceIn(0f, 1f)
    } else {
        0f
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth()
    ) {
        Text(
            text = TimeFormatter.formatTime(displayPosition),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
            modifier = Modifier.widthIn(min = 40.dp)
        )
        Slider(
            value = progress.coerceIn(0f, 1f),
            onValueChange = { newFraction ->
                if (!isDragging || isAwaitingSeek) {
                    onSeekStarted?.invoke()
                }
                isAwaitingSeek = false
                isDragging = true
                dragPosition = (newFraction * maxDuration).coerceIn(0f, maxDuration)
            },
            onValueChangeFinished = {
                if (isDragging && !isAwaitingSeek) {
                    val targetPosition = dragPosition.toDouble()
                    isAwaitingSeek = true
                    Log.i("SeekTiming", "onSeek ts=${SystemClock.elapsedRealtime()}ms target=$targetPosition")
                    onSeek(targetPosition)
                }
            },
            enabled = isSeekEnabled,
            interactionSource = interactionSource,
            colors = SliderDefaults.colors(
                thumbColor         = Color.Transparent,
                activeTrackColor   = Color.Transparent,
                inactiveTrackColor = Color.Transparent,
                activeTickColor    = Color.Transparent,
                inactiveTickColor  = Color.Transparent
            ),
            track = { sliderState ->
                val range = sliderState.valueRange
                val fraction = if (range.endInclusive > range.start) {
                    ((sliderState.value - range.start) /
                            (range.endInclusive - range.start)).coerceIn(0f, 1f)
                } else 0f

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                ) {
                    val w = size.width
                    val h = size.height
                    val r = h / 2f

                    drawRoundRect(
                        color        = Color.White.copy(alpha = 0.2f),
                        size         = Size(w, h),
                        cornerRadius = CornerRadius(r, r)
                    )

                    if (fraction > 0f) {
                        drawRoundRect(
                            color        = Color.White.copy(alpha = trackAlpha),
                            size         = Size(w * fraction, h),
                            cornerRadius = CornerRadius(r, r)
                        )
                    }
                }
            },
            thumb = {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(40.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = trackAlpha))
                    )
                }
            },
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp)
        )
        Text(
            text = TimeFormatter.formatTime(durationSec),
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
            modifier = Modifier.widthIn(min = 40.dp)
        )
    }
}

private const val SEEK_MATCH_TOLERANCE_SEC = 1.0
// ponytail: fixed timeout covers observed 1280x536 mediacodec MKV seeks (474–1260 ms);
// if slower/4K exact seeks still ghost, clear on MPV_EVENT_PLAYBACK_RESTART instead of raising this.
private const val SEEK_PENDING_TIMEOUT_MS = 1500L