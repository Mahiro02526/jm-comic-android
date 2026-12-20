package com.carya.jm.ui.category

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CategoryScreen(
    onCategoryClick: (label: String) -> Unit,
    onComicClick: (ComicItem) -> Unit = {},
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

    var searchInput by rememberSaveable { mutableStateOf("") }
    var showTagsSheet by remember { mutableStateOf(false) }
    var showRandomSheet by remember { mutableStateOf(false) }
    var randomItems by remember { mutableStateOf<List<ComicItem>>(emptyList()) }
    var randomLoading by remember { mutableStateOf(false) }
    var randomError by remember { mutableStateOf<String?>(null) }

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
        val kw = searchInput.trim()
        if (kw.isNotEmpty()) {
            AppSettings.addSearchHistory(kw)
            vm.searchByKeyword(kw, mainTag = 0)
        } else {
            vm.clearInlineSearch()
        }
    }

    val headerCount = remember(state.category, state.isSearchQuery) {
        if (state.category != "0" && !state.isSearchQuery) 6 else 5
    }
    val coverUrls = remember(state.items) { state.items.map { it.coverUrl } }
    PreloadCovers(
        gridState = gridState,
        coverUrls = coverUrls,
        headerCount = headerCount,
        columns = gridColumns,
    )

    val shouldLoadMore by remember {
        derivedStateOf {
            if (state.items.isEmpty() || state.isLoading || state.isLoadingMore || !state.hasMore) {
                false
            } else {
                val layoutInfo = gridState.layoutInfo
                val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= layoutInfo.totalItemsCount - 8
            }
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) vm.loadMore()
    }

    val showBackToTop by remember {
        derivedStateOf { gridState.firstVisibleItemIndex > 2 }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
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
            // 1. Header with All-Tags sheet, Random Dice, and Refresh
            item(span = { GridItemSpan(maxLineSpan) }, key = "cat_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(top = 8.dp, bottom = 4.dp),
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
            }

            // 2. Inline Search Bar (works seamlessly with category, sorting & date filters!)
            item(span = { GridItemSpan(maxLineSpan) }, key = "cat_search_bar") {
                OutlinedTextField(
                    value = searchInput,
                    onValueChange = { searchInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(
                            text = "在分类中搜索关键词 / 作者 / 标签 / 车号…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { doInlineSearch() }),
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (searchInput.isNotEmpty() || state.isSearchQuery) {
                                IconButton(onClick = {
                                    searchInput = ""
                                    vm.clearInlineSearch()
                                }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "清除搜索",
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
                        Button(onClick = { vm.loadComics() }) {
                            Text("重试")
                        }
                    }
                }
            } else if (!state.isLoading && state.items.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "该筛选条件下暂无漫画，请尝试调整分类或日期筛选",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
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

        BackToTopButton(
            visible = showBackToTop,
            onClick = { scope.launch { gridState.animateScrollToItem(0) } },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
        )
    }

    // All curated tags & ranking shortcuts sheet
    if (showTagsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showTagsSheet = false },
            sheetState = sheetState,
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(520.dp)
                    .padding(
                        start = 20.dp,
                        end = 20.dp,
                        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    Text(
                        text = "全部标签与排行专题",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                items(CATEGORY_GROUPS, key = { it.title }) { group ->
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
                            group.entries.forEach { entry ->
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        showTagsSheet = false
                                        onCategoryClick(entry.label)
                                    },
                                    label = { Text(entry.label) },
                                    shape = RoundedCornerShape(16.dp),
                                )
                            }
                        }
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
