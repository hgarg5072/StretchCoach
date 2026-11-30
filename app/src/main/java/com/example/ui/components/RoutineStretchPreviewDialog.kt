package com.example.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.SelfImprovement
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.example.data.ArtworkMapper
import com.example.data.PoseManifestRepository
import com.example.data.StretchEntity
import com.example.ui.theme.CoralHold
import com.example.ui.theme.CyanPrep
import java.io.File

/**
 * Swipeable live-video preview dialog for any stretch inside any routine.
 * Tapping any stretch card in RoutineScreen opens this preview so users can watch
 * the looping Studio Ghibli pose video, read prep/hold cues, jump to Edit, or start playing from here.
 */
@Composable
fun RoutineStretchPreviewDialog(
    stretches: List<StretchEntity>,
    initialIndex: Int,
    onDismiss: () -> Unit,
    onEdit: (StretchEntity) -> Unit,
    onPlayFromHere: (StretchEntity) -> Unit
) {
    if (stretches.isEmpty()) return
    val safeInitial = initialIndex.coerceIn(0, stretches.lastIndex)
    val pagerState = rememberPagerState(initialPage = safeInitial, pageCount = { stretches.size })
    val currentStretch = stretches[pagerState.currentPage]

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.84f)
                .testTag("routine_stretch_preview_dialog"),
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(18.dp)
            ) {
                // Header: Category pill, swipe counter, and Close button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer)
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = currentStretch.category.ifBlank { "Stretch" },
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1
                            )
                        }
                        Text(
                            text = "${pagerState.currentPage + 1} / ${stretches.size}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            .testTag("routine_preview_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Preview",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Swipeable HorizontalPager for previewing every stretch in the routine
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("routine_preview_pager")
                ) { page ->
                    val stretch = stretches[page]
                    val context = LocalContext.current
                    val artworkRes: Int? = ArtworkMapper.getDrawableForStretch(stretch.name, stretch.category)
                    val customFile = remember(stretch.customImagePath) {
                        stretch.customImagePath?.let { File(it) }?.takeIf { it.exists() }
                    }
                    val videoAssetPath: String? = remember(stretch.name, stretch.category, customFile) {
                        if (customFile != null) null
                        else ArtworkMapper.getVideoAssetPathForStretch(context, stretch.name, stretch.category)
                    }
                    val mirrorLeft = remember(stretch.name, stretch.category) {
                        PoseManifestRepository.shouldMirrorForLeftSide(context, stretch.name, stretch.category)
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 2.dp)
                    ) {
                        // Live Looping Pose Video / Studio Artwork stage
                        if (customFile != null || artworkRes != null || videoAssetPath != null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 10f)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                                    .border(
                                        1.dp,
                                        MaterialTheme.colorScheme.outline.copy(alpha = 0.2f),
                                        RoundedCornerShape(18.dp)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (customFile != null) {
                                    AsyncImage(
                                        model = customFile,
                                        contentDescription = stretch.name,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                } else {
                                    if (artworkRes != null) {
                                        Image(
                                            painter = painterResource(id = artworkRes),
                                            contentDescription = stretch.name,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .graphicsLayer { scaleX = if (mirrorLeft) -1f else 1f },
                                            contentScale = ContentScale.Crop
                                        )
                                    }
                                    if (videoAssetPath != null && pagerState.currentPage == page) {
                                        LoopingStretchVideo(
                                            assetPath = videoAssetPath,
                                            isPlaying = true,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .graphicsLayer { scaleX = if (mirrorLeft) -1f else 1f }
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))
                        }

                        // Stretch Title + Optional Devanagari Name
                        Text(
                            text = stretch.name,
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (!stretch.indianName.isNullOrBlank()) {
                            Text(
                                text = stretch.indianName,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Prep & Hold Duration Pills
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = CyanPrep.copy(alpha = 0.14f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(Icons.Default.Timer, contentDescription = null, tint = CyanPrep, modifier = Modifier.size(14.dp))
                                    Text(
                                        text = "Prep ${stretch.preparationSeconds}s",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = CyanPrep
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = CoralHold.copy(alpha = 0.14f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(Icons.Default.SelfImprovement, contentDescription = null, tint = CoralHold, modifier = Modifier.size(14.dp))
                                    Text(
                                        text = "Hold ${stretch.holdSeconds}s",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = CoralHold
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        if (!stretch.prepCue.isNullOrBlank()) {
                            PreviewCueBlock(title = "Preparation Cue", text = stretch.prepCue)
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        if (!stretch.holdCue.isNullOrBlank()) {
                            PreviewCueBlock(title = "Hold & Breathing Cue", text = stretch.holdCue)
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        if (!stretch.notes.isNullOrBlank()) {
                            PreviewCueBlock(title = "Benefits / Notes", text = stretch.notes)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Bottom Action Row: Edit + Play from Here
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { onEdit(currentStretch) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("routine_preview_edit_button"),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Edit", fontWeight = FontWeight.Bold)
                    }

                    Button(
                        onClick = { onPlayFromHere(currentStretch) },
                        modifier = Modifier
                            .weight(1.3f)
                            .testTag("routine_preview_play_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Play from Here", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewCueBlock(title: String, text: String) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.RecordVoiceOver,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
