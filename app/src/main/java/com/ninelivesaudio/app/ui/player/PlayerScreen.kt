package com.ninelivesaudio.app.ui.player

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.alpha
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ninelivesaudio.app.ui.components.BookCoverImage
import com.ninelivesaudio.app.domain.model.Bookmark
import com.ninelivesaudio.app.domain.model.Chapter
import com.ninelivesaudio.app.ui.components.ContainmentFrame
import com.ninelivesaudio.app.ui.components.chapterListLabel
import com.ninelivesaudio.app.ui.components.FluorescentSquareProgress
import com.ninelivesaudio.app.domain.util.toClockString
import com.ninelivesaudio.app.ui.copy.unhinged.catalog.BookWhisperCatalog
import com.ninelivesaudio.app.entitlement.FreeTier
import com.ninelivesaudio.app.ui.components.GatedMenuItem
import com.ninelivesaudio.app.ui.theme.NineLivesTheme
import com.ninelivesaudio.app.ui.unlock.UnlockViewModel
import com.ninelivesaudio.app.ui.theme.unhinged.*
import kotlin.time.Duration

@Composable
fun PlayerScreen(
    onNavigateToUnlock: () -> Unit = {},
    viewModel: PlayerViewModel = hiltViewModel(),
    unlockViewModel: UnlockViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val unlockState by unlockViewModel.uiState.collectAsStateWithLifecycle()
    val isUnlocked = unlockState.isUnlocked

    // EQ bottom sheet
    if (uiState.showEqSheet) {
        EqSheet(
            eqEnabled = uiState.eqEnabled,
            bandGains = uiState.eqBandGains,
            bandFrequencies = uiState.eqBandFrequencies,
            bandRange = uiState.eqBandRange,
            volumeBoost = uiState.volumeBoost,
            onToggleEq = { viewModel.setEqEnabled(!uiState.eqEnabled) },
            onBandGainChange = viewModel::setEqBandGain,
            onVolumeBoostChange = viewModel::setVolumeBoost,
            onDismiss = { viewModel.dismissEqSheet() },
        )
    }

    // Bookmark bottom sheet
    if (uiState.showBookmarks) {
        BookmarkSheet(
            bookmarks = uiState.bookmarks,
            loadFailed = uiState.bookmarksLoadFailed,
            onRetry = { viewModel.retryBookmarks() },
            positionText = uiState.positionText,
            onAddBookmark = { title -> viewModel.addBookmark(title) },
            onSeekToBookmark = { bookmark -> viewModel.seekToBookmark(bookmark) },
            onDeleteBookmark = { bookmark -> viewModel.deleteBookmark(bookmark) },
            onDismiss = { viewModel.dismissBookmarks() },
        )
    }

    if (!uiState.hasBook) {
        EmptyPlayerState()
        return
    }

    val animatedBookProgress by animateFloatAsState(
        targetValue = uiState.progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 600),
        label = "book_progress",
    )

    val chapterProgress = if (uiState.currentChapterDuration > Duration.ZERO &&
                                   uiState.currentChapterPosition >= Duration.ZERO) {
        (uiState.currentChapterPosition.inWholeMilliseconds.toFloat() /
         uiState.currentChapterDuration.inWholeMilliseconds.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NineLivesTheme.colors.archiveVoidDeep)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // ─── Source Badge ─────────────────────────────────────────────
        if (uiState.isLocalFile) {
            Surface(
                color = NineLivesTheme.colors.archiveInfo.copy(alpha = 0.15f),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = "Playing from local file",
                    style = MaterialTheme.typography.labelSmall,
                    color = NineLivesTheme.colors.archiveInfo,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        // ─── Cover Art with Cosmic Progress Ring ────────────────────
        Box(
            modifier = Modifier
                .fillMaxWidth(0.78f)
                .aspectRatio(1f),
            contentAlignment = Alignment.Center,
        ) {
            // Cover art — inset for ring clearance
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .padding(14.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(NineLivesTheme.colors.archiveVoidElevated),
            ) {
                BookCoverImage(
                    coverUrl = uiState.coverUrl,
                    contentDescription = uiState.title,
                    modifier = Modifier.fillMaxSize(),
                    title = uiState.title,
                )
            }

            // Containment frame overlay
            ContainmentFrame(
                modifier = Modifier.matchParentSize(),
                inset = 10.dp,
                cornerRadius = 12.dp,
            )

            // Fluorescent square progress glow
            FluorescentSquareProgress(
                progress = animatedBookProgress,
                modifier = Modifier.matchParentSize(),
                cornerRadius = 12.dp,
                padding = 14.dp,
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        // ─── Title / Author / Chapter (no giant halo rings) ─────────
        TitleAuthorBlock(uiState)

        Spacer(modifier = Modifier.height(10.dp))
        BookWhisperCard(uiState)

        Spacer(modifier = Modifier.height(16.dp))

        // ─── Chapter Seek Bar (Interactive) ─────────────────────────
        if (uiState.chapters.isNotEmpty() && uiState.currentChapterIndex >= 0) {
            Column(modifier = Modifier.fillMaxWidth()) {
                val chapterLabel = buildString {
                    append("Chapter ${uiState.currentChapterIndex + 1} of ${uiState.chapters.size}")
                }

                Text(
                    text = chapterLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = NineLivesTheme.colors.archiveTextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(modifier = Modifier.height(4.dp))

                var isChapterDragging by remember { mutableStateOf(false) }
                var chapterDragValue by remember { mutableFloatStateOf(0f) }

                Slider(
                    value = if (isChapterDragging) chapterDragValue else chapterProgress,
                    onValueChange = { value ->
                        isChapterDragging = true
                        chapterDragValue = value
                    },
                    onValueChangeFinished = {
                        viewModel.seekToChapterPosition(chapterDragValue)
                        isChapterDragging = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = NineLivesTheme.colors.impossibleAccent,
                        activeTrackColor = NineLivesTheme.colors.impossibleAccent,
                        inactiveTrackColor = NineLivesTheme.colors.archiveOutline.copy(alpha = 0.3f),
                    ),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = uiState.currentChapterPosition.toClockString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveTextMuted,
                    )
                    Text(
                        text = uiState.currentChapterDuration.toClockString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveTextMuted,
                    )
                }
            }
        } else {
            // ─── No Chapters: Total Book Seek Bar ───────────────────
            Column(modifier = Modifier.fillMaxWidth()) {
                var isDragging by remember { mutableStateOf(false) }
                var dragValue by remember { mutableFloatStateOf(0f) }

                Slider(
                    value = if (isDragging) dragValue else uiState.progress,
                    onValueChange = { value ->
                        isDragging = true
                        dragValue = value
                    },
                    onValueChangeFinished = {
                        viewModel.seekTo(dragValue)
                        isDragging = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = NineLivesTheme.colors.goldFilament,
                        activeTrackColor = NineLivesTheme.colors.goldFilament,
                        inactiveTrackColor = NineLivesTheme.colors.archiveOutline.copy(alpha = 0.3f),
                    ),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = uiState.positionText,
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveTextMuted,
                    )
                    Text(
                        text = uiState.remainingText,
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveTextMuted,
                    )
                }
            }
        }

        // ─── Total Book Progress (read-only text) ──────────────────
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "${uiState.positionText} / ${uiState.durationText}",
            style = MaterialTheme.typography.labelSmall,
            color = NineLivesTheme.colors.archiveTextMuted.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(16.dp))

        // ─── Playback Controls ────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Restarts the current chapter, or goes back one near its start,
            // so it stays usable in the first chapter too.
            val canGoPrevious = uiState.chapters.isNotEmpty()
            IconButton(
                onClick = viewModel::skipToPreviousChapter,
                enabled = canGoPrevious,
            ) {
                Icon(
                    Icons.Outlined.SkipPrevious,
                    contentDescription = "Previous Chapter",
                    tint = if (canGoPrevious) NineLivesTheme.colors.archiveTextSecondary else NineLivesTheme.colors.archiveTextMuted.copy(alpha = 0.4f),
                    modifier = Modifier.size(28.dp),
                )
            }

            IconButton(onClick = viewModel::skipBackward) {
                Icon(
                    Icons.Outlined.Replay10,
                    contentDescription = "Skip back 10s",
                    tint = NineLivesTheme.colors.archiveTextPrimary,
                    modifier = Modifier.size(36.dp),
                )
            }

            IconButton(
                onClick = viewModel::playPause,
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(NineLivesTheme.colors.goldFilament),
            ) {
                if (uiState.isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        color = NineLivesTheme.colors.archiveVoidDeep,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        imageVector = if (uiState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (uiState.isPlaying) "Pause" else "Play",
                        tint = NineLivesTheme.colors.archiveVoidDeep,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }

            IconButton(onClick = viewModel::skipForward) {
                Icon(
                    Icons.Outlined.Forward30,
                    contentDescription = "Skip forward 30s",
                    tint = NineLivesTheme.colors.archiveTextPrimary,
                    modifier = Modifier.size(36.dp),
                )
            }

            IconButton(
                onClick = {
                    val nextIndex = uiState.currentChapterIndex + 1
                    if (nextIndex < uiState.chapters.size) viewModel.seekToChapter(nextIndex)
                },
                enabled = uiState.currentChapterIndex < uiState.chapters.size - 1,
            ) {
                Icon(
                    Icons.Outlined.SkipNext,
                    contentDescription = "Next Chapter",
                    tint = if (uiState.currentChapterIndex < uiState.chapters.size - 1) NineLivesTheme.colors.archiveTextSecondary else NineLivesTheme.colors.archiveTextMuted.copy(alpha = 0.4f),
                    modifier = Modifier.size(28.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // ─── Secondary Controls Row ───────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChapterSelectorButton(
                chapters = uiState.chapters,
                currentChapterIndex = uiState.currentChapterIndex,
                onChapterSelected = viewModel::seekToChapter,
            )

            SpeedButton(
                currentSpeed = uiState.speed,
                options = viewModel.speedOptions,
                onSpeedSelected = viewModel::setSpeed,
                isUnlocked = isUnlocked,
                onNavigateToUnlock = onNavigateToUnlock,
            )

            SleepTimerButton(
                isActive = uiState.sleepTimerActive,
                timerText = uiState.sleepTimerText,
                options = viewModel.sleepTimerOptions,
                onTimerSelected = viewModel::setSleepTimer,
                isUnlocked = isUnlocked,
                onNavigateToUnlock = onNavigateToUnlock,
            )

            // Bookmark button
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.clickable { viewModel.toggleBookmarks() },
            ) {
                Icon(
                    Icons.Outlined.Bookmarks,
                    contentDescription = "Bookmarks",
                    tint = if (uiState.bookmarks.isNotEmpty()) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextSecondary,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = if (uiState.bookmarks.isNotEmpty()) "${uiState.bookmarks.size}" else "Marks",
                    style = MaterialTheme.typography.labelSmall,
                    color = NineLivesTheme.colors.archiveTextMuted,
                    fontSize = 10.sp,
                )
            }

            EqButton(
                eqEnabled = uiState.eqEnabled,
                onToggleEq = { viewModel.setEqEnabled(!uiState.eqEnabled) },
                // The engine forces EQ off and boost to zero while free, so an
                // ungated entry point opened a sheet whose controls did nothing.
                onOpenEq = { if (isUnlocked) viewModel.toggleEqSheet() else onNavigateToUnlock() },
                eqLocked = !isUnlocked,
            )
        }

        // Sleep timer countdown (with pulsing alpha during grace period)
        if (uiState.sleepTimerActive && uiState.sleepTimerText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))

            val alpha = if (uiState.sleepTimerInGrace) {
                val transition = rememberInfiniteTransition(label = "graceGlow")
                transition.animateFloat(
                    initialValue = 0.4f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(800),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "graceAlpha",
                ).value
            } else {
                1f
            }

            Text(
                text = uiState.sleepTimerText,
                style = MaterialTheme.typography.labelSmall,
                color = NineLivesTheme.colors.goldFilament.copy(alpha = alpha),
                textAlign = TextAlign.Center,
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
    }
}

// ─── Title / Author Block ────────────────────────────────────────────────────

@Composable
private fun TitleAuthorBlock(uiState: PlayerViewModel.UiState) {
    Text(
        text = uiState.title,
        style = MaterialTheme.typography.headlineMedium,
        color = NineLivesTheme.colors.archiveTextPrimary,
        fontWeight = FontWeight.Bold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
    )

    Spacer(modifier = Modifier.height(4.dp))

    Text(
        text = uiState.author,
        style = MaterialTheme.typography.titleMedium,
        color = NineLivesTheme.colors.archiveTextSecondary,
        textAlign = TextAlign.Center,
    )

    uiState.seriesName?.let { series ->
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = series,
            style = MaterialTheme.typography.bodyMedium,
            color = NineLivesTheme.colors.goldFilament,
            textAlign = TextAlign.Center,
        )
    }

}

@Composable
private fun BookWhisperCard(uiState: PlayerViewModel.UiState) {
    // Derive the whisper from book ID + listening position + finished state.
    // Re-keyed on bookmarkItemId (book ID) so it stays stable while scrubbing.
    val bookId = uiState.bookmarkItemId ?: uiState.title
    val whisper = remember(bookId, uiState.duration) {
        BookWhisperCatalog.getWhisper(
            bookId = bookId,
            position = uiState.position,
            duration = uiState.duration,
            isFinished = uiState.progress >= 1f,
        )
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = NineLivesTheme.colors.archiveVoidElevated,
        border = BorderStroke(1.dp, NineLivesTheme.colors.archiveOutline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = whisper,
            style = MaterialTheme.typography.bodySmall,
            color = NineLivesTheme.colors.archiveTextMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun ChapterSelectorButton(
    chapters: List<Chapter>,
    currentChapterIndex: Int,
    onChapterSelected: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    if (chapters.isEmpty()) return

    Box {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.clickable { expanded = true },
        ) {
            Icon(
                imageVector = Icons.Outlined.MenuBook,
                contentDescription = "Chapter selector",
                tint = NineLivesTheme.colors.archiveTextSecondary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = "Chapter",
                style = MaterialTheme.typography.labelSmall,
                color = NineLivesTheme.colors.archiveTextMuted,
                fontSize = 10.sp,
            )
        }

    }

    // Composed only while open, so a book with hundreds of chapters builds
    // nothing until asked and then only the rows on screen.
    if (expanded) {
        ChapterSheet(
            chapters = chapters,
            currentChapterIndex = currentChapterIndex,
            onChapterSelected = {
                onChapterSelected(it)
                expanded = false
            },
            onDismiss = { expanded = false },
        )
    }
}

/** The row the chapter list opens scrolled to: the chapter that is playing. */
internal fun chapterListInitialIndex(currentChapterIndex: Int, chapterCount: Int): Int =
    currentChapterIndex.coerceIn(0, (chapterCount - 1).coerceAtLeast(0))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChapterSheet(
    chapters: List<Chapter>,
    currentChapterIndex: Int,
    onChapterSelected: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = chapterListInitialIndex(currentChapterIndex, chapters.size),
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NineLivesTheme.colors.archiveVoidSurface,
        contentColor = NineLivesTheme.colors.archiveTextPrimary,
    ) {
        Text(
            text = "Chapters",
            style = MaterialTheme.typography.titleMedium,
            color = NineLivesTheme.colors.goldFilament,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 20.dp),
        )

        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
            itemsIndexed(chapters) { index, chapter ->
                Text(
                    text = chapterListLabel(index, chapter.title),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (index == currentChapterIndex) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextPrimary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onChapterSelected(index) }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                )
            }
        }
    }
}

@Composable
private fun EqButton(
    eqEnabled: Boolean,
    onToggleEq: () -> Unit,
    onOpenEq: () -> Unit,
    eqLocked: Boolean = false,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clickable(onClick = onOpenEq)
            .alpha(if (eqLocked) 0.38f else 1f),
    ) {
        Icon(
            Icons.Outlined.Equalizer,
            contentDescription = "Equalizer",
            tint = if (eqEnabled) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextSecondary,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = if (eqEnabled) "EQ" else "EQ",
            style = MaterialTheme.typography.labelSmall,
            color = if (eqEnabled) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextMuted,
            fontSize = 10.sp,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EqSheet(
    eqEnabled: Boolean,
    bandGains: List<Int>,
    bandFrequencies: List<Int>,
    bandRange: Pair<Int, Int>,
    volumeBoost: Int,
    onToggleEq: () -> Unit,
    onBandGainChange: (Int, Int) -> Unit,
    onVolumeBoostChange: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val (minGain, maxGain) = bandRange

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NineLivesTheme.colors.archiveVoidSurface,
        contentColor = NineLivesTheme.colors.archiveTextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
        ) {
            // Header with toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Equalizer",
                    style = MaterialTheme.typography.titleMedium,
                    color = NineLivesTheme.colors.goldFilament,
                    fontWeight = FontWeight.Bold,
                )
                Switch(
                    checked = eqEnabled,
                    onCheckedChange = { onToggleEq() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = NineLivesTheme.colors.goldFilament,
                        checkedTrackColor = NineLivesTheme.colors.goldFilamentFaint,
                        uncheckedThumbColor = NineLivesTheme.colors.archiveTextSecondary,
                        uncheckedTrackColor = NineLivesTheme.colors.archiveVoidElevated,
                    ),
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Volume Boost slider
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Volume Boost",
                    style = MaterialTheme.typography.labelMedium,
                    color = NineLivesTheme.colors.archiveTextSecondary,
                )
                Text(
                    text = "+${volumeBoost / 100}dB",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (volumeBoost > 0) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextMuted,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Slider(
                value = volumeBoost.toFloat(),
                onValueChange = { onVolumeBoostChange(it.toInt()) },
                valueRange = 0f..1000f,
                modifier = Modifier.fillMaxWidth(),
                colors = SliderDefaults.colors(
                    thumbColor = NineLivesTheme.colors.goldFilament,
                    activeTrackColor = NineLivesTheme.colors.goldFilament,
                    inactiveTrackColor = NineLivesTheme.colors.archiveOutline,
                ),
            )

            Spacer(modifier = Modifier.height(8.dp))

            // dB labels
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "+${maxGain / 100}dB",
                    style = MaterialTheme.typography.labelSmall,
                    color = NineLivesTheme.colors.archiveTextMuted,
                    fontSize = 9.sp,
                )
                Text(
                    text = "0dB",
                    style = MaterialTheme.typography.labelSmall,
                    color = NineLivesTheme.colors.archiveTextMuted,
                    fontSize = 9.sp,
                )
                Text(
                    text = "${minGain / 100}dB",
                    style = MaterialTheme.typography.labelSmall,
                    color = NineLivesTheme.colors.archiveTextMuted,
                    fontSize = 9.sp,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Band sliders — vertical sliders arranged horizontally
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                bandGains.forEachIndexed { index, gain ->
                    val freq = bandFrequencies.getOrElse(index) { 0 }
                    EqBandSlider(
                        gain = gain,
                        minGain = minGain,
                        maxGain = maxGain,
                        frequencyLabel = formatFrequency(freq),
                        enabled = eqEnabled,
                        onGainChange = { newGain -> onBandGainChange(index, newGain) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Reset button
            OutlinedButton(
                onClick = {
                    bandGains.indices.forEach { i -> onBandGainChange(i, 0) }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = eqEnabled,
                shape = RoundedCornerShape(10.dp),
                border = ButtonDefaults.outlinedButtonBorder(enabled = eqEnabled).copy(
                    brush = androidx.compose.ui.graphics.SolidColor(NineLivesTheme.colors.archiveVoidElevated)
                ),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = NineLivesTheme.colors.archiveTextSecondary,
                    disabledContentColor = NineLivesTheme.colors.archiveTextMuted,
                ),
            ) {
                Text("Reset EQ", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun EqBandSlider(
    gain: Int,
    minGain: Int,
    maxGain: Int,
    frequencyLabel: String,
    enabled: Boolean,
    onGainChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Gain value
        Text(
            text = "${if (gain >= 0) "+" else ""}${gain / 100}",
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) NineLivesTheme.colors.archiveTextSecondary else NineLivesTheme.colors.archiveTextMuted,
            fontSize = 9.sp,
        )

        // Vertical slider (rotated horizontal slider)
        Box(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Slider(
                value = gain.toFloat(),
                onValueChange = { onGainChange(it.toInt()) },
                valueRange = minGain.toFloat()..maxGain.toFloat(),
                enabled = enabled,
                modifier = Modifier
                    .width(160.dp)
                    .graphicsLayer {
                        rotationZ = -90f
                    },
                colors = SliderDefaults.colors(
                    thumbColor = if (enabled) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextMuted,
                    activeTrackColor = if (enabled) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextMuted,
                    inactiveTrackColor = NineLivesTheme.colors.archiveOutline,
                    disabledThumbColor = NineLivesTheme.colors.archiveTextMuted,
                    disabledActiveTrackColor = NineLivesTheme.colors.archiveTextMuted.copy(alpha = 0.5f),
                    disabledInactiveTrackColor = NineLivesTheme.colors.archiveOutline.copy(alpha = 0.5f),
                ),
            )
        }

        // Frequency label
        Text(
            text = frequencyLabel,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) NineLivesTheme.colors.archiveTextSecondary else NineLivesTheme.colors.archiveTextMuted,
            fontSize = 9.sp,
        )
    }
}

private fun formatFrequency(hz: Int): String = when {
    hz >= 1000 -> "${hz / 1000}k"
    else -> "$hz"
}

// ─── Speed Picker Button ──────────────────────────────────────────────────

@Composable
private fun SpeedButton(
    currentSpeed: Float,
    options: List<Float>,
    onSpeedSelected: (Float) -> Unit,
    isUnlocked: Boolean,
    onNavigateToUnlock: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.clickable { expanded = true },
        ) {
            Icon(
                Icons.Outlined.Speed,
                contentDescription = "Speed",
                tint = NineLivesTheme.colors.archiveTextSecondary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = "${currentSpeed}x",
                style = MaterialTheme.typography.labelSmall,
                color = if (currentSpeed != 1.0f) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextMuted,
                fontSize = 10.sp,
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = NineLivesTheme.colors.archiveVoidSurface,
        ) {
            options.forEach { speed ->
                if (!FreeTier.allowsSpeed(speed, isUnlocked)) {
                    // Every speed is free as of 2026-12-13, so nothing lands
                    // here today. Kept so the picker and the engine clamp read
                    // the same FreeTier rule: if a speed is ever gated again,
                    // a tap that silently did nothing would read as a broken
                    // app, not as a paywall.
                    GatedMenuItem(
                        label = "${speed}x",
                        onLockedTap = {
                            expanded = false
                            onNavigateToUnlock()
                        },
                    )
                    return@forEach
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            "${speed}x",
                            color = if (speed == currentSpeed) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextPrimary,
                            fontWeight = if (speed == currentSpeed) FontWeight.Bold else FontWeight.Normal,
                        )
                    },
                    onClick = {
                        onSpeedSelected(speed)
                        expanded = false
                    },
                )
            }
        }
    }
}

// ─── Sleep Timer Button ───────────────────────────────────────────────────

@Composable
private fun SleepTimerButton(
    isActive: Boolean,
    timerText: String,
    options: List<Int?>,
    onTimerSelected: (Int?) -> Unit,
    isUnlocked: Boolean,
    onNavigateToUnlock: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.clickable { expanded = true },
        ) {
            Icon(
                Icons.Outlined.Bedtime,
                contentDescription = "Sleep Timer",
                tint = if (isActive) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextSecondary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = if (isActive) "On" else "Off",
                style = MaterialTheme.typography.labelSmall,
                color = if (isActive) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextMuted,
                fontSize = 10.sp,
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = NineLivesTheme.colors.archiveVoidSurface,
        ) {
            options.forEach { minutes ->
                if (!FreeTier.allowsSleepTimer(minutes, isUnlocked)) {
                    // This was the reported bug: every preset was selectable on
                    // a free install, so the 30-minute limit the store listing
                    // promises did not exist anywhere in the app.
                    GatedMenuItem(
                        label = "$minutes min",
                        onLockedTap = {
                            expanded = false
                            onNavigateToUnlock()
                        },
                    )
                    return@forEach
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (minutes == null) "Off" else "$minutes min",
                            color = NineLivesTheme.colors.archiveTextPrimary,
                        )
                    },
                    onClick = {
                        onTimerSelected(minutes)
                        expanded = false
                    },
                )
            }
        }
    }
}

// ─── Empty State — "The Silence Holds" ───────────────────────────────────

@Composable
private fun EmptyPlayerState() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NineLivesTheme.colors.archiveVoidDeep),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.Headphones,
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            tint = NineLivesTheme.colors.archiveTextMuted,
        )
        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = "The Silence Holds",
            style = MaterialTheme.typography.titleMedium,
            color = NineLivesTheme.colors.archiveTextPrimary,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Choose a relic from the Archive to begin listening",
            style = MaterialTheme.typography.bodySmall,
            color = NineLivesTheme.colors.archiveTextMuted,
            textAlign = TextAlign.Center,
        )
    }
}

// ─── Bookmark Sheet ──────────────────────────────────────────────────────

internal const val BOOKMARKS_LOAD_FAILED_COPY = "Bookmarks didn't load. Tap to try again."

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BookmarkSheet(
    bookmarks: List<Bookmark>,
    loadFailed: Boolean,
    onRetry: () -> Unit,
    positionText: String,
    onAddBookmark: (String) -> Unit,
    onSeekToBookmark: (Bookmark) -> Unit,
    onDeleteBookmark: (Bookmark) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var newBookmarkTitle by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NineLivesTheme.colors.archiveVoidSurface,
        contentColor = NineLivesTheme.colors.archiveTextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
        ) {
            // Header
            Text(
                text = "Bookmarks",
                style = MaterialTheme.typography.titleMedium,
                color = NineLivesTheme.colors.goldFilament,
                fontWeight = FontWeight.Bold,
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Add bookmark row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = newBookmarkTitle,
                    onValueChange = { newBookmarkTitle = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            "Bookmark at $positionText",
                            color = NineLivesTheme.colors.archiveTextMuted,
                        )
                    },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NineLivesTheme.colors.goldFilament,
                        unfocusedBorderColor = NineLivesTheme.colors.archiveOutline,
                        cursorColor = NineLivesTheme.colors.goldFilament,
                        focusedTextColor = NineLivesTheme.colors.archiveTextPrimary,
                        unfocusedTextColor = NineLivesTheme.colors.archiveTextPrimary,
                    ),
                    shape = RoundedCornerShape(10.dp),
                )

                FilledIconButton(
                    onClick = {
                        val title = newBookmarkTitle.ifBlank { "Bookmark at $positionText" }
                        onAddBookmark(title)
                        newBookmarkTitle = ""
                    },
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = NineLivesTheme.colors.goldFilament,
                        contentColor = NineLivesTheme.colors.onAccent,
                    ),
                ) {
                    Icon(
                        Icons.Outlined.BookmarkAdd,
                        contentDescription = "Add bookmark",
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            if (loadFailed) {
                Text(
                    text = BOOKMARKS_LOAD_FAILED_COPY,
                    style = MaterialTheme.typography.bodySmall,
                    color = NineLivesTheme.colors.goldFilament,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onRetry)
                        .padding(vertical = 12.dp),
                    textAlign = TextAlign.Center,
                )
            }

            // Bookmark list
            if (bookmarks.isEmpty()) {
                // After a failed load the line above already speaks. "No
                // bookmarks yet" would claim the book has none.
                if (!loadFailed) {
                    Text(
                        text = "No bookmarks yet",
                        style = MaterialTheme.typography.bodySmall,
                        color = NineLivesTheme.colors.archiveTextMuted,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 300.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(
                        items = bookmarks,
                        key = { "${it.libraryItemId}_${it.time}" },
                    ) { bookmark ->
                        BookmarkRow(
                            bookmark = bookmark,
                            onSeek = { onSeekToBookmark(bookmark) },
                            onDelete = { onDeleteBookmark(bookmark) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BookmarkRow(
    bookmark: Bookmark,
    onSeek: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = NineLivesTheme.colors.archiveVoidElevated,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSeek),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Outlined.Bookmark,
                contentDescription = null,
                tint = NineLivesTheme.colors.goldFilament,
                modifier = Modifier.size(20.dp),
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = bookmark.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = NineLivesTheme.colors.archiveTextPrimary,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = bookmark.timeFormatted,
                    style = MaterialTheme.typography.labelSmall,
                    color = NineLivesTheme.colors.archiveTextMuted,
                    fontSize = 11.sp,
                )
            }

            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    Icons.Outlined.Delete,
                    contentDescription = "Delete bookmark",
                    tint = NineLivesTheme.colors.archiveError.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
