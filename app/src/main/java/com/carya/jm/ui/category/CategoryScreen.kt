package com.carya.jm.ui.category

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.material.icons.filled.Casino
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Label
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import com.carya.jm.data.model.ComicItem
import com.carya.jm.data.model.parseComicItems
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.ui.components.BackToTopButton
import com.carya.jm.ui.components.ComicCard
import com.carya.jm.ui.components.ComicRowItem
import com.carya.jm.ui.components.LoadPreviousPageBanner
import com.carya.jm.ui.components.PageJumpDialog
import com.carya.jm.ui.components.PageJumpPill
import com.carya.jm.ui.components.PreloadCovers
import com.carya.jm.ui.home.CATEGORY_FILTERS
import com.carya.jm.ui.home.ComicQuery
import com.carya.jm.ui.home.HomeViewModel
import com.carya.jm.ui.home.SORT_OPTIONS
import com.carya.jm.ui.home.SUB_CATEGORY_FILTERS
import com.carya.jm.ui.home.TIME_FILTERS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 分类浏览页：
 * 完整支持分类内实时搜索、排序（人气排行/最新/最多喜欢/最多图片）、
 * 日期筛选（全部/今日/本周/本月）、主分类/子分类切换、全部标签专题入口以及随机推荐。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun CategoryScreen(
    onCategoryClick: (label: String) -> Unit,
    onComicClick: (ComicItem) -> Unit = {},
    onTagComboSearch: ((query: String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val vm: HomeViewModel = viewModel(
        key = "category_browser_main",
        factory = HomeViewModel.factory(
            query = ComicQuery(kind = "filter", category = "0", orderBy = "mv", time = "a"),
            initialLoad = true,
            useCache = false,
        ),
    )
    val state by vm.state.collectAsState()
    val gridColumns by AppSettings.gridColumnsFlow.collectAsState()
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var searchFieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var showTagsSheet by remember { mutableStateOf(false) }
    var showRandomSheet by remember { mutableStateOf(false) }
    var showPageJumpDialog by remember { mutableStateOf(false) }
    var randomItems by remember { mutableStateOf<List<ComicItem>>(emptyList()) }
    var randomLoading by remember { mutableStateOf(false) }
    var randomError by remember { mutableStateOf<String?>(null) }

    val headerCount = remember(state.category, state.isSearchQuery, state.startPage) {
        val prevBanner = if (state.startPage > 1) 1 else 0
        (if (state.category != "0" && !state.isSearchQuery) 5 else 4) + prevBanner
    }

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

    LaunchedEffect(visiblePage) {
        if (visiblePage > 1) {
            AppSettings.lastCategoryPage = visiblePage
        }
    }

    LaunchedEffect(state.jumpVersion) {
        if (state.jumpVersion > 0) {
            gridState.scrollToItem(0)
        }
    }

    LaunchedEffect(state.jumpNotice) {
        val notice = state.jumpNotice
        if (!notice.isNullOrBlank()) {
            Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
            vm.clearJumpNotice()
        }
    }

    fun fetchRandom() {
        if (randomLoading) return
        randomLoading = true
        randomError = null
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    PythonService().getRandomComics(10)
                }
                if (res.optBoolean("ok", false)) {
                    randomItems = parseComicItems(res).distinctBy { it.id }
                } else {
                    randomError = res.optString("error", "获取随机推荐失败")
                }
            } catch (e: Exception) {
                randomError = e.message ?: "网络错误"
            } finally {
                randomLoading = false
            }
        }
    }

    val doInlineSearch = {
        val kw = searchFieldValue.text.trim()
        if (kw.isNotEmpty()) {
            AppSettings.addSearchHistory(kw)
            vm.searchByKeyword(kw, mainTag = 0)
        } else {
            vm.clearInlineSearch()
        }
    }

    val coverUrls = remember(state.items) { state.items.map { it.coverUrl } }
    PreloadCovers(
        gridState = gridState,
        coverUrls = coverUrls,
        headerCount = headerCount,
        columns = gridColumns,
    )

    val shouldLoadMore by remember(headerCount) {
        derivedStateOf {
            if (state.items.size < 8 || state.isLoading || state.isLoadingMore || !state.hasMore) {
                false
            } else {
                val layoutInfo = gridState.layoutInfo
                val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                val totalItems = layoutInfo.totalItemsCount
                totalItems > headerCount &&
                    lastVisible >= headerCount &&
                    lastVisible >= totalItems - 6
            }
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) vm.loadMore()
    }

    val showBackToTop by remember {
        derivedStateOf { gridState.firstVisibleItemIndex > 2 }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        val horizontalPad = if (gridColumns >= 3) 14.dp else 18.dp
        // 1. Header + Inline Search Bar pinned OUTSIDE LazyVerticalGrid so text selection/copy/paste works natively
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = horizontalPad, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "分类",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        onClick = { showTagsSheet = true },
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Label,
                                contentDescription = "全部标签",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "全部标签",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Surface(
                        onClick = {
                            showRandomSheet = true
                            if (randomItems.isEmpty()) fetchRandom()
                        },
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Casino,
                                contentDescription = "随机推荐",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "随机",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    IconButton(
                        onClick = { vm.refresh() },
                        enabled = !state.isLoading,
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "刷新",
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            OutlinedTextField(
                value = searchFieldValue,
                onValueChange = { searchFieldValue = it },
                modifier = Modifier.fillMaxWidth(),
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
                keyboardActions = KeyboardActions(onSearch = { doInlineSearch() }),
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (searchFieldValue.text.isNotEmpty() || state.isSearchQuery) {
                            IconButton(onClick = {
                                searchFieldValue = TextFieldValue("")
                                vm.clearInlineSearch()
                            }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "清除搜索",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else {
                            IconButton(onClick = {
                                val clip = clipboard.getText()?.text.orEmpty()
                                if (clip.isNotBlank()) {
                                    val t = clip.trim()
                                    searchFieldValue = TextFieldValue(t, TextRange(t.length))
                                } else {
                                    Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                                }
                            }) {
                                Icon(
                                    imageVector = Icons.Filled.ContentPaste,
                                    contentDescription = "粘贴",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        IconButton(onClick = { doInlineSearch() }) {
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
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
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
                    horizontal = horizontalPad,
                    vertical = 6.dp,
                ),
                horizontalArrangement = Arrangement.spacedBy(if (gridColumns >= 3) 8.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(if (gridColumns >= 3) 12.dp else 14.dp),
            ) {

            // 3. Primary Category chips (主分类)
            item(span = { GridItemSpan(maxLineSpan) }, key = "cat_primary_row") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(CATEGORY_FILTERS, key = { "cat_${it.key}" }) { filter ->
                        FilterChip(
                            selected = state.category == filter.key,
                            onClick = { vm.setCategory(filter.key) },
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

            // 3.5 Popular Multi-Tag Combinations (精选多标签组合 — 1-tap accurate AND/NOT search!)
            item(span = { GridItemSpan(maxLineSpan) }, key = "cat_combo_row") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(POPULAR_TAG_COMBOS, key = { "combo_${it.label}" }) { combo ->
                        val isSelected = state.isSearchQuery && state.activeKeyword == combo.query
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                            },
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .combinedClickable(
                                    onClick = {
                                        if (onTagComboSearch != null) {
                                            onTagComboSearch(combo.query)
                                        } else {
                                            searchFieldValue = TextFieldValue(combo.query, TextRange(combo.query.length))
                                            vm.searchByKeyword(combo.query, mainTag = 3)
                                        }
                                    },
                                    onLongClick = {
                                        clipboard.setText(AnnotatedString(combo.query))
                                        Toast.makeText(context, "已复制标签组合：${combo.query}", Toast.LENGTH_SHORT).show()
                                    },
                                ),
                        ) {
                            Text(
                                text = combo.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                },
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }

            // 4. Sub-Category chips (子分类 — shown when a primary category is selected in browse mode)
            if (state.category != "0" && !state.isSearchQuery) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "cat_sub_row") {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(SUB_CATEGORY_FILTERS, key = { "sub_${it.key}" }) { sub ->
                            FilterChip(
                                selected = state.subCategory == sub.key,
                                onClick = { vm.setSubCategory(sub.key) },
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

            // 5. Sort & Popularity chips (排序与人气排行)
            item(span = { GridItemSpan(maxLineSpan) }, key = "cat_sort_row") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(SORT_OPTIONS, key = { "sort_${it.key}" }) { opt ->
                        FilterChip(
                            selected = state.orderBy == opt.key,
                            onClick = { vm.setOrderBy(opt.key) },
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

            // 6. Date / Time filter chips (日期筛选)
            item(span = { GridItemSpan(maxLineSpan) }, key = "cat_time_row") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(TIME_FILTERS, key = { "time_${it.key}" }) { filter ->
                        FilterChip(
                            selected = state.time == filter.key,
                            onClick = { vm.setTime(filter.key) },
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

            // Previous page banner when user jumped to page > 1
            if (state.startPage > 1 && !state.isLoading && state.items.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "cat_prev_page") {
                    LoadPreviousPageBanner(
                        startPage = state.startPage,
                        isLoadingPrev = state.isLoadingPrev,
                        onLoadPrev = { vm.loadPreviousPage() },
                        onJumpFirst = {
                            vm.jumpToPage(1)
                            scope.launch { gridState.scrollToItem(0) }
                        },
                    )
                }
            }

            // Loading / Error / Empty / Comic Grid
            if (state.isLoading && state.items.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(32.dp),
                            strokeWidth = 2.dp,
                        )
                    }
                }
            } else if (state.error != null && state.items.isEmpty()) {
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
                            Button(onClick = { vm.loadComics(state.startPage, bypassCache = true) }) {
                                Text("重试")
                            }
                            if (state.startPage > 1) {
                                OutlinedButton(onClick = { vm.jumpToPage(1) }) {
                                    Text("回到第 1 页")
                                }
                            }
                        }
                    }
                }
            } else if (!state.isLoading && state.items.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = if (state.startPage > 1) {
                                "第 ${state.startPage} 页没有更多内容"
                            } else {
                                "该筛选条件下暂无漫画，请尝试调整分类或日期筛选"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        if (state.startPage > 1) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(onClick = { vm.jumpToPage(1) }) {
                                    Text("回到第 1 页")
                                }
                                OutlinedButton(onClick = { showPageJumpDialog = true }) {
                                    Text("重新跳转")
                                }
                            }
                        }
                    }
                }
            } else {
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

                if (state.isLoadingMore) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(26.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                }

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
        }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                PageJumpPill(
                    startPage = state.startPage,
                    currentPage = state.page,
                    visiblePage = visiblePage,
                    isLoading = state.isLoading,
                    onClick = { showPageJumpDialog = true },
                )
                BackToTopButton(
                    visible = showBackToTop,
                    onClick = { scope.launch { gridState.animateScrollToItem(0) } },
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
            lastSavedPage = AppSettings.lastCategoryPage,
            onJump = { target ->
                vm.jumpToPage(target)
            },
            onDismiss = { showPageJumpDialog = false },
        )
    }

    // All curated tags, multi-tag combo builder & ranking shortcuts sheet
    if (showTagsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        var multiSelectMode by remember { mutableStateOf(false) }
        var pickedTags by remember { mutableStateOf<List<String>>(emptyList()) }

        ModalBottomSheet(
            onDismissRequest = { showTagsSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = 20.dp,
                        end = 20.dp,
                        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp,
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (multiSelectMode) "多标签精准组合" else "全部标签与排行专题",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    FilterChip(
                        selected = multiSelectMode,
                        onClick = {
                            multiSelectMode = !multiSelectMode
                            if (!multiSelectMode) pickedTags = emptyList()
                        },
                        label = { Text(if (multiSelectMode) "退出多选" else "多标签组合") },
                        shape = RoundedCornerShape(16.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primary,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    )
                }

                if (multiSelectMode) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (pickedTags.isEmpty()) {
                            "点击下方任意 2~4 个标签，自动执行精确交集搜索"
                        } else {
                            "已选：${pickedTags.joinToString(" + ")}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (multiSelectMode && pickedTags.isNotEmpty()) 430.dp else 490.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(CATEGORY_GROUPS, key = { it.title }) { group ->
                        // In multi-select mode, show only single-tag search groups (skip rankings/pre-built combos)
                        val visibleEntries = if (multiSelectMode) {
                            group.entries.filter { it.kind == "search" && !it.query.contains("+") && !it.query.contains("-") }
                        } else {
                            group.entries
                        }
                        if (visibleEntries.isEmpty()) return@items

                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = group.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                visibleEntries.forEach { entry ->
                                    val isPicked = multiSelectMode && entry.query in pickedTags
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = if (isPicked) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHigh
                                        },
                                        border = BorderStroke(
                                            0.5.dp,
                                            if (isPicked) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.outlineVariant,
                                        ),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(16.dp))
                                            .combinedClickable(
                                                onClick = {
                                                    if (multiSelectMode) {
                                                        pickedTags = if (isPicked) {
                                                            pickedTags - entry.query
                                                        } else if (pickedTags.size < 4) {
                                                            pickedTags + entry.query
                                                        } else {
                                                            pickedTags
                                                        }
                                                    } else {
                                                        showTagsSheet = false
                                                        if (entry.kind == "search" && (entry.query.contains("+") || entry.query.contains("-")) && onTagComboSearch != null) {
                                                            onTagComboSearch(entry.query)
                                                        } else {
                                                            onCategoryClick(entry.label)
                                                        }
                                                    }
                                                },
                                                onLongClick = {
                                                    val copyVal = entry.query.ifBlank { entry.label }
                                                    clipboard.setText(AnnotatedString(copyVal))
                                                    Toast.makeText(context, "已复制标签：$copyVal", Toast.LENGTH_SHORT).show()
                                                },
                                            ),
                                    ) {
                                        Text(
                                            text = entry.label,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (isPicked) {
                                                MaterialTheme.colorScheme.onPrimary
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (multiSelectMode && pickedTags.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            val combined = pickedTags.joinToString(" + ")
                            showTagsSheet = false
                            if (onTagComboSearch != null) {
                                onTagComboSearch(combined)
                            } else {
                                searchFieldValue = TextFieldValue(combined, TextRange(combined.length))
                                vm.searchByKeyword(combined, mainTag = 3)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("精准搜索 (${pickedTags.joinToString(" + ")})")
                    }
                }
            }
        }
    }

    // Random Comic discovery sheet
    if (showRandomSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        LaunchedEffect(Unit) {
            if (randomItems.isEmpty() && !randomLoading) fetchRandom()
        }
        ModalBottomSheet(
            onDismissRequest = { showRandomSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "随机推荐",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    TextButton(
                        onClick = { fetchRandom() },
                        enabled = !randomLoading,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("换一批")
                    }
                }

                when {
                    randomLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(28.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }

                    randomError != null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = randomError!!,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(420.dp),
                        ) {
                            items(randomItems, key = { it.id }) { item ->
                                ComicRowItem(
                                    title = item.title,
                                    author = item.author,
                                    coverUrl = item.coverUrl,
                                    onClick = {
                                        showRandomSheet = false
                                        onComicClick(item)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
