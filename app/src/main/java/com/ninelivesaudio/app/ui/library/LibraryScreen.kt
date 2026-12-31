package com.ninelivesaudio.app.ui.library

// Force rebuild v3 — merged PR14+PR15+PR16
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick as onClickAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ninelivesaudio.app.ui.components.ArchiveScreenHeader
import com.ninelivesaudio.app.ui.components.BookCoverImage
import com.ninelivesaudio.app.ui.components.THUMBNAIL_COVER_WIDTH_PX
import com.ninelivesaudio.app.domain.model.AudioBook
import com.ninelivesaudio.app.domain.model.SyncResult
import com.ninelivesaudio.app.ui.components.ContainmentFrame
import com.ninelivesaudio.app.ui.components.CornerSigils
import com.ninelivesaudio.app.ui.components.FluorescentSquareProgress
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

import com.ninelivesaudio.app.ui.animation.unhinged.anomalies.AnomalyHost
import com.ninelivesaudio.app.ui.animation.unhinged.anomalies.AnomalyTriggerContext
import com.ninelivesaudio.app.ui.copy.unhinged.CopyEngine
import com.ninelivesaudio.app.ui.copy.unhinged.CopyStyleGuide
import com.ninelivesaudio.app.ui.copy.unhinged.catalog.BookWhisperCatalog
import com.ninelivesaudio.app.entitlement.FreeTier
import com.ninelivesaudio.app.ui.components.GatedControl
import com.ninelivesaudio.app.ui.theme.NineLivesTheme
import com.ninelivesaudio.app.ui.unlock.UnlockViewModel
import com.ninelivesaudio.app.ui.theme.unhinged.*

/** Room under the last row for the mini player, which the letter rail also stops short of. */
private val LIBRARY_LIST_BOTTOM_PADDING = 100.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onNavigateToBookDetail: (String) -> Unit = {},
    onNavigateToUnlock: () -> Unit = {},
    viewModel: LibraryViewModel = hiltViewModel(),
    unlockViewModel: UnlockViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val unlockState by unlockViewModel.uiState.collectAsStateWithLifecycle()
    val isUnlocked = unlockState.isUnlocked
    val whisperEpoch by viewModel.whisperEpoch.collectAsStateWithLifecycle()

    // Increment whisper epoch each time this screen enters composition
    // (i.e. each time the user navigates to the Library tab).
    LaunchedEffect(Unit) {
        viewModel.incrementWhisperEpoch()
        viewModel.onScreenEntered()
    }

    val shelfDecision = remember(
        uiState.lastSyncResult,
        uiState.lastSyncSequence,
        uiState.lastSyncFailedLibraryIds,
        uiState.selectedLibraryFetchResult,
        uiState.selectedLibraryFetchSequence,
        uiState.selectedLibraryFetchPersisted,
        uiState.selectedLibrary?.id,
        uiState.totalBookCount,
    ) {
        decideLibraryShelf(
            lastSyncResult = uiState.lastSyncResult,
            lastSyncSequence = uiState.lastSyncSequence,
            lastSyncFailedLibraryIds = uiState.lastSyncFailedLibraryIds,
            selectedLibraryFetchResult = uiState.selectedLibraryFetchResult,
            selectedLibraryFetchSequence = uiState.selectedLibraryFetchSequence,
            selectedLibraryFetchPersisted = uiState.selectedLibraryFetchPersisted,
            selectedLibraryId = uiState.selectedLibrary?.id,
            cachedCount = uiState.totalBookCount,
        )
    }

    val archiveSubtitle = CopyEngine.getSubtitle(
        ritualSubtitle = "Cataloged echoes, awaiting selection.",
        unhingedSubtitle = "Every spine twitches if you stare long enough.",
    )
    var filtersExpanded by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (filtersExpanded) 180f else 0f,
        animationSpec = tween(250),
        label = "chevron",
    )

    AnomalyHost(
        currentContext = AnomalyTriggerContext.LIBRARY,
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(NineLivesTheme.colors.archiveVoidDeep)
        ) {
            // ─── Pinned Header ────────────────────────────────────────────
            ArchiveScreenHeader(
                title = CopyStyleGuide.Library.LIBRARY_NAV,
                subtitle = archiveSubtitle,
            )

            // ─── Pinned Search + Filter Toggle ────────────────────────────
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RelicSearchBar(
                        query = uiState.searchQuery,
                        onQueryChange = viewModel::onSearchQueryChanged,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { filtersExpanded = !filtersExpanded },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = if (filtersExpanded) "Hide filters" else "Show filters",
                            tint = if (filtersExpanded) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextSecondary,
                            modifier = Modifier.graphicsLayer {
                                rotationZ = chevronRotation
                            },
                        )
                    }
                }

                AnimatedVisibility(
                    visible = filtersExpanded,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StoneTabsRow(
                            selectedTab = uiState.selectedTab,
                            onTabSelected = viewModel::onLibraryTabChanged,
                            isLocalMode = uiState.isLocalMode,
                            isUnlocked = isUnlocked,
                            onNavigateToUnlock = onNavigateToUnlock,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        LibraryFiltersRow(
                            uiState = uiState,
                            isUnlocked = isUnlocked,
                            onNavigateToUnlock = onNavigateToUnlock,
                            onViewModeChanged = viewModel::onViewModeChanged,
                            onSortModeChanged = viewModel::onSortModeChanged,
                            onHideFinishedChanged = viewModel::onHideFinishedChanged,
                            onShowDownloadedOnlyChanged = viewModel::onShowDownloadedOnlyChanged,
                            onResetFilters = viewModel::resetFilters,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // A load or filter that threw. Shown over every shelf state,
                // full or empty, so a failed query is never silent.
                uiState.errorMessage?.let { message ->
                    LibraryErrorBanner(
                        message = message,
                        onRetry = viewModel::refresh,
                        onDismiss = viewModel::dismissError,
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
            }

            // ─── Content ──────────────────────────────────────────────────
            PullToRefreshBox(
                isRefreshing = uiState.isRefreshing,
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    uiState.isLoading && uiState.filteredBooks.isEmpty() -> {
                        LoadingState()
                    }
                    shelfDecision is LibraryShelfDecision.LoadFailed && uiState.filteredBooks.isEmpty() -> {
                        LibraryLoadFailedState(
                            result = shelfDecision.result,
                            signInRefused = uiState.signInRefused,
                            onRetry = viewModel::refresh,
                        )
                    }
                    uiState.filteredBooks.isEmpty() -> {
                        RefreshableEmptyLibraryContent(
                            warning = (shelfDecision as? LibraryShelfDecision.ShowShelf)
                                ?.warning
                                ?.let { warning ->
                                    @Composable {
                                        SyncWarningBanner(
                                            signInRefused = uiState.signInRefused,
                                            result = warning,
                                            onRetry = viewModel::refresh,
                                            showingSavedBooks = false,
                                            modifier = Modifier.padding(horizontal = 18.dp),
                                        )
                                    }
                                },
                        ) {
                            EmptyState(uiState)
                        }
                    }
                    else -> {
                        val listState = rememberLazyListState()
                        val syncWarning = (shelfDecision as? LibraryShelfDecision.ShowShelf)?.warning
                        val flatShelf = uiState.effectiveViewMode == ViewMode.ALL

                        // Where each letter starts, worked out off the main thread
                        // once per list change. Scrolling and dragging the rail only
                        // look this up, so a shelf of 8,000 books costs nothing per frame.
                        val flatBooks = uiState.filteredBooks
                        val groupedItems = uiState.groupedListItems
                        val sortMode = uiState.sortMode
                        // Keyed on the list itself, not its contents, so a new list
                        // is one reference check here and never a compare of 8,000 books.
                        val shelfKey = IdentityKey(if (flatShelf) flatBooks else groupedItems)
                        val letterIndex by produceState(LetterIndex.Empty, shelfKey, flatShelf, sortMode) {
                            value = withContext(Dispatchers.Default) {
                                if (flatShelf) flatLetterIndex(flatBooks, sortMode)
                                else groupedLetterIndex(groupedItems, sortMode)
                            }
                        }

                        Box(modifier = Modifier.fillMaxSize()) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(
                                    start = 18.dp,
                                    end = 18.dp,
                                    top = 0.dp,
                                    bottom = LIBRARY_LIST_BOTTOM_PADDING,
                                ),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                syncWarning?.let { warning ->
                                    item(key = "sync-warning") {
                                        SyncWarningBanner(
                                            signInRefused = uiState.signInRefused,
                                            result = warning,
                                            onRetry = viewModel::refresh,
                                        )
                                    }
                                }
                                // The mode in effect, not the stored choice: a grouped view
                                // whose unlock was lost shows the flat shelf.
                                if (uiState.effectiveViewMode == ViewMode.ALL) {
                                    // Flat list in ALL mode
                                    itemsIndexed(
                                        items = uiState.filteredBooks,
                                        key = { _, book -> book.id },
                                    ) { index, book ->
                                        ArchiveBookListItem(
                                            book = book,
                                            index = index,
                                            whisperEpoch = whisperEpoch,
                                            onClick = { onNavigateToBookDetail(book.id) },
                                        )
                                    }
                                } else {
                                    // Grouped expandable list in SERIES / AUTHOR / GENRE modes
                                    itemsIndexed(
                                        items = uiState.groupedListItems,
                                        key = { _, item -> item.listKey },
                                    ) { index, item ->
                                        when (item) {
                                            is LibraryListItem.GroupHeader -> GroupHeaderRow(
                                                title = item.title,
                                                count = item.count,
                                                isExpanded = item.isExpanded,
                                                onClick = { viewModel.onGroupExpansionToggled(item.groupKey) },
                                            )
                                            is LibraryListItem.BookRow -> ArchiveBookListItem(
                                                book = item.book,
                                                index = index,
                                                whisperEpoch = whisperEpoch,
                                                onClick = { onNavigateToBookDetail(item.book.id) },
                                            )
                                        }
                                    }
                                }
                            }

                            LetterIndexRail(
                                index = letterIndex,
                                listState = listState,
                                // The banner is the one list item ahead of the shelf rows.
                                leadingItemCount = if (syncWarning != null) 1 else 0,
                                bottomInset = LIBRARY_LIST_BOTTOM_PADDING,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Keeps an empty library shelf in the same nested-scroll path as populated rows,
 * so [PullToRefreshBox] can receive a downward pull before any books exist.
 */
@Composable
internal fun RefreshableEmptyLibraryContent(
    warning: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item(key = "empty-library-content") {
            Column(modifier = Modifier.fillParentMaxSize()) {
                warning?.let { warningContent ->
                    warningContent()
                }
                Box(modifier = Modifier.weight(1f)) {
                    content()
                }
            }
        }
    }
}

// (ArchiveControlDeck removed — header + search + filters are now pinned above the list)

// ─── Relic Search Bar ────────────────────────────────────────────────────

/** What TalkBack calls the search box. */
internal const val SEARCH_FIELD_LABEL = "Search the library"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RelicSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            // The hint inside the box changes with the copy mode, so give
            // TalkBack one steady name for the field.
            .semantics { contentDescription = SEARCH_FIELD_LABEL }
            .shadow(
                elevation = if (isFocused) 6.dp else 2.dp,
                shape = RoundedCornerShape(12.dp),
                ambientColor = NineLivesTheme.colors.goldFilament.copy(alpha = if (isFocused) 0.35f else 0.12f),
                spotColor = NineLivesTheme.colors.goldFilament.copy(alpha = if (isFocused) 0.35f else 0.12f),
            ),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = NineLivesTheme.colors.archiveTextPrimary),
        cursorBrush = SolidColor(NineLivesTheme.colors.goldFilament),
        interactionSource = interactionSource,
        decorationBox = { innerTextField ->
            OutlinedTextFieldDefaults.DecorationBox(
                value = query,
                innerTextField = innerTextField,
                enabled = true,
                singleLine = true,
                visualTransformation = VisualTransformation.None,
                interactionSource = interactionSource,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                placeholder = {
                    Text(
                        CopyEngine.getSearchHint(
                            normalHint = "Search titles, authors, or series",
                            ritualHint = "Seek titles, authors, or bloodlines",
                            unhingedHint = "Whisper a title and see what answers back",
                        ),
                        color = if (isFocused) NineLivesTheme.colors.archiveTextSecondary else NineLivesTheme.colors.archiveTextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                },
                leadingIcon = {
                    Icon(
                        Icons.Outlined.Search,
                        contentDescription = null,
                        tint = if (isFocused) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { onQueryChange("") },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Clear,
                                contentDescription = "Clear search",
                                tint = NineLivesTheme.colors.archiveTextMuted,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                } else null,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = NineLivesTheme.colors.goldFilament.copy(alpha = 0.95f),
                    unfocusedBorderColor = NineLivesTheme.colors.archiveOutline,
                    focusedContainerColor = NineLivesTheme.colors.archiveVoidSurface,
                    unfocusedContainerColor = NineLivesTheme.colors.archiveVoidSurface,
                    focusedTextColor = NineLivesTheme.colors.archiveTextPrimary,
                    unfocusedTextColor = NineLivesTheme.colors.archiveTextPrimary,
                    cursorColor = NineLivesTheme.colors.goldFilament,
                ),
                container = {
                    OutlinedTextFieldDefaults.ContainerBox(
                        enabled = true,
                        isError = false,
                        interactionSource = interactionSource,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = NineLivesTheme.colors.goldFilament.copy(alpha = 0.95f),
                            unfocusedBorderColor = NineLivesTheme.colors.archiveOutline,
                            focusedContainerColor = NineLivesTheme.colors.archiveVoidSurface,
                            unfocusedContainerColor = NineLivesTheme.colors.archiveVoidSurface,
                        ),
                    )
                },
            )
        },
    )
}

// ─── Stone Tabs Row ──────────────────────────────────────────────────────

@Composable
private fun StoneTabsRow(
    selectedTab: LibraryTab,
    onTabSelected: (LibraryTab) -> Unit,
    isLocalMode: Boolean,
    isUnlocked: Boolean,
    onNavigateToUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // The Archive tab is LOCAL-mode only (soft-delete is a LOCAL feature).
    val tabs = LibraryTab.entries.filter { it != LibraryTab.Archive || isLocalMode }
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        tabs.forEach { tab ->
            val isSelected = tab == selectedTab
            // Browsing the Archive Shelf is an unlock feature. Note what is NOT
            // gated: automatic restoration still happens on rescan, because a
            // returning file is filesystem truth and with the shelf locked there
            // would otherwise be no free path to ever see that book again. And
            // permanent deletion via the cleanup sweep stays free, because gating
            // it would trap a free user's own data behind a paywall.
            val tabLocked = tab == LibraryTab.Archive && !isUnlocked
            GatedControl(
                locked = tabLocked,
                onLockedTap = onNavigateToUnlock,
                label = tab.label,
                modifier = Modifier.weight(1f),
            ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onTabSelected(tab) },
                shape = RoundedCornerShape(8.dp),
                color = if (isSelected) NineLivesTheme.colors.goldFilamentFaint else NineLivesTheme.colors.archiveVoidSurface,
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isSelected) NineLivesTheme.colors.goldFilament.copy(alpha = 0.6f) else NineLivesTheme.colors.archiveOutline,
                ),
            ) {
                Text(
                    text = tab.label,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isSelected) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextSecondary,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    fontSize = 11.sp,
                )
            }
            }
        }
    }
}

// ─── Filters / Sorting ───────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryFiltersRow(
    uiState: LibraryViewModel.UiState,
    isUnlocked: Boolean,
    onNavigateToUnlock: () -> Unit,
    onViewModeChanged: (ViewMode) -> Unit,
    onSortModeChanged: (SortMode) -> Unit,
    onHideFinishedChanged: (Boolean) -> Unit,
    onShowDownloadedOnlyChanged: (Boolean) -> Unit,
    onResetFilters: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var sortExpanded by remember { mutableStateOf(false) }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(vertical = 0.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Row 1: View mode chips + sort dropdown, horizontally scrollable
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = uiState.viewMode == ViewMode.ALL,
                    onClick = { onViewModeChanged(ViewMode.ALL) },
                    label = { Text("All") },
                )
                GatedControl(
                    locked = !FreeTier.allowsViewMode(ViewMode.SERIES, isUnlocked),
                    onLockedTap = onNavigateToUnlock,
                    label = "Series grouping",
                ) {
                    FilterChip(
                        selected = uiState.viewMode == ViewMode.SERIES,
                        onClick = { onViewModeChanged(ViewMode.SERIES) },
                        label = { Text("Series") },
                    )
                }
                GatedControl(
                    locked = !FreeTier.allowsViewMode(ViewMode.AUTHOR, isUnlocked),
                    onLockedTap = onNavigateToUnlock,
                    label = "Author grouping",
                ) {
                    FilterChip(
                        selected = uiState.viewMode == ViewMode.AUTHOR,
                        onClick = { onViewModeChanged(ViewMode.AUTHOR) },
                        label = { Text("Author") },
                    )
                }
                GatedControl(
                    locked = !FreeTier.allowsViewMode(ViewMode.GENRE, isUnlocked),
                    onLockedTap = onNavigateToUnlock,
                    label = "Genre grouping",
                ) {
                    FilterChip(
                        selected = uiState.viewMode == ViewMode.GENRE,
                        onClick = { onViewModeChanged(ViewMode.GENRE) },
                        label = { Text("Genre") },
                    )
                }

                Box {
                    AssistChip(
                        onClick = { sortExpanded = true },
                        label = {
                            Text(uiState.sortMode.label())
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Outlined.Sort,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                    )

                    DropdownMenu(
                        expanded = sortExpanded,
                        onDismissRequest = { sortExpanded = false },
                        containerColor = NineLivesTheme.colors.archiveVoidSurface,
                        // Eleven entries make an uncapped menu taller than every
                        // Material3 placement candidate. The provider then falls back
                        // to "above the anchor", computes a negative y, and Compose
                        // clamps it to the top of the window (issue #65). Capping the
                        // height lets a candidate fit, and the menu scrolls instead.
                        modifier = Modifier.heightIn(max = 360.dp),
                    ) {
                        SortMode.entries.forEach { mode ->
                            val sortLocked = !FreeTier.allowsSort(mode, isUnlocked)
                            if (sortLocked) {
                                // Greyed in place, never removed. A shorter menu
                                // reads as an app that cannot sort by author,
                                // rather than as a choice not yet bought.
                                GatedControl(
                                    locked = true,
                                    onLockedTap = {
                                        sortExpanded = false
                                        onNavigateToUnlock()
                                    },
                                    label = mode.name.lowercase().replace('_', ' '),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = mode.name
                                                    .lowercase()
                                                    .replace('_', ' ')
                                                    .replaceFirstChar { it.uppercase() },
                                                color = NineLivesTheme.colors.archiveTextPrimary,
                                            )
                                        },
                                        onClick = {},
                                    )
                                }
                                return@forEach
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = mode.name
                                            .lowercase()
                                            .replace('_', ' ')
                                            .replaceFirstChar { it.uppercase() },
                                        color = if (mode == uiState.sortMode) NineLivesTheme.colors.goldFilament else NineLivesTheme.colors.archiveTextPrimary,
                                        fontWeight = if (mode == uiState.sortMode) FontWeight.Bold else FontWeight.Normal,
                                    )
                                },
                                onClick = {
                                    onSortModeChanged(mode)
                                    sortExpanded = false
                                },
                            )
                        }
                    }
                }
            }

            // Row 2: Toggle chips + Reset, horizontally scrollable
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = uiState.hideFinished,
                    onClick = { onHideFinishedChanged(!uiState.hideFinished) },
                    label = { Text("Hide finished") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.VisibilityOff,
                            contentDescription = null,
                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                        )
                    },
                )

                FilterChip(
                    selected = uiState.showDownloadedOnly,
                    onClick = { onShowDownloadedOnlyChanged(!uiState.showDownloadedOnly) },
                    label = { Text("Downloaded") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.DownloadDone,
                            contentDescription = null,
                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                        )
                    },
                )

                AssistChip(
                    onClick = onResetFilters,
                    label = { Text("Reset") },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
            }
        }
    }
}

// ─── Group Header Row ────────────────────────────────────────────────────

/** What TalkBack says a group header is: open or closed. */
internal fun groupHeaderStateDescription(isExpanded: Boolean): String =
    if (isExpanded) "Expanded" else "Collapsed"

/** What TalkBack says a tap on a group header does. */
internal fun groupHeaderClickLabel(isExpanded: Boolean): String =
    if (isExpanded) "Collapse group" else "Expand group"

@Composable
internal fun GroupHeaderRow(
    title: String,
    count: Int,
    isExpanded: Boolean,
    onClick: () -> Unit,
) {
    // A heading, so TalkBack can jump group to group, that says whether it is
    // open and what a tap does. Thousands of groups were otherwise one long
    // run of unlabeled buttons.
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                heading()
                stateDescription = groupHeaderStateDescription(isExpanded)
            }
            .clickable(
                onClickLabel = groupHeaderClickLabel(isExpanded),
                role = Role.Button,
                onClick = onClick,
            ),
        shape = RoundedCornerShape(10.dp),
        color = NineLivesTheme.colors.archiveVoidElevated,
        border = BorderStroke(1.dp, NineLivesTheme.colors.archiveOutline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (isExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = null,
                tint = NineLivesTheme.colors.goldFilament,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = "$title • $count",
                style = MaterialTheme.typography.titleSmall,
                color = NineLivesTheme.colors.archiveTextPrimary,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

// ─── Archive Book List Item ──────────────────────────────────────────────

/**
 * What TalkBack reads for a Library row, as one sentence: the title once, then
 * the author, whether it is archived, how far along it is in words, and whether
 * it is on the device. The row's pieces (cover, ring, dots, percent text) are
 * hidden from TalkBack so none of them repeat it.
 */
internal fun bookRowDescription(book: AudioBook, zone: ZoneId = ZoneId.systemDefault()): String = buildList {
    add(book.title)
    if (book.author.isNotBlank()) add("by ${book.author}")
    if (book.isArchived) {
        add("archived")
        book.archivedAt?.let { add(archivedLabel(it, zone).replaceFirstChar { c -> c.lowercase() }) }
    }
    if (book.isFinished) {
        add("finished")
    } else if (book.hasProgress) {
        add("${book.progressPercent.toInt()} percent listened")
        if (book.chapters.isNotEmpty()) {
            val chapterIdx = book.getCurrentChapterIndex()
            if (chapterIdx >= 0) add("chapter ${chapterIdx + 1} of ${book.chapters.size}")
        }
    }
    if (book.isDownloaded) add("downloaded")
}.joinToString(", ")

@Composable
private fun ArchiveBookListItem(
    book: AudioBook,
    index: Int,
    whisperEpoch: Int = 0,
    onClick: () -> Unit,
) {
    val progress = (book.progressPercent / 100.0).toFloat().coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = tween(durationMillis = 800),
        label = "lib_progress_$index",
    )

    val showWhisper = remember(book.id, whisperEpoch) {
        BookWhisperCatalog.shouldShowWhisper(book.id, whisperEpoch)
    }
    val whisper = remember(book.id, book.currentTime, book.isFinished, whisperEpoch) {
        if (showWhisper) BookWhisperCatalog.getWhisper(book, whisperEpoch) else null
    }

    val description = remember(book) { bookRowDescription(book) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = description
                onClickAction { onClick(); true }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .alpha(if (book.isArchived) 0.6f else 1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Cover art with progress ring
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(4.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .padding(3.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(NineLivesTheme.colors.archiveVoidBase),
                ) {
                    BookCoverImage(
                        coverUrl = book.effectiveCoverPath,
                        // The row's description already names the book.
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        title = book.title,
                        bookId = book.id,
                        thumbnailWidthPx = THUMBNAIL_COVER_WIDTH_PX,
                    )
                }

                FluorescentSquareProgress(
                    progress = animatedProgress,
                    modifier = Modifier.matchParentSize(),
                    cornerRadius = 4.dp,
                    padding = 3.dp,
                    strokeScale = 0.6f,
                )

                CornerSigils(
                    downloaded = book.isDownloaded,
                    bookmarked = false,
                    modifier = Modifier.matchParentSize(),
                )
            }

            // Book info
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = book.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = NineLivesTheme.colors.archiveTextPrimary,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 18.sp,
                )

                Text(
                    text = book.author,
                    style = MaterialTheme.typography.bodySmall,
                    color = NineLivesTheme.colors.archiveTextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 12.sp,
                )

                if (book.isArchived) {
                    Surface(
                        color = NineLivesTheme.colors.archiveVoidSurface,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, NineLivesTheme.colors.archiveOutline),
                    ) {
                        Text(
                            text = book.archivedAt?.let { archivedLabel(it) } ?: "Archived",
                            style = MaterialTheme.typography.labelSmall,
                            color = NineLivesTheme.colors.archiveTextSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (whisper != null) {
                    Text(
                        text = whisper,
                        style = MaterialTheme.typography.labelSmall,
                        color = NineLivesTheme.colors.archiveTextMuted.copy(alpha = 0.6f),
                        fontWeight = FontWeight.Light,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 10.sp,
                    )
                }

                if (book.hasProgress) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${book.progressPercent.toInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = NineLivesTheme.colors.goldFilament,
                            fontWeight = FontWeight.Medium,
                            fontSize = 11.sp,
                        )
                        if (book.chapters.isNotEmpty()) {
                            val chapterIdx = book.getCurrentChapterIndex()
                            if (chapterIdx >= 0) {
                                Text(
                                    text = "Ch ${chapterIdx + 1}/${book.chapters.size}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = NineLivesTheme.colors.archiveTextMuted,
                                    fontSize = 10.sp,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Thin separator between items
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 92.dp, end = 16.dp)
                .height(0.5.dp)
                .background(NineLivesTheme.colors.archiveOutline.copy(alpha = 0.5f)),
        )
    }
}

// ─── Archive Book Tile (kept for reference/future use) ───────────────────

@Composable
private fun ArchiveBookTile(
    book: AudioBook,
    index: Int,
    onClick: () -> Unit,
) {
    val progress = (book.progressPercent / 100.0).toFloat().coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = tween(durationMillis = 800),
        label = "lib_progress_$index",
    )

    // Deterministic misalignment: tile at index 3 gets offset
    val misalignOffset = if (index == 3) IntOffset(2, -3) else IntOffset.Zero

    Column(
        modifier = Modifier
            .offset { misalignOffset }
            .clickable(onClick = onClick),
    ) {
        // Cover art box
        Box(
            modifier = Modifier
                .aspectRatio(1f)
                .clip(RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            // Cover image
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .padding(6.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(NineLivesTheme.colors.archiveVoidElevated),
            ) {
                BookCoverImage(
                    coverUrl = book.effectiveCoverPath,
                    contentDescription = book.title,
                    modifier = Modifier.fillMaxSize(),
                    title = book.title,
                    bookId = book.id,
                )
            }

            // Containment frame
            ContainmentFrame(
                modifier = Modifier.matchParentSize(),
                inset = 2.dp,
                cornerRadius = 14.dp,
            )

            // Fluorescent square progress glow
            FluorescentSquareProgress(
                progress = animatedProgress,
                modifier = Modifier.matchParentSize(),
                cornerRadius = 14.dp,
                padding = 6.dp,
            )

            // Corner sigils
            CornerSigils(
                downloaded = book.isDownloaded,
                bookmarked = false,
                modifier = Modifier.matchParentSize(),
            )
        }

        // Title + Author below the tile
        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = book.title,
            style = MaterialTheme.typography.bodySmall,
            color = NineLivesTheme.colors.archiveTextPrimary,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 16.sp,
        )

        Text(
            text = book.author,
            style = MaterialTheme.typography.labelSmall,
            color = NineLivesTheme.colors.archiveTextMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontSize = 11.sp,
        )
    }
}

// ─── Loading State ────────────────────────────────────────────────────────

@Composable
private fun LoadingState() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            color = NineLivesTheme.colors.goldFilament,
            strokeWidth = 2.dp,
        )
    }
}

@Composable
private fun LibraryLoadFailedState(
    result: SyncResult,
    signInRefused: Boolean,
    onRetry: () -> Unit,
) {
    val message = if (signInRefused) SIGN_IN_REFUSED else when (result) {
        SyncResult.PARTIAL -> "The last sync was incomplete. Try again to load the full library."
        SyncResult.FAILED -> "The last sync failed. Check your connection and try again."
        SyncResult.SUCCESS -> "Try again to load your library."
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "Library could not be loaded",
            style = MaterialTheme.typography.titleMedium,
            color = NineLivesTheme.colors.archiveTextPrimary,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = NineLivesTheme.colors.archiveTextMuted,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onRetry) {
            Text("Retry")
        }
    }
}

@Composable
private fun SyncWarningBanner(
    result: SyncResult,
    signInRefused: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    showingSavedBooks: Boolean = true,
) {
    val message = syncWarningMessage(result, showingSavedBooks, signInRefused) ?: return
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = NineLivesTheme.colors.archiveVoidSurface,
        border = BorderStroke(1.dp, NineLivesTheme.colors.archiveOutline),
        shape = RoundedCornerShape(8.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = NineLivesTheme.colors.archiveTextSecondary,
            )
            TextButton(onClick = onRetry) {
                Text("Retry")
            }
        }
    }
}

/** A failed load or filter, with Retry and a way to dismiss it. */
@Composable
internal fun LibraryErrorBanner(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = NineLivesTheme.colors.archiveVoidSurface,
        border = BorderStroke(1.dp, NineLivesTheme.colors.archiveOutline),
        shape = RoundedCornerShape(8.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = NineLivesTheme.colors.archiveTextSecondary,
            )
            TextButton(onClick = onRetry) {
                Text("Retry")
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = "Dismiss",
                    tint = NineLivesTheme.colors.archiveTextMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

// ─── Empty State ──────────────────────────────────────────────────────────

@Composable
private fun EmptyState(uiState: LibraryViewModel.UiState) {
    val emptyFlavor = CopyEngine.getEmptyStateFlavor(
        CopyStyleGuide.EmptyStates.EMPTY_LIBRARY_RITUAL,
        CopyStyleGuide.EmptyStates.EMPTY_LIBRARY_UNHINGED,
    )
    val searchFlavor = CopyEngine.getEmptyStateFlavor(
        CopyStyleGuide.EmptyStates.EMPTY_SEARCH_RITUAL,
        CopyStyleGuide.EmptyStates.EMPTY_SEARCH_UNHINGED,
    )

    val (title, subtitle) = when {
        uiState.searchQuery.isNotBlank() ->
            CopyStyleGuide.Search.NO_RESULTS to (searchFlavor ?: "Nothing in the Archive matches \"${uiState.searchQuery}\".")
        isOfflineDownloadedOnlyEmpty(uiState) ->
            "Nothing Downloaded" to "Streamed books come back when the server does."
        uiState.connectionStatus == com.ninelivesaudio.app.service.ConnectivityMonitor.ConnectionStatus.OFFLINE ->
            "The Archive Is Sealed" to (CopyEngine.getEmptyStateFlavor(
                "Connection lost. Check your network.",
                CopyStyleGuide.Errors.CONNECTION_ERROR_UNHINGED,
            ) ?: "Connect to your AudioBookshelf server in Settings.")
        uiState.totalBookCount == 0 ->
            "The Archive Stands Empty" to (emptyFlavor ?: "No artifacts have been catalogued yet.")
        else ->
            "No Relics Match" to "Try adjusting your filters."
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.AutoStories,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = NineLivesTheme.colors.archiveTextMuted,
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = NineLivesTheme.colors.archiveTextPrimary,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = NineLivesTheme.colors.archiveTextMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
    }
}

private const val SIGN_IN_REFUSED = "Your sign in has expired. Sign in again in Settings."

/**
 * Whether a sync's recorded failure is the server refusing the sign-in, which
 * no retry or better connection fixes. A server moving to Audiobookshelf 3.0
 * does this once to every password sign-in made on 2.x with an older app.
 */
internal fun syncFailedOnSignIn(failure: String?): Boolean =
    failure != null && Regex("""\bHTTP 401\b""").containsMatchIn(failure)

/**
 * Banner copy for a degraded sync. The "showing saved books" half is only
 * true when the shelf below actually has books on it.
 */
internal fun syncWarningMessage(
    result: SyncResult,
    showingSavedBooks: Boolean,
    signInRefused: Boolean = false,
): String? {
    val lead = if (signInRefused && result != SyncResult.SUCCESS) SIGN_IN_REFUSED else when (result) {
        SyncResult.PARTIAL -> "Last sync was incomplete."
        SyncResult.FAILED -> "Last sync failed."
        SyncResult.SUCCESS -> return null
    }
    return if (showingSavedBooks) "$lead Showing saved books." else lead
}

/**
 * The server dropped, the shelf auto-switched to downloaded books, and there
 * are none. Saved streamed books exist but cannot play, so say that instead
 * of blaming a filter the user never touched. Only when no other filter is
 * narrowing the shelf, or downloads hidden by Hide Finished, a tab, a group
 * or a search would be reported as missing. The Downloaded tab is the same
 * filter, so it counts as unfiltered here.
 */
internal fun isOfflineDownloadedOnlyEmpty(uiState: LibraryViewModel.UiState): Boolean =
    uiState.showDownloadedOnly &&
        uiState.totalBookCount > 0 &&
        !uiState.hideFinished &&
        (uiState.selectedTab == LibraryTab.All || uiState.selectedTab == LibraryTab.Downloaded) &&
        uiState.selectedGroupFilter == null &&
        uiState.searchQuery.isBlank() &&
        uiState.connectionStatus != com.ninelivesaudio.app.service.ConnectivityMonitor.ConnectionStatus.CONNECTED &&
        uiState.connectionStatus != com.ninelivesaudio.app.service.ConnectivityMonitor.ConnectionStatus.SYNCING
