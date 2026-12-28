package com.carya.jm.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.model.ComicItem
import com.carya.jm.data.model.parseComicItems
import com.carya.jm.data.python.PythonService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Filter option for the home/category/search pages. */
data class FilterOption(val key: String, val label: String)

/** Sort / popularity options (works for both categories_filter & search). */
val SORT_OPTIONS = listOf(
    FilterOption("mv", "人气排行"),
    FilterOption("mr", "最新更新"),
    FilterOption("tf", "最多喜欢"),
    FilterOption("mp", "最多图片"),
)

/** Search result sort options (defaults to latest/popularity/likes/pictures). */
val SEARCH_SORT_OPTIONS = listOf(
    FilterOption("mr", "最新"),
    FilterOption("mv", "人气(浏览)"),
    FilterOption("tf", "最多喜欢"),
    FilterOption("mp", "最多图片"),
)

/** Search scope options matching JM mobile API `main_tag` values. */
val SEARCH_SCOPE_OPTIONS = listOf(
    FilterOption("0", "站内综合"),
    FilterOption("3", "精确标签"),
    FilterOption("2", "作者"),
    FilterOption("1", "作品"),
)

/** Time filter options for categories/rankings (`mv_t`, `mv_w`, `mv_m`) and search (`y`/`m`). */
val TIME_FILTERS = listOf(
    FilterOption("a", "全部时间"),
    FilterOption("t", "今日"),
    FilterOption("w", "本周"),
    FilterOption("m", "本月"),
)

/** Primary category filter options (exact JM mobile API slugs). */
val CATEGORY_FILTERS = listOf(
    FilterOption("0", "全部"),
    FilterOption("doujin", "同人"),
    FilterOption("single", "单本"),
    FilterOption("short", "短篇"),
    FilterOption("hanman", "韩漫"),
    FilterOption("meiman", "美漫"),
    FilterOption("another_cosplay", "Cosplay"),
    FilterOption("3D", "3D"),
    FilterOption("another", "其他"),
)

/** Sub-category filter options (applied when a primary category != "0" is selected). */
val SUB_CATEGORY_FILTERS = listOf(
    FilterOption("", "全部子分类"),
    FilterOption("chinese", "汉化"),
    FilterOption("japanese", "日语"),
    FilterOption("coloring", "全彩"),
    FilterOption("no_mosaic", "去码"),
)

data class ComicQuery(
    val kind: String = "filter",
    val category: String = "0",
    val subCategory: String = "",
    val orderBy: String = "mv",
    val time: String = "a",
    val query: String = "",
    val mainTag: Int = 0,
)

/** UI state for the home/search/category pages. */
data class HomeUiState(
    val items: List<ComicItem> = emptyList(),
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isLoadingPrev: Boolean = false,
    val error: String? = null,
    val time: String = "a",
    val category: String = "0",
    val subCategory: String = "",
    val orderBy: String = "mv",
    val activeKeyword: String = "",
    val searchMainTag: Int = 0,
    val isSearchQuery: Boolean = false,
    val startPage: Int = 1,
    val page: Int = 1,
    val totalCount: Int = 0,
    val isMultiTag: Boolean = false,
    val hasMore: Boolean = true,
    val hasSearched: Boolean = false,
    val jumpVersion: Int = 0,
    val jumpNotice: String? = null,
    val weeklyItems: List<ComicItem> = emptyList(),
    val weeklyTitle: String = "每周必看",
    val isWeeklyLoading: Boolean = false,
) {
    val estimatedTotalPages: Int
        get() {
            if (totalCount <= 0) return 0
            val perPage = if (isMultiTag) 24 else 80
            return ((totalCount + perPage - 1) / perPage).coerceAtLeast(page)
        }
}

class HomeViewModel(
    initialQuery: ComicQuery = ComicQuery(),
    private val initialLoad: Boolean = true,
    private val useCache: Boolean = true,
) : ViewModel() {

    private val python = PythonService()
    private var query: ComicQuery = initialQuery
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var loadPrevJob: Job? = null
    private val requestSeq = AtomicLong(0L)

    /** Short-lived in-memory LRU page cache (max 20 pages, 5 min TTL) for instant back-and-forth page jumps. */
    private val pageCacheLock = Any()
    private val pageCache = object : LinkedHashMap<String, Pair<Long, JSONObject>>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JSONObject>>?): Boolean {
            return size > 20
        }
    }
    private val pageCacheTtlMs = 5L * 60L * 1000L

    private val _state = MutableStateFlow(
        HomeUiState(
            isLoading = initialLoad,
            category = initialQuery.category,
            subCategory = initialQuery.subCategory,
            time = initialQuery.time,
            orderBy = initialQuery.orderBy,
            activeKeyword = initialQuery.query,
            searchMainTag = initialQuery.mainTag,
            isSearchQuery = initialQuery.kind == "search" && initialQuery.query.isNotBlank(),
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
                query.category == "0" && query.subCategory.isEmpty() && query.orderBy == "mv"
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

    private fun buildPageCacheKey(
        page: Int,
        time: String,
        category: String,
        subCategory: String,
        orderBy: String,
    ): String = "${query.kind}|${query.query}|${query.mainTag}|$category|$subCategory|$orderBy|$time|$page"

    private fun getCachedPageResult(key: String): JSONObject? = synchronized(pageCacheLock) {
        val entry = pageCache[key] ?: return null
        if (System.currentTimeMillis() - entry.first > pageCacheTtlMs) {
            pageCache.remove(key)
            return null
        }
        entry.second
    }

    private fun putCachedPageResult(key: String, json: JSONObject) = synchronized(pageCacheLock) {
        pageCache[key] = System.currentTimeMillis() to json
    }

    private fun clearPageCache() = synchronized(pageCacheLock) {
        pageCache.clear()
    }

    fun clearJumpNotice() {
        if (_state.value.jumpNotice != null) {
            _state.value = _state.value.copy(jumpNotice = null)
        }
    }

    private suspend fun fetchPage(
        page: Int,
        time: String,
        category: String,
        subCategory: String,
        orderBy: String,
        bypassCache: Boolean = false,
    ): JSONObject {
        val cacheKey = buildPageCacheKey(page, time, category, subCategory, orderBy)
        if (!bypassCache) {
            getCachedPageResult(cacheKey)?.let { return it }
        }
        val result = withContext(Dispatchers.IO) {
            if (query.kind == "search" && query.query.isNotBlank()) {
                python.search(
                    query = query.query,
                    page = page,
                    orderBy = orderBy,
                    time = time,
                    category = category,
                    mainTag = query.mainTag,
                )
            } else {
                python.categoriesFilter(
                    page = page,
                    time = time,
                    category = category,
                    orderBy = orderBy,
                    subCategory = subCategory,
                )
            }
        }
        if (result.optBoolean("ok", false)) {
            putCachedPageResult(cacheKey, result)
        }
        return result
    }

    fun loadComics(targetPage: Int = 1, bypassCache: Boolean = false) {
        val safePage = targetPage.coerceAtLeast(1)
        loadJob?.cancel()
        loadMoreJob?.cancel()
        loadPrevJob?.cancel()
        val seq = requestSeq.incrementAndGet()
        _state.value = _state.value.copy(
            isLoading = true,
            isLoadingMore = false,
            isLoadingPrev = false,
            error = null,
            jumpNotice = null,
            items = emptyList(),
            startPage = safePage,
            page = safePage,
            hasMore = true,
        )

        loadJob = viewModelScope.launch {
            try {
                val s = _state.value
                val result = fetchPage(safePage, s.time, s.category, s.subCategory, s.orderBy, bypassCache = bypassCache)
                if (requestSeq.get() != seq) return@launch
                if (result.optBoolean("ok", false)) {
                    val items = parseComicItems(result).distinctBy { it.id }
                    val rawCount = result.optInt("raw_count", items.size)
                    val isSingle = result.optBoolean("single", false)
                    val isMultiTag = result.optBoolean("multi_tag", false)
                    val totalMatched = result.optInt("total", 0)
                    val clampedPage = result.optInt("clamped_page", 0)
                    val actualPage = if (clampedPage > 0) clampedPage else safePage
                    val notice = if (clampedPage > 0 && clampedPage != safePage) {
                        "共 $clampedPage 页，已自动跳转至第 $clampedPage 页"
                    } else {
                        null
                    }
                    if (actualPage == 1 && useCache && query.kind == "filter" && s.subCategory.isEmpty()) {
                        CacheManager.get().cacheHomeComics(items, s.time, s.category, s.orderBy)
                    }
                    _state.value = _state.value.copy(
                        items = items,
                        isLoading = false,
                        startPage = actualPage,
                        page = actualPage,
                        totalCount = totalMatched,
                        isMultiTag = isMultiTag,
                        jumpVersion = _state.value.jumpVersion + 1,
                        jumpNotice = notice,
                        hasMore = !isSingle && items.isNotEmpty() && if (isMultiTag) {
                            items.size >= 24 || (actualPage * 24) < totalMatched
                        } else {
                            rawCount > 0
                        },
                    )
                } else {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        error = result.optString("error", "加载失败"),
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (requestSeq.get() != seq) return@launch
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = e.message ?: "网络错误",
                )
            }
        }
    }

    /** EhViewer-style direct jump to any 1-based page number. */
    fun jumpToPage(targetPage: Int) {
        loadComics(targetPage.coerceAtLeast(1), bypassCache = false)
    }

    /** When user jumped to page > 1, allow prepending the preceding page smoothly. */
    fun loadPreviousPage() {
        val current = _state.value
        if (current.startPage <= 1 || current.isLoading || current.isLoadingPrev) return
        val prevPage = current.startPage - 1
        val seq = requestSeq.get()
        _state.value = current.copy(isLoadingPrev = true)
        loadPrevJob?.cancel()
        loadPrevJob = viewModelScope.launch {
            try {
                val result = fetchPage(
                    prevPage,
                    current.time,
                    current.category,
                    current.subCategory,
                    current.orderBy,
                )
                if (requestSeq.get() != seq) return@launch
                if (result.optBoolean("ok", false)) {
                    val latest = _state.value
                    val existingIds = latest.items.map { it.id }.toSet()
                    val parsed = parseComicItems(result).distinctBy { it.id }
                    val newItems = parsed.filter { it.id !in existingIds }
                    _state.value = latest.copy(
                        items = newItems + latest.items,
                        startPage = prevPage,
                        isLoadingPrev = false,
                    )
                } else {
                    _state.value = _state.value.copy(isLoadingPrev = false)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                if (requestSeq.get() == seq) {
                    _state.value = _state.value.copy(isLoadingPrev = false)
                }
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        if (current.isLoadingMore || !current.hasMore || current.isLoading) return
        val seq = requestSeq.get()

        _state.value = current.copy(isLoadingMore = true)

        loadMoreJob = viewModelScope.launch {
            try {
                val nextPage = current.page + 1
                val result = fetchPage(
                    nextPage,
                    current.time,
                    current.category,
                    current.subCategory,
                    current.orderBy,
                )
                if (requestSeq.get() != seq) return@launch
                if (result.optBoolean("ok", false)) {
                    val latest = _state.value
                    val clampedPage = result.optInt("clamped_page", 0)
                    if (clampedPage > 0 && clampedPage <= latest.page) {
                        _state.value = latest.copy(isLoadingMore = false, hasMore = false)
                        return@launch
                    }
                    val existingIds = latest.items.map { it.id }.toSet()
                    val parsed = parseComicItems(result).distinctBy { it.id }
                    val rawCount = result.optInt("raw_count", parsed.size)
                    val newItems = parsed.filter { it.id !in existingIds }
                    val isSingle = result.optBoolean("single", false)
                    val isMultiTag = result.optBoolean("multi_tag", false)
                    val totalMatched = result.optInt("total", latest.totalCount)
                    _state.value = latest.copy(
                        items = latest.items + newItems,
                        page = nextPage,
                        totalCount = maxOf(latest.totalCount, totalMatched),
                        isLoadingMore = false,
                        hasMore = !isSingle && if (isMultiTag) {
                            newItems.size >= 24
                        } else {
                            newItems.isNotEmpty() || (rawCount > 0 && latest.category != "0")
                        },
                    )
                } else {
                    _state.value = _state.value.copy(
                        isLoadingMore = false,
                        hasMore = false,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                if (requestSeq.get() == seq) {
                    _state.value = _state.value.copy(isLoadingMore = false)
                }
            }
        }
    }

    fun refresh() {
        clearPageCache()
        loadComics(targetPage = 1, bypassCache = true)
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

    /** 搜索页/分类内搜索：按关键词/作者/标签搜索，保留当前主分类、排序与日期筛选。 */
    fun searchByKeyword(keyword: String, mainTag: Int = 0) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) {
            clearInlineSearch()
            return
        }
        val s = _state.value
        val currentOrder = s.orderBy.ifBlank { "mr" }
        query = ComicQuery(
            kind = "search",
            query = trimmed,
            mainTag = mainTag,
            orderBy = currentOrder,
            time = s.time,
            category = s.category,
            subCategory = s.subCategory,
        )
        _state.value = s.copy(
            hasSearched = true,
            isSearchQuery = true,
            activeKeyword = trimmed,
            searchMainTag = mainTag,
            orderBy = currentOrder,
        )
        loadComics()
    }

    /** 切换搜索范围（0=站内综合 / 3=精确标签 / 2=作者 / 1=作品），若已有搜索词则立即重新检索。 */
    fun setSearchMainTag(mainTag: Int) {
        val s = _state.value
        if (s.searchMainTag == mainTag) return
        query = query.copy(mainTag = mainTag)
        _state.value = s.copy(searchMainTag = mainTag)
        if (s.hasSearched && s.activeKeyword.isNotBlank()) {
            loadComics()
        }
    }

    /** 清除分类内搜索关键词，切回分类浏览（保留当前分类/排序/时间筛选）。 */
    fun clearInlineSearch() {
        val s = _state.value
        if (!s.isSearchQuery && s.activeKeyword.isEmpty()) return
        query = ComicQuery(
            kind = "filter",
            category = s.category,
            subCategory = s.subCategory,
            orderBy = s.orderBy,
            time = s.time,
            query = "",
            mainTag = 0,
        )
        _state.value = s.copy(
            isSearchQuery = false,
            activeKeyword = "",
            hasSearched = false,
        )
        loadComics()
    }

    /** 通用排序切换（同时支持分类浏览和搜索模式，含人气排行 mv / 最新 mr / 最多喜欢 tf / 最多图片 mp）。 */
    fun setOrderBy(orderBy: String) {
        val s = _state.value
        // 在分类浏览下，JM 服务端仅对人气排行(mv)支持今日/本周/本月时间段；
        // 切换至最新/最多喜欢/最多图片时自动回到全部时间，避免发送服务端不识别的 mr_w/tf_t。
        val nextTime = if (query.kind != "search" && orderBy != "mv") "a" else s.time
        if (s.orderBy == orderBy && s.time == nextTime) return
        query = query.copy(orderBy = orderBy, time = nextTime)
        _state.value = s.copy(orderBy = orderBy, time = nextTime)
        loadComics()
    }

    /** 兼容旧调用点 */
    fun setSearchOrderBy(orderBy: String) = setOrderBy(orderBy)

    /** 日期筛选切换（分类模式下选今日/本周/本月自动联动人气排行 mv_t/mv_w/mv_m；搜索模式下映射为年/月筛选）。 */
    fun setTime(time: String) {
        val s = _state.value
        val nextOrderBy = if (query.kind != "search" && time != "a") "mv" else s.orderBy
        if (s.time == time && s.orderBy == nextOrderBy) return
        query = query.copy(time = time, orderBy = nextOrderBy)
        _state.value = s.copy(time = time, orderBy = nextOrderBy)
        loadComics()
    }

    /** 主分类切换（同时支持分类浏览与搜索结果过滤）。 */
    fun setCategory(category: String) {
        val s = _state.value
        val nextSub = if (category == "0") "" else s.subCategory
        if (s.category == category && s.subCategory == nextSub) return
        query = query.copy(category = category, subCategory = nextSub)
        _state.value = s.copy(category = category, subCategory = nextSub)
        loadComics()
    }

    /** 子分类切换（仅主分类 != 0 且非搜索模式时生效）。 */
    fun setSubCategory(subCategory: String) {
        val s = _state.value
        if (s.category == "0") return
        if (s.subCategory == subCategory) return
        query = query.copy(subCategory = subCategory)
        _state.value = s.copy(subCategory = subCategory)
        loadComics()
    }
}
