package com.carya.jm.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.model.ComicItem
import com.carya.jm.data.model.parseComicItems
import com.carya.jm.data.python.PythonService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Filter option for the home/search pages. */
data class FilterOption(val key: String, val label: String)

/** Time filter options. */
val TIME_FILTERS = listOf(
    FilterOption("a", "全部"),
    FilterOption("t", "今日"),
    FilterOption("w", "本周"),
    FilterOption("m", "本月"),
)

/** Category filter options (home page chips). */
val CATEGORY_FILTERS = listOf(
    FilterOption("0", "全部"),
    FilterOption("doujin", "同人"),
    FilterOption("single", "单行本"),
    FilterOption("short", "短篇"),
    FilterOption("hanman", "韩漫"),
    FilterOption("meiman", "美漫"),
    FilterOption("another", "其他"),
)

/** Search result sort options. */
val SEARCH_SORT_OPTIONS = listOf(
    FilterOption("mr", "最新"),
    FilterOption("mv", "最多浏览"),
    FilterOption("tf", "最多喜欢"),
    FilterOption("mp", "最多图片"),
)

data class ComicQuery(
    val kind: String = "filter",
    val category: String = "0",
    val orderBy: String = "mv",
    val time: String = "a",
    val query: String = "",
    val mainTag: Int = 0,
)

/** UI state for the home/search/category-detail pages. */
data class HomeUiState(
    val items: List<ComicItem> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val error: String? = null,
    val time: String = "a",
    val category: String = "0",
    val orderBy: String = "mv",
    val page: Int = 1,
    val hasMore: Boolean = true,
    val hasSearched: Boolean = false,
    val weeklyItems: List<ComicItem> = emptyList(),
    val weeklyTitle: String = "每周必看",
    val isWeeklyLoading: Boolean = false,
)

class HomeViewModel(
    initialQuery: ComicQuery = ComicQuery(),
    private val initialLoad: Boolean = true,
    private val useCache: Boolean = true,
) : ViewModel() {

    private val python = PythonService()
    private var query: ComicQuery = initialQuery

    private val _state = MutableStateFlow(
        HomeUiState(
            isLoading = initialLoad,
            category = initialQuery.category,
            time = initialQuery.time,
            orderBy = initialQuery.orderBy,
            hasMore = initialLoad,
            hasSearched = initialQuery.kind == "search" && initialQuery.query.isNotBlank(),
        )
    )
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    companion object {
        fun factory(
            query: ComicQuery,
            initialLoad: Boolean = true,
            useCache: Boolean = true,
        ): androidx.lifecycle.ViewModelProvider.Factory =
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(
                    modelClass: Class<T>,
                ): T = HomeViewModel(query, initialLoad, useCache) as T
            }
    }

    init {
        if (initialLoad) {
            if (useCache && query.kind == "filter" && query.time == "a" &&
                query.category == "0" && query.orderBy == "mv"
            ) {
                val cached = CacheManager.get().getCachedHomeComics("a", "0", "mv")
                if (cached != null && cached.isNotEmpty()) {
                    _state.value = _state.value.copy(
                        items = cached,
                        isLoading = false,
                        hasMore = true,
                    )
                } else {
                    loadComics()
                }
            } else {
                loadComics()
            }
        }
    }

    private suspend fun fetchPage(page: Int, time: String, category: String, orderBy: String) =
        withContext(Dispatchers.IO) {
            if (query.kind == "search") {
                python.search(
                    query = query.query,
                    page = page,
                    orderBy = orderBy,
                    time = query.time,
                    mainTag = query.mainTag,
                )
            } else {
                python.categoriesFilter(
                    page = page,
                    time = time,
                    category = category,
                    orderBy = orderBy,
                )
            }
        }

    fun loadComics() {
        _state.value = _state.value.copy(
            isLoading = true,
            error = null,
            items = emptyList(),
            page = 1,
            hasMore = true,
        )

        viewModelScope.launch {
            try {
                val s = _state.value
                val result = fetchPage(1, s.time, s.category, s.orderBy)
                if (result.optBoolean("ok", false)) {
                    val items = parseComicItems(result).distinctBy { it.id }
                    if (useCache && query.kind == "filter") {
                        CacheManager.get().cacheHomeComics(items, s.time, s.category, s.orderBy)
                    }
                    _state.value = _state.value.copy(
                        items = items,
                        isLoading = false,
                        hasMore = items.isNotEmpty() && !result.optBoolean("single", false),
                    )
                } else {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        error = result.optString("error", "加载失败"),
                    )
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = e.message ?: "网络错误",
                )
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        if (current.isLoadingMore || !current.hasMore || current.isLoading) return

        _state.value = current.copy(isLoadingMore = true)

        viewModelScope.launch {
            try {
                val nextPage = current.page + 1
                val result = fetchPage(nextPage, current.time, current.category, current.orderBy)
                if (result.optBoolean("ok", false)) {
                    val existingIds = current.items.map { it.id }.toSet()
                    val newItems = parseComicItems(result)
                        .distinctBy { it.id }
                        .filter { it.id !in existingIds }
                    _state.value = current.copy(
                        items = current.items + newItems,
                        page = nextPage,
                        isLoadingMore = false,
                        hasMore = newItems.isNotEmpty() && !result.optBoolean("single", false),
                    )
                } else {
                    _state.value = current.copy(
                        isLoadingMore = false,
                        hasMore = false,
                    )
                }
            } catch (_: Exception) {
                _state.value = current.copy(
                    isLoadingMore = false,
                )
            }
        }
    }

    fun refresh() {
        loadComics()
    }

    /** Load 'Must-Watch of the Week' (每周必看) list for Search/Discovery. */
    fun loadWeeklyMustWatch(force: Boolean = false) {
        val current = _state.value
        if (current.isWeeklyLoading) return
        if (!force && current.weeklyItems.isNotEmpty()) return

        _state.value = current.copy(isWeeklyLoading = true)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    python.getWeeklyMustWatch()
                }
                if (result.optBoolean("ok", false)) {
                    val items = parseComicItems(result).distinctBy { it.id }
                    val title = result.optString("title", "每周必看").ifBlank { "每周必看" }
                    _state.value = _state.value.copy(
                        weeklyItems = items,
                        weeklyTitle = title,
                        isWeeklyLoading = false,
                    )
                } else {
                    _state.value = _state.value.copy(isWeeklyLoading = false)
                }
            } catch (_: Exception) {
                _state.value = _state.value.copy(isWeeklyLoading = false)
            }
        }
    }

    /** 搜索页：按关键词/作者/标签搜索，替换当前查询并从第 1 页重新加载。 */
    fun searchByKeyword(keyword: String, mainTag: Int = 0) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return
        val currentOrder = if (query.kind == "search") _state.value.orderBy else "mr"
        query = ComicQuery(
            kind = "search",
            query = trimmed,
            mainTag = mainTag,
            orderBy = currentOrder,
        )
        _state.value = _state.value.copy(
            hasSearched = true,
            orderBy = currentOrder,
        )
        loadComics()
    }

    /** 切换搜索结果排序方式并重新加载。 */
    fun setSearchOrderBy(orderBy: String) {
        if (query.kind != "search" || query.query.isBlank()) return
        if (_state.value.orderBy == orderBy) return
        query = query.copy(orderBy = orderBy)
        _state.value = _state.value.copy(orderBy = orderBy)
        loadComics()
    }

    fun setTime(time: String) {
        if (query.kind == "search") return
        if (_state.value.time == time) return
        _state.value = _state.value.copy(time = time)
        loadComics()
    }

    fun setCategory(category: String) {
        if (query.kind == "search") return
        if (_state.value.category == category) return
        _state.value = _state.value.copy(category = category)
        loadComics()
    }
}
