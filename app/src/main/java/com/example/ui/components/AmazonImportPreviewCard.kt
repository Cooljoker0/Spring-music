package com.example.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.importer.AmazonImportPhase
import com.example.data.importer.AmazonImportSessionState
import com.example.data.importer.TrackMatchResult
import com.example.data.importer.TrackMatchState
import com.example.data.model.Playlist
import com.example.ui.theme.DarkGlass
import com.example.ui.theme.DestructiveRose
import com.example.ui.theme.DisplayFontFamily
import com.example.ui.theme.Graphite
import com.example.ui.theme.MidnightBlack
import com.example.ui.theme.MutedGrey
import com.example.ui.theme.Silver
import com.example.ui.theme.SoftWhite
import com.example.ui.theme.WhiteHighlight
import com.example.ui.theme.WhiteHighlightSoft

@Composable
fun AmazonImportPreviewCard(
    state: AmazonImportSessionState,
    onPauseOrCancel: () -> Unit,
    onResume: () -> Unit,
    onRetryExtraction: () -> Unit,
    onRetryUnmatched: () -> Unit,
    onRetrySingleTrack: (Int) -> Unit,
    onConfirmCreatePlaylist: () -> Unit,
    onDiscard: () -> Unit,
    onOpenCompletedPlaylist: (Playlist) -> Unit,
    onContinueInBackground: () -> Unit
) {
    val animatedProgress by animateFloatAsState(
        targetValue = state.progressFraction.coerceIn(0.03f, 1f),
        animationSpec = spring(stiffness = 380f),
        label = "amazon_import_progress"
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
            .testTag("amazon_import_preview_card")
    ) {
        when (state.phase) {
            AmazonImportPhase.IDLE -> Unit

            AmazonImportPhase.VALIDATING,
            AmazonImportPhase.EXTRACTING -> {
                LiquidGlassSurface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    elevation = 8.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator(
                            color = SoftWhite,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(34.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (state.phase == AmazonImportPhase.VALIDATING) {
                                "Validating Amazon Music Link"
                            } else {
                                "Extracting Public Playlist Metadata"
                            },
                            fontFamily = DisplayFontFamily,
                            color = SoftWhite,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = state.currentTrackTitle.ifBlank { "Connecting to Amazon Music share page..." },
                            color = Silver,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        OutlinedButton(
                            onClick = onPauseOrCancel,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, WhiteHighlightSoft),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("btn_amazon_cancel_extract")
                        ) {
                            Text("Cancel", color = SoftWhite, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            AmazonImportPhase.ERROR -> {
                LiquidGlassSurface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    elevation = 8.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        if (state.playlistTitle.isNotBlank() || state.playlistCoverUrl.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                PlaylistPreviewArtwork(
                                    coverUrl = state.playlistCoverUrl,
                                    title = state.playlistTitle,
                                    sizeDp = 56
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = state.playlistTitle,
                                        fontFamily = DisplayFontFamily,
                                        color = SoftWhite,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "Amazon Music",
                                        color = Silver,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                        }

                        Row(verticalAlignment = Alignment.Top) {
                            Icon(
                                imageVector = Icons.Default.ErrorOutline,
                                contentDescription = "Error",
                                tint = DestructiveRose,
                                modifier = Modifier
                                    .size(20.dp)
                                    .padding(top = 2.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Unable to Import Playlist",
                                    color = SoftWhite,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = state.errorMessage ?: "Amazon Music did not expose playlist information.",
                                    color = Silver,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedButton(
                                onClick = onDiscard,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, WhiteHighlightSoft),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("btn_amazon_error_back")
                            ) {
                                Text("Try Another Link", color = SoftWhite, fontSize = 13.sp)
                            }
                            if (state.isRetryableError) {
                                Button(
                                    onClick = onRetryExtraction,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = SoftWhite,
                                        contentColor = MidnightBlack
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("btn_amazon_error_retry")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Retry", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }

            AmazonImportPhase.MATCHING,
            AmazonImportPhase.PAUSED_OR_CANCELLED,
            AmazonImportPhase.READY_PREVIEW -> {
                val isMatching = state.phase == AmazonImportPhase.MATCHING
                val isPaused = state.phase == AmazonImportPhase.PAUSED_OR_CANCELLED

                LiquidGlassSurface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    elevation = 10.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        // Hero Playlist Header
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            PlaylistPreviewArtwork(
                                coverUrl = state.playlistCoverUrl.ifBlank {
                                    state.tracks.firstOrNull { it.matchedSong?.coverUrl?.isNotBlank() == true }
                                        ?.matchedSong?.coverUrl.orEmpty()
                                },
                                title = state.playlistTitle,
                                sizeDp = 82
                            )

                            Spacer(modifier = Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(WhiteHighlightSoft)
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                    ) {
                                        Text(
                                            text = "AMAZON MUSIC",
                                            color = SoftWhite,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.6.sp
                                        )
                                    }
                                    if (state.fromMetadataCache) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .border(0.6.dp, WhiteHighlightSoft, RoundedCornerShape(50))
                                                .padding(horizontal = 8.dp, vertical = 3.dp)
                                        ) {
                                            Text(
                                                text = "CACHED",
                                                color = Silver,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }
                                }

                                Spacer(modifier = Modifier.height(6.dp))

                                Text(
                                    text = state.playlistTitle.ifBlank { "Amazon Music Playlist" },
                                    fontFamily = DisplayFontFamily,
                                    color = SoftWhite,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )

                                Spacer(modifier = Modifier.height(6.dp))

                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    MetricPill(label = "Found", value = "${state.totalTracks}")
                                    MetricPill(label = "Matched", value = "${state.matchedCount}")
                                    MetricPill(
                                        label = "Unmatched",
                                        value = "${state.unmatchedCount}",
                                        highlightError = state.unmatchedCount > 0 && !isMatching
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // Live Progress / Paused / Summary Strip
                        if (isMatching) {
                            LinearProgressIndicator(
                                progress = { animatedProgress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = SoftWhite,
                                trackColor = DarkGlass
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Matching ${state.processedCount}/${state.totalTracks}" +
                                        if (state.currentTrackTitle.isNotBlank()) " • ${state.currentTrackTitle}" else "",
                                    color = Silver,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "${(animatedProgress * 100).toInt()}%",
                                    color = SoftWhite,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onPauseOrCancel,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, WhiteHighlight),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("btn_amazon_pause")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Pause,
                                        contentDescription = null,
                                        tint = SoftWhite,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Pause", color = SoftWhite, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(
                                    onClick = onContinueInBackground,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, WhiteHighlightSoft),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("btn_amazon_background")
                                ) {
                                    Text("Background", color = Silver, fontSize = 13.sp)
                                }
                            }
                        } else if (isPaused) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(DarkGlass)
                                    .border(0.7.dp, WhiteHighlightSoft, RoundedCornerShape(12.dp))
                                    .padding(12.dp)
                            ) {
                                Text(
                                    text = state.errorMessage ?: state.infoMessage ?: "Import paused. Resume anytime without losing progress.",
                                    color = Silver,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                )
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onDiscard,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, WhiteHighlightSoft),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("btn_amazon_discard")
                                ) {
                                    Text("Discard", color = Silver, fontSize = 13.sp)
                                }
                                Button(
                                    onClick = onResume,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = SoftWhite,
                                        contentColor = MidnightBlack
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .weight(1.3f)
                                        .height(48.dp)
                                        .testTag("btn_amazon_resume")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Resume Import", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                }
                            }
                        } else {
                            // READY_PREVIEW
                            if (!state.infoMessage.isNullOrBlank()) {
                                Text(
                                    text = state.infoMessage,
                                    color = Silver,
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                            }
                            if (state.unmatchedCount > 0) {
                                OutlinedButton(
                                    onClick = onRetryUnmatched,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, WhiteHighlight),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("btn_amazon_retry_unmatched")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        tint = SoftWhite,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Retry Unmatched Tracks (${state.unmatchedCount})",
                                        color = SoftWhite,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }

                        if (!state.errorMessage.isNullOrBlank() && !isPaused) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = state.errorMessage,
                                color = DestructiveRose,
                                fontSize = 12.sp
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider(color = WhiteHighlightSoft)
                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = "Tracklist Preview (Original Order)",
                            fontFamily = DisplayFontFamily,
                            color = SoftWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(6.dp))

                        state.tracks.forEachIndexed { idx, trackResult ->
                            PreviewTrackRow(
                                index = idx,
                                item = trackResult,
                                onRetrySingle = { onRetrySingleTrack(trackResult.extractedTrack.orderIndex) }
                            )
                            if (idx < state.tracks.lastIndex) {
                                HorizontalDivider(color = WhiteHighlightSoft.copy(alpha = 0.5f))
                            }
                        }

                        if (!isMatching) {
                            Spacer(modifier = Modifier.height(14.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onDiscard,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, WhiteHighlightSoft),
                                    modifier = Modifier
                                        .weight(0.9f)
                                        .height(48.dp)
                                        .testTag("btn_amazon_cancel_preview")
                                ) {
                                    Text("Cancel", color = Silver, fontSize = 13.sp)
                                }
                                Button(
                                    onClick = onConfirmCreatePlaylist,
                                    enabled = state.matchedCount > 0,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = SoftWhite,
                                        contentColor = MidnightBlack
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    modifier = Modifier
                                        .weight(1.4f)
                                        .height(48.dp)
                                        .testTag("btn_amazon_confirm_create")
                                ) {
                                    Text(
                                        text = if (state.matchedCount > 0) {
                                            "Import Playlist (${state.matchedCount})"
                                        } else {
                                            "No Tracks Matched"
                                        },
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }

            AmazonImportPhase.COMPLETED -> {
                val created = state.createdPlaylist
                if (created != null) {
                    LiquidGlassSurface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        elevation = 8.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = SoftWhite,
                                modifier = Modifier.size(36.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Amazon Playlist Added",
                                fontFamily = DisplayFontFamily,
                                color = SoftWhite,
                                fontWeight = FontWeight.Bold,
                                fontSize = 17.sp
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "${created.title} • ${created.songCount} matched tracks in order",
                                color = Silver,
                                fontSize = 13.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(14.dp))
                            Button(
                                onClick = { onOpenCompletedPlaylist(created) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SoftWhite,
                                    contentColor = MidnightBlack
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("btn_amazon_open_playlist")
                            ) {
                                Text("Open Playlist", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistPreviewArtwork(
    coverUrl: String,
    title: String,
    sizeDp: Int
) {
    if (coverUrl.isNotBlank()) {
        SpringArtworkImage(
            url = coverUrl,
            contentDescription = title,
            sizeDp = sizeDp,
            enableThumbnailPlaceholder = true,
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Graphite)
                .border(0.7.dp, WhiteHighlightSoft, RoundedCornerShape(14.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(sizeDp.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Graphite)
                .border(0.7.dp, WhiteHighlightSoft, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.LibraryMusic,
                contentDescription = null,
                tint = Silver,
                modifier = Modifier.size((sizeDp * 0.42f).dp)
            )
        }
    }
}

@Composable
private fun MetricPill(
    label: String,
    value: String,
    highlightError: Boolean = false
) {
    Column {
        Text(
            text = value,
            color = if (highlightError) DestructiveRose else SoftWhite,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = label,
            color = MutedGrey,
            fontSize = 10.sp
        )
    }
}

@Composable
private fun PreviewTrackRow(
    index: Int,
    item: TrackMatchResult,
    onRetrySingle: () -> Unit
) {
    val track = item.extractedTrack
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(DarkGlass),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "${index + 1}",
                color = Silver,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }

        Spacer(modifier = Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                color = SoftWhite,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val secondaryLine = buildString {
                append(track.artist)
                if (track.album.isNotBlank() &&
                    !track.album.equals("Amazon Music", ignoreCase = true) &&
                    !track.album.equals(track.title, ignoreCase = true)
                ) {
                    append(" • ")
                    append(track.album)
                }
            }
            Text(
                text = secondaryLine,
                color = Silver,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            when (item.state) {
                TrackMatchState.MATCHED -> {
                    val matchedTitle = item.matchedSong?.title.orEmpty()
                    val detail = if (matchedTitle.isNotBlank() && !matchedTitle.equals(track.title, ignoreCase = true)) {
                        "Matched: $matchedTitle"
                    } else {
                        item.matchReason.ifBlank { "Matched in catalog" }
                    }
                    Text(
                        text = detail,
                        color = MutedGrey,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TrackMatchState.UNMATCHED -> {
                    Text(
                        text = item.failureReason ?: "No confident match found",
                        color = DestructiveRose,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TrackMatchState.MATCHING -> {
                    Text(
                        text = "Searching catalog...",
                        color = Silver,
                        fontSize = 10.sp
                    )
                }
                TrackMatchState.PENDING -> {
                    Text(
                        text = "Queued",
                        color = MutedGrey,
                        fontSize = 10.sp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        when (item.state) {
            TrackMatchState.MATCHED -> {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = "Matched",
                    tint = SoftWhite,
                    modifier = Modifier.size(18.dp)
                )
            }
            TrackMatchState.MATCHING -> {
                CircularProgressIndicator(
                    color = SoftWhite,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp)
                )
            }
            TrackMatchState.PENDING -> {
                Icon(
                    imageVector = Icons.Default.Schedule,
                    contentDescription = "Queued",
                    tint = MutedGrey,
                    modifier = Modifier.size(18.dp)
                )
            }
            TrackMatchState.UNMATCHED -> {
                IconButton(
                    onClick = onRetrySingle,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("btn_retry_track_$index")
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Retry ${track.title}",
                        tint = DestructiveRose,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}
