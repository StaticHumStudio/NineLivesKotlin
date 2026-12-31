package com.ninelivesaudio.app.ui.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ninelivesaudio.app.ui.components.BookCoverImage
import com.ninelivesaudio.app.ui.components.THUMBNAIL_COVER_WIDTH_PX
import com.ninelivesaudio.app.domain.model.DownloadStatus
import com.ninelivesaudio.app.domain.util.toDisplaySize
import com.ninelivesaudio.app.service.download.QueuePauseCopy
import com.ninelivesaudio.app.service.download.WifiOnlyCopy

import com.ninelivesaudio.app.ui.components.ArchiveScreenHeader
import com.ninelivesaudio.app.ui.copy.unhinged.CopyEngine
import com.ninelivesaudio.app.ui.copy.unhinged.CopyStyleGuide
import com.ninelivesaudio.app.ui.theme.NineLivesTheme
import com.ninelivesaudio.app.ui.theme.unhinged.*

@Composable
fun DownloadsScreen(
    viewModel: DownloadsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    // The book, not its row: the row behind a card can change while the
    // question is open.
    var removingBookId by rememberSaveable { mutableStateOf<String?>(null) }
    val removing = uiState.completedDownloads.firstOrNull { it.download.audioBookId == removingBookId }
    if (removing != null) {
        RemoveDownloadDialog(
            bookTitle = removing.download.title,
            onConfirm = {
                removingBookId = null
                viewModel.deleteDownload(removing.download.audioBookId)
            },
            onDismiss = { removingBookId = null },
        )
    }
    // Gone from the list, so the question goes for good. It must not come back
    // by itself when the book is downloaded again.
    LaunchedEffect(removing == null, removingBookId) { if (removing == null) removingBookId = null }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NineLivesTheme.colors.archiveVoidDeep),
    ) {
        // ─── Header ──────────────────────────────────────────────────────
        ArchiveScreenHeader(
            title = CopyStyleGuide.Downloads.DOWNLOADS_NAV,
            subtitle = CopyEngine.getSubtitle(
                CopyStyleGuide.Downloads.DOWNLOADS_NAV_RITUAL,
                CopyStyleGuide.Downloads.DOWNLOADS_NAV_UNHINGED,
            ),
        )

        if (uiState.showEmptyState) {
            EmptyDownloadsState(isLocalMode = uiState.isLocalMode)
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (uiState.showQueuePaused) {
                    item {
                        QueuePausedCard(onResume = viewModel::resumeQueue)
                    }
                }

                uiState.notice?.let { message ->
                    item {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = NineLivesTheme.colors.archiveTextMuted,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = viewModel::dismissNotice)
                                .padding(vertical = 8.dp),
                        )
                    }
                }

                // ── Active Downloads Section ──────────────────────────
                if (uiState.activeDownloads.isNotEmpty()) {
                    item {
                        SectionHeader(title = "Active Downloads")
                    }

                    items(
                        items = uiState.activeDownloads,
                        key = { it.download.id },
                    ) { item ->
                        ActiveDownloadCard(
                            item = item,
                            waitingForWifi = uiState.waitingForWifi(item.download),
                            queuePaused = uiState.queuePaused,
                            onUseMobileData = { viewModel.startOnMobileData(item.download.id) },
                            onPause = { viewModel.pauseDownload(item.download.id) },
                            onResume = { viewModel.resumeDownload(item.download.id) },
                            onCancel = { viewModel.cancelDownload(item.download.id) },
                        )
                    }
                }

                // ── Completed Downloads Section ───────────────────────
                if (uiState.completedDownloads.isNotEmpty()) {
                    item {
                        // No Clear All here. It deleted the download rows and
                        // kept the files, so offline books vanished from the
                        // one screen that manages them. Each book's Delete
                        // removes its files.
                        Box(modifier = Modifier.padding(top = 16.dp, bottom = 4.dp)) {
                            SectionHeader(title = "Completed")
                        }
                    }

                    items(
                        items = uiState.completedDownloads,
                        key = { it.download.id },
                    ) { item ->
                        CompletedDownloadCard(
                            item = item,
                            onDelete = { removingBookId = item.download.audioBookId },
                        )
                    }
                }
            }
        }
    }
}

// (DownloadsHeader removed — now uses shared ArchiveScreenHeader)

// ═════════════════════════════════════════════════════════════════════════════
//  Section Header
// ═════════════════════════════════════════════════════════════════════════════

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = NineLivesTheme.colors.archiveTextSecondary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(vertical = 4.dp),
    )
}

// ═════════════════════════════════════════════════════════════════════════════
//  Queue Paused Card
// ═════════════════════════════════════════════════════════════════════════════

/** The whole queue is paused. The notification has a Resume too, but it may be blocked. */
@Composable
private fun QueuePausedCard(onResume: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = NineLivesTheme.colors.archiveVoidSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Outlined.PauseCircle,
                contentDescription = null,
                tint = NineLivesTheme.colors.archiveWarning,
                modifier = Modifier.size(24.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            ) {
                Text(
                    text = QueuePauseCopy.TITLE,
                    style = MaterialTheme.typography.bodyMedium,
                    color = NineLivesTheme.colors.archiveTextPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = QueuePauseCopy.BODY,
                    style = MaterialTheme.typography.bodySmall,
                    color = NineLivesTheme.colors.archiveTextSecondary,
                )
            }
            OutlinedButton(
                onClick = onResume,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = NineLivesTheme.colors.archiveTextPrimary),
                border = ButtonDefaults.outlinedButtonBorder(true).copy(
                    brush = androidx.compose.ui.graphics.SolidColor(NineLivesTheme.colors.goldFilament),
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(text = QueuePauseCopy.RESUME, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ═════════════════════════════════════════════════════════════════════════════
//  Active Download Card
// ═════════════════════════════════════════════════════════════════════════════

@Composable
private fun ActiveDownloadCard(
    item: DownloadsViewModel.DownloadUiItem,
    waitingForWifi: Boolean,
    queuePaused: Boolean,
    onUseMobileData: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    val download = item.download
    val progress = download.progress.toFloat() / 100f

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = NineLivesTheme.colors.archiveVoidSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Cover thumbnail
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(NineLivesTheme.colors.archiveVoidElevated),
                ) {
                    BookCoverImage(
                        coverUrl = item.coverPath,
                        contentDescription = download.title,
                        modifier = Modifier.fillMaxSize(),
                        title = download.title,
                        bookId = download.audioBookId,
                        thumbnailWidthPx = THUMBNAIL_COVER_WIDTH_PX,
                    )
                }

                // Title + status
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = download.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = NineLivesTheme.colors.archiveTextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Status badge. Waiting for Wi-Fi reads as its own state:
                        // without it a book interrupted by losing Wi-Fi sat on
                        // "Downloading" with a bar that never moved.
                        val (statusText, statusColor) = when {
                            waitingForWifi -> WifiOnlyCopy.WAITING_STATUS to NineLivesTheme.colors.archiveWarning
                            // The book a queue pause stopped keeps its Downloading row.
                            download.status == DownloadStatus.Queued ||
                                (queuePaused && download.status == DownloadStatus.Downloading) ->
                                "Queued" to NineLivesTheme.colors.archiveTextMuted
                            download.status == DownloadStatus.Downloading -> "Downloading" to NineLivesTheme.colors.goldFilament
                            download.status == DownloadStatus.Paused -> "Paused" to NineLivesTheme.colors.archiveWarning
                            download.status == DownloadStatus.Failed -> "Failed" to NineLivesTheme.colors.archiveError
                            else -> "" to NineLivesTheme.colors.archiveTextMuted
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor,
                            fontSize = 11.sp,
                        )

                        // Size
                        Text(
                            text = download.sizeDisplay,
                            style = MaterialTheme.typography.labelSmall,
                            color = NineLivesTheme.colors.archiveTextMuted,
                            fontSize = 11.sp,
                        )
                    }

                    // Error message
                    if (download.status == DownloadStatus.Failed && !download.errorMessage.isNullOrEmpty()) {
                        Text(
                            text = download.errorMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = NineLivesTheme.colors.archiveError,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 10.sp,
                        )
                    }
                }

                // Action buttons
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (download.status == DownloadStatus.Downloading || download.status == DownloadStatus.Queued) {
                        IconButton(
                            onClick = onPause,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Pause,
                                contentDescription = "Pause",
                                tint = NineLivesTheme.colors.archiveTextSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    if (download.status == DownloadStatus.Paused || download.status == DownloadStatus.Failed) {
                        IconButton(
                            onClick = onResume,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                Icons.Outlined.PlayArrow,
                                contentDescription = if (download.status == DownloadStatus.Failed) "Retry" else "Resume",
                                tint = NineLivesTheme.colors.goldFilament,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    IconButton(
                        onClick = onCancel,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "Cancel",
                            tint = NineLivesTheme.colors.archiveError,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            // Progress bar
            if (download.status == DownloadStatus.Downloading || download.status == DownloadStatus.Queued) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = NineLivesTheme.colors.goldFilament,
                    trackColor = NineLivesTheme.colors.archiveOutline.copy(alpha = 0.3f),
                )

                // Progress text
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${download.progress.toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveTextMuted,
                        fontSize = 10.sp,
                    )
                    Text(
                        text = "${download.downloadedBytes.toDisplaySize()} / ${download.totalBytes.toDisplaySize()}",
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveTextMuted,
                        fontSize = 10.sp,
                    )
                }
            }

            // One book over mobile data, now. The setting stays as it is.
            if (waitingForWifi) {
                TextButton(
                    onClick = onUseMobileData,
                    modifier = Modifier.align(Alignment.End),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Icon(
                        Icons.Outlined.SignalCellularAlt,
                        contentDescription = null,
                        tint = NineLivesTheme.colors.goldFilament,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = WifiOnlyCopy.USE_MOBILE_DATA,
                        style = MaterialTheme.typography.labelMedium,
                        color = NineLivesTheme.colors.goldFilament,
                    )
                }
            }
        }
    }
}

// ═════════════════════════════════════════════════════════════════════════════
//  Completed Download Card
// ═════════════════════════════════════════════════════════════════════════════

@Composable
private fun CompletedDownloadCard(
    item: DownloadsViewModel.DownloadUiItem,
    onDelete: () -> Unit,
) {
    val download = item.download

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = NineLivesTheme.colors.archiveVoidSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Cover thumbnail
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(NineLivesTheme.colors.archiveVoidElevated),
            ) {
                BookCoverImage(
                    coverUrl = item.coverPath,
                    contentDescription = download.title,
                    modifier = Modifier.fillMaxSize(),
                    title = download.title,
                    bookId = download.audioBookId,
                    thumbnailWidthPx = THUMBNAIL_COVER_WIDTH_PX,
                )
            }

            // Title + completed info
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = download.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = NineLivesTheme.colors.archiveTextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = NineLivesTheme.colors.archiveSuccess,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Downloaded",
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveSuccess,
                        fontSize = 11.sp,
                    )
                    // A book listed from its row alone has no download
                    // record, so no byte count to show.
                    if (download.totalBytes > 0) {
                        Text(
                            text = download.sizeDisplay,
                            style = MaterialTheme.typography.labelSmall,
                            color = NineLivesTheme.colors.archiveTextMuted,
                            fontSize = 11.sp,
                        )
                    }
                }
            }

            // Delete button
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    Icons.Outlined.Delete,
                    contentDescription = RemoveDownloadCopy.iconLabel(download.title),
                    tint = NineLivesTheme.colors.archiveError.copy(alpha = 0.7f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

// ═════════════════════════════════════════════════════════════════════════════
//  Empty State
// ═════════════════════════════════════════════════════════════════════════════

@Composable
private fun EmptyDownloadsState(isLocalMode: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.CloudDownload,
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            tint = NineLivesTheme.colors.archiveTextMuted,
        )

        Spacer(modifier = Modifier.height(20.dp))

        Text(
            text = CopyStyleGuide.Downloads.DOWNLOADS_NAV,
            style = MaterialTheme.typography.titleMedium,
            color = NineLivesTheme.colors.archiveTextPrimary,
            fontWeight = FontWeight.SemiBold,
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = if (isLocalMode) {
                "Downloads aren't available in Local Mode. Your scanned audio is already on-device."
            } else {
                CopyEngine.getEmptyStateFlavor(
                    CopyStyleGuide.EmptyStates.EMPTY_DOWNLOADS_RITUAL,
                    CopyStyleGuide.EmptyStates.EMPTY_DOWNLOADS_UNHINGED,
                ) ?: CopyStyleGuide.EmptyStates.EMPTY_DOWNLOADS_NORMAL
            },
            style = MaterialTheme.typography.bodySmall,
            color = NineLivesTheme.colors.archiveTextMuted,
            textAlign = TextAlign.Center,
        )
    }
}

// ═════════════════════════════════════════════════════════════════════════════
//  Helpers
// ═════════════════════════════════════════════════════════════════════════════

