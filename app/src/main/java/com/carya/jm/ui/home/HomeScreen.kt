package com.carya.jm.ui.home

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.ui.category.POPULAR_TAG_COMBOS
import com.carya.jm.ui.components.BackToTopButton
import com.carya.jm.ui.components.ComicCard
import com.carya.jm.ui.components.LoadPreviousPageBanner
import com.carya.jm.ui.components.PageJumpDialog
import com.carya.jm.ui.components.PageJumpPill
import com.carya.jm.ui.components.PreloadCovers
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    onComicClick: (com.carya.jm.data.model.ComicItem) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = viewModel(),
    title: String = "YOMII",
    showFilters: Boolean = true,
    onBack: (() -> Unit)? = null,
    onSearchClick: (() -> Unit)? = null,
    searchMode: Boolean = false,
    initialSearchQuery: String = "",
    initialSearchMainTag: Int = 0,
    searchHistory: List<String> = emptyList(),
    onClearHistory: () -> Unit = {},
    onRemoveHistoryItem: (String) -> Unit = {},
    onSearchSubmit: (String) -> Unit = {},
) {
    val state by viewModel.state.collectAsState()
    val gridColumns by AppSettings.gridColumnsFlow.collectAsState()
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var searchFieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initialSearchQuery, TextRange(initialSearchQuery.length)))
    }
    var showPageJumpDialog by remember { mutableStateOf(false) }

    val headerCount = remember(showFilters, searchMode, state.hasSearched, state.category, state.isSearchQuery, state.startPage) {
        val prevBanner = if (state.startPage > 1) 1 else 0
        val base = when {
            searchMode && state.hasSearched -> 4
            searchMode -> 1
            showFilters -> if (state.category != "0" && !state.isSearchQuery) 5 else 4
            else -> 1
        }
        base + prevBanner
    }

    // Compute live visible page as the user scrolls up/down through loaded pages
    val visiblePage by remember(state.startPage, state.page, state.isMultiTag, headerCount) {
        derivedStateOf {
            if (state.page <= state.startPage) {
                state.startPage
            } else {
                val perPage = if (state.isMultiTag) 24 else 80
                val itemIdx = (gridState.firstVisibleItemIndex - headerCount).coerceAtLeast(0)
                (state.startPage + itemIdx / perPage).coerceIn(state.startPage, state.page)
            }
        }
    }

    // Remember last browsed page on main Home screen for 1-tap resume in Jump dialog
    val isMainHome = !searchMode && onBack == null && showFilters
    LaunchedEffect(visiblePage, isMainHome) {
        if (isMainHome && visiblePage > 1) {
            AppSettings.lastHomePage = visiblePage
        }
    }

    // Scroll cleanly to top once jumped page finishes loading
    LaunchedEffect(state.jumpVersion) {
        if (state.jumpVersion > 0) {
            gridState.scrollToItem(0)
        }
    }

    // Surface clamp/jump feedback toast if any
    LaunchedEffect(state.jumpNotice) {
        val notice = state.jumpNotice
        if (!notice.isNullOrBlank()) {
            Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
            viewModel.clearJumpNotice()
        }
    }

    // If navigated to SearchScreen from a clickable Tag or Author, trigger search immediately;
    // only fetch Weekly Must-Watch on the search landing screen (avoid wasted API call on direct tag search)
    LaunchedEffect(searchMode, initialSearchQuery, initialSearchMainTag) {
        if (searchMode) {
            if (initialSearchQuery.isNotBlank() && !state.hasSearched) {
                searchFieldValue = TextFieldValue(initialSearchQuery, TextRange(initialSearchQuery.length))
                viewModel.searchByKeyword(initialSearchQuery, mainTag = initialSearchMainTag)
                onSearchSubmit(initialSearchQuery.trim())
            } else if (initialSearchQuery.isBlank() && !state.hasSearched) {
                viewModel.loadWeeklyMustWatch()
            }
        }
    }

    val coverUrls = remember(state.items) { state.items.map { it.coverUrl } }
    PreloadCovers(
        gridState = gridState,
        coverUrls = coverUrls,
        headerCount = headerCount,
        columns = gridColumns,
    )

    val doSearch = {
        val kw = searchFieldValue.text
        viewModel.searchByKeyword(kw, mainTag = state.searchMainTag)
        if (kw.isNotBlank()) {
            onSearchSubmit(kw.trim())
        }
    }

    val canJumpPage = !searchMode || state.hasSearched

    val shouldLoadMore by remember(headerCount) {
        derivedStateOf {
            if (state.items.size < 8 || state.isLoading || state.isLoadingMore || !state.hasMore) {
                false
            } else {
                val layoutInfo = gridState.layoutInfo
                val lastVisibleIndex = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                val totalItems = layoutInfo.totalItemsCount
                totalItems > headerCount &&
                    lastVisibleIndex >= headerCount &&
                    lastVisibleIndex >= totalItems - 6
            }
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) {
            viewModel.loadMore()
        }
    }

    val showBackToTop by remember {
        derivedStateOf { gridState.firstVisibleItemIndex > 0 }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Pin SearchBarHeader OUTSIDE LazyVerticalGrid so Android text selection, copy, cut & paste handles work reliably
        if (searchMode) {
            SearchBarHeader(
                value = searchFieldValue,
                onValueChange = { searchFieldValue = it },
                onSearch = doSearch,
                onClear = { searchFieldValue = TextFieldValue("") },
                onPaste = {
                    val clip = clipboard.getText()?.text.orEmpty()
                    if (clip.isNotBlank()) {
                        val combined = if (searchFieldValue.text.isBlank()) {
                            clip.trim()
                        } else {
                            "${searchFieldValue.text.trimEnd()} ${clip.trim()}"
                        }
                        searchFieldValue = TextFieldValue(combined, TextRange(combined.length))
                    } else {
                        Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                    }
                },
                onBack = onBack,
                modifier = Modifier.padding(horizontal = if (gridColumns >= 3) 14.dp else 18.dp),
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(gridColumns),
                state = gridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    horizontal = if (gridColumns >= 3) 14.dp else 18.dp,
                    vertical = 8.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(if (gridColumns >= 3) 8.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(if (gridColumns >= 3) 12.dp else 14.dp),
            ) {
                // Header (non-search mode)
                if (!searchMode) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "home_header") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding(),
                        ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp, bottom = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (onBack != null) {
                                    IconButton(onClick = onBack) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = "返回",
                                            tint = MaterialTheme.colorScheme.onBackground,
                                        )
                                    }
                                }
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onBackground,
                                )
                            }
                            IconButton(
                                onClick = { viewModel.refresh() },
                                enabled = !state.isLoading,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "刷新",
                                    tint = MaterialTheme.colorScheme.onBackground,
                                )
                            }
                        }

                        // Sleek frosted search-bar pill on Home page
                        if (onSearchClick != null) {
                            Surface(
                                onClick = onSearchClick,
                                shape = RoundedCornerShape(24.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f),
                                border = BorderStroke(
                                    0.5.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Search,
                                        contentDescription = "搜索",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = "搜索漫画、作者、标签、车号或每周必看…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Search scope selector (站内综合 / 精确标签 / 作者 / 作品)
            if (searchMode) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(SEARCH_SCOPE_OPTIONS) { scopeOpt ->
                            val scopeInt = scopeOpt.key.toIntOrNull() ?: 0
                            FilterChip(
                                selected = state.searchMainTag == scopeInt,
                                onClick = { viewModel.setSearchMainTag(scopeInt) },
                                label = { Text(scopeOpt.label) },
                                shape = RoundedCornerShape(20.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.secondary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onSecondary,
                                ),
                            )
                        }
                    }
                }
            }

            // Search result sorting, date & primary-category chips (when searching)
            if (searchMode && state.hasSearched) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(SEARCH_SORT_OPTIONS) { opt ->
                            FilterChip(
                                selected = state.orderBy == opt.key,
                                onClick = { viewModel.setOrderBy(opt.key) },
                                label = { Text(opt.label) },
                                shape = RoundedCornerShape(20.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            )
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(TIME_FILTERS) { filter ->
                            FilterChip(
                                selected = state.time == filter.key,
                                onClick = { viewModel.setTime(filter.key) },
                                label = { Text(filter.label) },
                                shape = RoundedCornerShape(20.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            )
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(CATEGORY_FILTERS) { filter ->
                            FilterChip(
                                selected = state.category == filter.key,
                                onClick = { viewModel.setCategory(filter.key) },
                                label = { Text(filter.label) },
                                shape = RoundedCornerShape(20.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            )
                        }
                    }
                }
            }

            if (showFilters) {
                // Sort / Popularity filter chips
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(SORT_OPTIONS) { opt ->
                            FilterChip(
                                selected = state.orderBy == opt.key,
                                onClick = { viewModel.setOrderBy(opt.key) },
                                label = { Text(opt.label) },
                                shape = RoundedCornerShape(20.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            )
                        }
                    }
                }

                // Time / Date filter chips
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(TIME_FILTERS) { filter ->
                            FilterChip(
                                selected = state.time == filter.key,
                                onClick = { viewModel.setTime(filter.key) },
                                label = { Text(filter.label) },
                                shape = RoundedCornerShape(20.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            )
                        }
                    }
                }

                // Primary category filter chips
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(CATEGORY_FILTERS) { filter ->
                            FilterChip(
                                selected = state.category == filter.key,
                                onClick = { viewModel.setCategory(filter.key) },
                                label = { Text(filter.label) },
                                shape = RoundedCornerShape(20.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                            )
                        }
                    }
                }

                // Sub-category filter chips (when a primary category is active in filter mode)
                if (state.category != "0" && !state.isSearchQuery) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        LazyRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(SUB_CATEGORY_FILTERS) { sub ->
                                FilterChip(
                                    selected = state.subCategory == sub.key,
                                    onClick = { viewModel.setSubCategory(sub.key) },
                                    label = { Text(sub.label) },
                                    shape = RoundedCornerShape(20.dp),
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.secondary,
                                        selectedLabelColor = MaterialTheme.colorScheme.onSecondary,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            // --- Jump-to-page previous-page banner (when jumped to page > 1) ---
            if (state.startPage > 1 && !state.isLoading && state.items.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "prev_page_banner") {
                    LoadPreviousPageBanner(
                        startPage = state.startPage,
                        isLoadingPrev = state.isLoadingPrev,
                        onLoadPrev = { viewModel.loadPreviousPage() },
                        onJumpFirst = {
                            viewModel.jumpToPage(1)
                            scope.launch { gridState.scrollToItem(0) }
                        },
                    )
                }
            }

            // --- Initial loading state ---
            if (state.isLoading && state.items.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(32.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }

            // --- Error state ---
            if (state.error != null && state.items.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = state.error!!,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { viewModel.loadComics(state.startPage, bypassCache = true) }) {
                                Text("重试")
                            }
                            if (state.startPage > 1) {
                                OutlinedButton(onClick = { viewModel.jumpToPage(1) }) {
                                    Text("回到第 1 页")
                                }
                            }
                        }
                    }
                }
            }

            // --- Empty jumped page recovery (non-search mode or search mode on page > 1) ---
            if (!state.isLoading && state.items.isEmpty() && state.error == null && state.startPage > 1 && (!searchMode || state.hasSearched)) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = "第 ${state.startPage} 页没有更多内容",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = { viewModel.jumpToPage(1) }) {
                                Text("回到第 1 页")
                            }
                            OutlinedButton(onClick = { showPageJumpDialog = true }) {
                                Text("重新跳转")
                            }
                        }
                    }
                }
            }

            // --- Search landing state: Search History + Must-Watch of the Week ---
            if (searchMode && !state.isLoading && state.items.isEmpty() && state.error == null && state.startPage == 1) {
                if (state.hasSearched) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "没有找到相关漫画",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                } else {
                    // 1. Search History
                    if (searchHistory.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp, bottom = 8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "搜索历史",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "清除",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.clickable { onClearHistory() },
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    searchHistory.forEach { keyword ->
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(16.dp))
                                                .combinedClickable(
                                                    onClick = {
                                                        searchFieldValue = TextFieldValue(keyword, TextRange(keyword.length))
                                                        viewModel.searchByKeyword(keyword, mainTag = state.searchMainTag)
                                                        onSearchSubmit(keyword)
                                                    },
                                                    onLongClick = {
                                                        clipboard.setText(AnnotatedString(keyword))
                                                        Toast.makeText(context, "已复制：$keyword", Toast.LENGTH_SHORT).show()
                                                    },
                                                ),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    text = keyword,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                )
                                                Spacer(modifier = Modifier.width(6.dp))
                                                Icon(
                                                    imageVector = Icons.Default.Close,
                                                    contentDescription = "删除历史记录",
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier
                                                        .size(15.dp)
                                                        .clickable { onRemoveHistoryItem(keyword) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 1.5 Curated Multi-Tag Combinations (精选多标签组合)
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp, bottom = 6.dp),
                        ) {
                            Text(
                                text = "精选多标签组合（精准交集 / 排除）",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                POPULAR_TAG_COMBOS.forEach { combo ->
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(16.dp))
                                            .combinedClickable(
                                                onClick = {
                                                    searchFieldValue = TextFieldValue(combo.query, TextRange(combo.query.length))
                                                    viewModel.searchByKeyword(combo.query, mainTag = 3)
                                                    onSearchSubmit(combo.query)
                                                },
                                                onLongClick = {
                                                    clipboard.setText(AnnotatedString(combo.query))
                                                    Toast.makeText(context, "已复制标签组合：${combo.query}", Toast.LENGTH_SHORT).show()
                                                },
                                            ),
                                    ) {
                                        Text(
                                            text = combo.label,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 2. Must-Watch of the Week (每周必看)
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp, bottom = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.LocalFireDepartment,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "每周必看",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onBackground,
                                )
                                if (state.weeklyTitle.isNotBlank() && state.weeklyTitle != "每周必看") {
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = state.weeklyTitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            IconButton(
                                onClick = { viewModel.loadWeeklyMustWatch(force = true) },
                                enabled = !state.isWeeklyLoading,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "刷新每周必看",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }

                    if (state.isWeeklyLoading && state.weeklyItems.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(140.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(26.dp),
                                    strokeWidth = 2.dp,
                                )
                            }
                        }
                    } else if (state.weeklyItems.isNotEmpty()) {
                        items(
                            items = state.weeklyItems,
                            key = { "weekly_${it.id}" },
                        ) { item ->
                            ComicCard(
                                title = item.title,
                                author = item.author,
                                coverUrl = item.coverUrl,
                                onClick = { onComicClick(item) },
                                columns = gridColumns,
                            )
                        }
                    }
                }
            }

            // --- Comic cards ---
            items(
                items = state.items,
                key = { it.id },
            ) { item ->
                ComicCard(
                    title = item.title,
                    author = item.author,
                    coverUrl = item.coverUrl,
                    onClick = { onComicClick(item) },
                    columns = gridColumns,
                )
            }

            // --- Footer: loading more indicator ---
            if (state.isLoadingMore) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }

            // --- Footer: no more content ---
            if (!state.hasMore && state.items.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = "没有更多了",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (canJumpPage) {
                    PageJumpPill(
                        startPage = state.startPage,
                        currentPage = state.page,
                        visiblePage = visiblePage,
                        isLoading = state.isLoading,
                        onClick = { showPageJumpDialog = true },
                    )
                }
                BackToTopButton(
                    visible = showBackToTop,
                    onClick = {
                        scope.launch { gridState.animateScrollToItem(0) }
                    },
                )
            }
        }
    }

    if (showPageJumpDialog) {
        PageJumpDialog(
            startPage = state.startPage,
            currentPage = state.page,
            visiblePage = visiblePage,
            estimatedTotalPages = state.estimatedTotalPages,
            lastSavedPage = if (isMainHome) AppSettings.lastHomePage else 0,
            onJump = { target ->
                viewModel.jumpToPage(target)
            },
            onDismiss = { showPageJumpDialog = false },
        )
    }
}

@Composable
private fun SearchBarHeader(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    onSearch: () -> Unit,
    onClear: () -> Unit,
    onPaste: () -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .weight(1f)
                .padding(end = 4.dp),
            placeholder = {
                Text(
                    text = "多标签用空格或+分隔，-排除（如 纯爱 全彩 -NTR）",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (value.text.isNotEmpty()) {
                        IconButton(onClick = onClear) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "清除",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else {
                        IconButton(onClick = onPaste) {
                            Icon(
                                imageVector = Icons.Filled.ContentPaste,
                                contentDescription = "粘贴",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    IconButton(onClick = onSearch) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "搜索",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
            ),
        )
    }
}
