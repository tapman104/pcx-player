package `is`.xyz.mpv.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun PlayerTopBar(
    title: String?,
    onBackClick: () -> Unit,
    onOpenFileClick: (() -> Unit)? = null,
    onAudioTrackClick: (() -> Unit)? = null,
    onSubtitleTrackClick: (() -> Unit)? = null,
    onMoreClick: (() -> Unit)? = null,
    isEngineReady: Boolean = true,
    modifier: Modifier = Modifier
) {
    val brush = Brush.verticalGradient(
        colors = listOf(Color.Black.copy(alpha = 0.85f), Color.Transparent)
    )
    Box(
        modifier = modifier
            .background(brush)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 28.dp)
                .height(48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White
                )
            }
            Text(
                text = if (!title.isNullOrBlank()) title else "PCX Player",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                modifier = Modifier.weight(1f)
            )
            if (onAudioTrackClick != null) {
                IconButton(onClick = onAudioTrackClick, enabled = isEngineReady) {
                    Icon(
                        imageVector = Icons.Filled.Audiotrack,
                        contentDescription = "Audio track",
                        tint = if (isEngineReady) Color.White else Color.Gray
                    )
                }
            }
            if (onSubtitleTrackClick != null) {
                IconButton(onClick = onSubtitleTrackClick, enabled = isEngineReady) {
                    Icon(
                        imageVector = Icons.Filled.Subtitles,
                        contentDescription = "Subtitle track",
                        tint = if (isEngineReady) Color.White else Color.Gray
                    )
                }
            }
            if (onMoreClick != null) {
                IconButton(onClick = onMoreClick) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "More options",
                        tint = Color.White
                    )
                }
            }
            if (onOpenFileClick != null) {
                IconButton(onClick = onOpenFileClick) {
                    Icon(
                        imageVector = Icons.Filled.FolderOpen,
                        contentDescription = "Open video file",
                        tint = Color.White
                    )
                }
            }
        }
    }
}
