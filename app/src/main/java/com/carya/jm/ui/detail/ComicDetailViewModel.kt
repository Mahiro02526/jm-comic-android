package com.carya.jm.ui.detail

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.auth.SecureAuthStore
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.download.DownloadManager
import com.carya.jm.data.download.DownloadProgress
import com.carya.jm.data.download.DownloadService
import com.carya.jm.data.model.ComicDetail
import com.carya.jm.data.model.ComicItem
import com.carya.jm.data.model.Episode
import com.carya.jm.data.model.parseComicDetail
import com.carya.jm.data.model.parsePhotoInfo
import com.carya.jm.data.network.NetworkManager
import com.carya.jm.data.python.PythonService
import com.carya.jm.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class CommentItem(
    val id: String,
    val username: String,
    val content: String,
    val createdAt: String,
    val likes: Int,
    val isSpoiler: Boolean,
    val replies: List<CommentItem>,
)

data class CommentsUiState(
    val comments: List<CommentItem> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val total: Int = 0,
    val page: Int = 1,
    val pageCount: Int = 1,
)

data class ComicDetailUiState(
    val detail: ComicDetail? = null,
    val isFetchingDetail: Boolean = false,
    val error: String? = null,
)

class ComicDetailViewModel(
    application: Application,
    private val albumId: String,
    private val comicItem: ComicItem?,
) : AndroidViewModel(application) {

    private val python = PythonService()
    private val cacheDir = application.cacheDir.absolutePath

    /** 当前漫画是否已收藏（来源：收藏缓存，收藏/取消后后台刷新校正）。 */
    private val _isFavorited = MutableStateFlow(false)
    val isFavorited: StateFlow<Boolean> = _isFavorited.asStateFlow()

    /** 收藏切换任务（防重复点击）。 */
    private var favoriteJob: Job? = null

    /** 详情页预加载任务：进入详情页就开始拉章节信息 + 预下载第一章原图。 */
    private var preloadJob: Job? = null

    private val _state = MutableStateFlow(ComicDetailUiState())
    val state: StateFlow<ComicDetailUiState> = _state.asStateFlow()

    private val _commentsState = MutableStateFlow(CommentsUiState())
    val commentsState: StateFlow<CommentsUiState> = _commentsState.asStateFlow()

    /** Filter the global download progress to only show this album's status. */
    val downloadProgress: StateFlow<DownloadProgress> = DownloadService.activeDownloads
        .map { map -> map[albumId] ?: DownloadProgress() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, DownloadProgress())

    init {
        if (comicItem != null) {
            _state.value = ComicDetailUiState(
                detail = ComicDetail(
                    id = comicItem.id,
                    title = comicItem.title,
                    author = comicItem.author,
                    description = "",
                    tags = emptyList(),
                    pageCount = 0,
                    pubDate = "",
                    updateDate = "",
                    coverUrl = comicItem.coverUrl,
                    episodes = emptyList(),
                ),
            )
        }

        val cached = CacheManager.get().getCachedAlbumDetail(albumId)
        if (cached != null) {
            _state.value = _state.value.copy(detail = mergeDetail(_state.value.detail, cached))
        } else {
            val offline = DownloadManager.get().getComic(albumId)
            if (offline != null) {
                val fromOffline = ComicDetail(
                    id = offline.albumId,
                    title = offline.title,
                    author = offline.author,
                    description = offline.description,
                    tags = offline.tags,
                    pageCount = offline.totalImages,
                    pubDate = offline.pubDate,
                    updateDate = offline.updateDate,
                    coverUrl = offline.coverUrl,
                    episodes = offline.episodes,
                    likes = offline.likes,
                    views = offline.views,
                )
                _state.value = _state.value.copy(detail = mergeDetail(_state.value.detail, fromOffline))
            }
        }

        // 收藏状态初始化：只看缓存，不做额外请求
        _isFavorited.value = CacheManager.get().getCachedFavorites()?.any { it.id == albumId } ?: false

        val current = _state.value.detail
        val needsFetch = current == null ||
            current.episodes.isEmpty() ||
            current.description.isBlank() ||
            current.tags.isEmpty()

        if (needsFetch) {
            fetchMissingDetail()
        } else {
            maybeStartPreload()
        }
    }

    fun fetchMissingDetail() {
        _state.value = _state.value.copy(isFetchingDetail = true, error = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    python.getAlbumDetail(albumId)
                }
                if (result.optBoolean("ok", false)) {
                    val fetched = parseComicDetail(result)
                    if (fetched != null) {
                        CacheManager.get().cacheAlbumDetail(fetched)
                        _state.value = ComicDetailUiState(
                            detail = mergeDetail(_state.value.detail, fetched),
                            isFetchingDetail = false,
                        )
                        maybeStartPreload()
                    } else {
                        onFetchFailed("解析详情数据失败")
                    }
                } else {
                    val msg = result.optString("message", "")
                        .ifBlank { result.optString("error", "加载失败") }
                    onFetchFailed(msg)
                }
            } catch (e: Exception) {
                onFetchFailed(e.message ?: "网络错误")
            }
        }
    }

    /**
     * 详情获取失败时的统一处理：记录错误，并添加兜底章节让用户可以阅读。
     * 单章节漫画的 photo_id == album_id，用 albumId 构造一个兜底 Episode。
     */
    private fun onFetchFailed(errorMsg: String) {
        val current = _state.value.detail
        val withFallback = if (current != null && current.episodes.isEmpty()) {
            current.copy(episodes = listOf(Episode(albumId, "1", "第1章")))
        } else {
            current
        }
        _state.value = _state.value.copy(
            isFetchingDetail = false,
            error = errorMsg,
            detail = withFallback,
        )
    }

    fun loadDetail() = fetchMissingDetail()

    /**
     * 详情页智能预加载（严格遵循省流策略与 Wi-Fi 状态）：
     * - `off` 或省流/移动网络下：完全不预加载（0 流量消耗）
     * - `wifi_meta`（默认）：Wi-Fi 下停留 800ms 后，仅预拉第 1 章元数据（24h 内已有缓存则跳过），不下载图片
     * - `wifi_images`：Wi-Fi 下停留 1200ms 后，预拉第 1 章元数据并预热前 3 张原图
     * 离开详情页（onCleared）自动取消。
     */
    private fun maybeStartPreload() {
        if (preloadJob?.isActive == true) return
        val detail = _state.value.detail ?: return
        if (detail.episodes.isEmpty()) return
        // 已下载的漫画直接离线阅读，无需预加载
        if (DownloadManager.get().isDownloaded(detail.id)) return
        // 本专辑正在后台下载，避免预加载抢占带宽
        if (DownloadService.activeDownloads.value[detail.id]?.isDownloading == true) return

        val mode = AppSettings.detailPreloadMode
        if (mode == AppSettings.DETAIL_PRELOAD_OFF) return
        val app = getApplication<Application>()
        if (NetworkManager.isDataSaverActive(app) || !NetworkManager.isOnWifi(app)) return

        val first = detail.episodes.firstOrNull() ?: return
        preloadJob = viewModelScope.launch {
            // 防抖延迟：用户快速浏览详情即返回时直接取消，零冗余请求
            delay(if (mode == AppSettings.DETAIL_PRELOAD_WIFI_IMAGES) 1200L else 800L)
            try {
                val cachedPair = withContext(Dispatchers.IO) {
                    CacheManager.get().getCachedPhotoInfoWithFreshness(first.id)
                }
                val info = if (cachedPair != null && cachedPair.second) {
                    parsePhotoInfo(JSONObject(cachedPair.first))
                } else {
                    val infoJson = withContext(Dispatchers.IO) {
                        python.getPhotoInfo(first.id, cacheDir)
                    }
                    val parsed = parsePhotoInfo(infoJson)
                    if (parsed != null && parsed.images.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            CacheManager.get().cachePhotoInfo(first.id, infoJson.toString())
                        }
                    }
                    parsed
                }

                if (mode == AppSettings.DETAIL_PRELOAD_WIFI_IMAGES &&
                    info != null && info.images.isNotEmpty()
                ) {
                    val rawDir = File(cacheDir, "photos_raw/${first.id}").also { it.mkdirs() }
                    withContext(Dispatchers.IO) {
                        coroutineScope {
                            info.images.take(3).forEach { img ->
                                if (img.url.isNotBlank()) {
                                    launch(Dispatchers.IO) {
                                        val target = File(rawDir, img.filename)
                                        if (!target.exists()) {
                                            NetworkManager.downloadImageToFile(img.url, target)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 预加载失败不影响正常使用，阅读器打开时会重新拉取
            }
        }
    }

    override fun onCleared() {
        preloadJob?.cancel()
        super.onCleared()
    }

    fun isDownloaded(): Boolean = DownloadManager.get().isDownloaded(albumId)

    fun getDownloadedChapterIds(): Set<String> =
        DownloadManager.get().getDownloadedChapterIds(albumId)

    fun downloadChapters(
        selectedEpisodes: List<Episode>,
        exportFormat: String,
        imageFormat: String,
    ) {
        val detail = _state.value.detail ?: return
        if (selectedEpisodes.isEmpty()) return
        if (DownloadService.activeDownloads.value[detail.id]?.isDownloading == true) return

        DownloadService.startDownload(
            context = getApplication(),
            albumId = detail.id,
            title = detail.title,
            author = detail.author,
            coverUrl = detail.coverUrl,
            episodes = selectedEpisodes,
            exportFormat = exportFormat,
            imageFormat = imageFormat,
            description = detail.description,
            tags = detail.tags,
            pubDate = detail.pubDate,
            updateDate = detail.updateDate,
            likes = detail.likes,
            views = detail.views,
        )
    }

    fun downloadAlbum() {
        val detail = _state.value.detail ?: return
        downloadChapters(
            selectedEpisodes = detail.episodes,
            exportFormat = AppSettings.defaultDownloadExportFormat,
            imageFormat = AppSettings.defaultDownloadImageFormat,
        )
    }

    fun cancelDownload() {
        DownloadService.cancelDownload(getApplication(), albumId)
    }

    /**
     * 收藏 / 取消收藏（详情页心形按钮）。
     * 乐观更新 UI → Python 切换 → 失败回滚；鉴权失败时清理失效会话。
     * 成功后：本地收藏缓存即时增删，再后台拉最新收藏列表写缓存并校正状态。
     */
    fun toggleFavorite() {
        if (favoriteJob?.isActive == true) return
        val detail = _state.value.detail ?: return
        val target = !_isFavorited.value
        favoriteJob = viewModelScope.launch { doToggleFavorite(detail, target) }
    }

    /**
     * 收藏切换执行体：乐观更新 → Python 调用 → 失败回滚。
     *
     * 使用 NonCancellable 确保即使用户退出详情页（viewModelScope 被取消），
     * toggle 调用和缓存写入也能完成——否则退出时协程被取消会导致
     * 收藏/取消收藏操作丢失。
     */
    private suspend fun doToggleFavorite(detail: ComicDetail, target: Boolean) {
        _isFavorited.value = target // 乐观更新
        withContext(NonCancellable) {
            try {
                val result = withContext(Dispatchers.IO) { python.toggleFavorite(albumId) }
                if (result.optBoolean("ok", false)) {
                    withContext(Dispatchers.IO) { updateFavoritesCache(detail, target) }
                } else {
                    val err = result.optString("error", "")
                    if (isAuthError(err)) {
                        SecureAuthStore(getApplication()).clear()
                    }
                    _isFavorited.value = !target
                }
            } catch (_: Exception) {
                _isFavorited.value = !target
            }
        }
    }

    private fun isAuthError(err: String): Boolean =
        err.contains("请先登入") || err.contains("請先登入") || err.contains("请先登录") ||
            err.contains("請先登錄") || err.contains("登录") || err.contains("登入") ||
            err.contains("登錄") || err.contains("未登录") || err.contains("未登入") ||
            err.contains("401") || err.contains("403") ||
            err.contains("login", ignoreCase = true) ||
            err.contains("cookie", ignoreCase = true) ||
            err.contains("unauthorized", ignoreCase = true) ||
            err.contains("not logged", ignoreCase = true)

    /** 本地收藏缓存即时增删（收藏页秒开，不依赖网络）。 */
    private fun updateFavoritesCache(detail: ComicDetail, favorited: Boolean) {
        val cached = CacheManager.get().getCachedFavorites()?.toMutableList() ?: mutableListOf()
        if (favorited) {
            if (cached.none { it.id == detail.id }) {
                cached.add(0, ComicItem(detail.id, detail.title, detail.author, detail.coverUrl))
            }
        } else {
            cached.removeAll { it.id == detail.id }
        }
        CacheManager.get().cacheFavorites(cached)
    }

    private fun mergeDetail(base: ComicDetail?, extra: ComicDetail): ComicDetail {
        if (base == null) return extra
        return ComicDetail(
            id = base.id.ifBlank { extra.id },
            title = base.title.ifBlank { extra.title },
            author = base.author.ifBlank { extra.author },
            coverUrl = base.coverUrl.ifBlank { extra.coverUrl },
            description = base.description.ifBlank { extra.description },
            tags = if (base.tags.isNotEmpty()) base.tags else extra.tags,
            pageCount = if (base.pageCount > 0) base.pageCount else extra.pageCount,
            pubDate = base.pubDate.ifBlank { extra.pubDate },
            updateDate = base.updateDate.ifBlank { extra.updateDate },
            episodes = if (base.episodes.isNotEmpty()) base.episodes else extra.episodes,
        )
    }

    fun loadComments(page: Int = 1) {
        val current = _commentsState.value
        if (current.isLoading) return
        _commentsState.value = current.copy(isLoading = true, error = null)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    python.getAlbumComments(albumId, page)
                }
                if (result.optBoolean("ok", false)) {
                    val newComments = parseComments(result.optJSONArray("comments"))
                    _commentsState.value = CommentsUiState(
                        comments = if (page == 1) newComments else current.comments + newComments,
                        isLoading = false,
                        total = result.optInt("total", 0),
                        page = page,
                        pageCount = result.optInt("page_count", 1),
                    )
                } else {
                    _commentsState.value = current.copy(
                        isLoading = false,
                        error = result.optString("error", "加载评论失败"),
                    )
                }
            } catch (e: Exception) {
                _commentsState.value = current.copy(
                    isLoading = false,
                    error = e.message ?: "网络错误",
                )
            }
        }
    }

    fun loadMoreComments() {
        val current = _commentsState.value
        if (current.isLoading || current.page >= current.pageCount) return
        loadComments(page = current.page + 1)
    }

    private fun parseComments(jsonArray: JSONArray?): List<CommentItem> {
        if (jsonArray == null) return emptyList()
        return (0 until jsonArray.length()).mapNotNull { i ->
            val obj = jsonArray.optJSONObject(i) ?: return@mapNotNull null
            CommentItem(
                id = obj.optString("id"),
                username = obj.optString("username"),
                content = obj.optString("content"),
                createdAt = obj.optString("created_at"),
                likes = obj.optInt("likes", -1),
                isSpoiler = obj.optBoolean("is_spoiler"),
                replies = parseComments(obj.optJSONArray("replies")),
            )
        }
    }

    /**
     * 记录观看历史：用户点击开始阅读或选择章节进入阅读器时调用。
     * 在 IO 线程异步写入，不阻塞导航。
     */
    fun recordReadHistory(chapterId: String, chapterTitle: String) {
        if (AppSettings.incognitoMode) return
        val detail = _state.value.detail ?: return
        viewModelScope.launch(Dispatchers.IO) {
            CacheManager.get().addHistory(
                albumId = detail.id,
                title = detail.title,
                author = detail.author,
                coverUrl = detail.coverUrl,
                chapterId = chapterId,
                chapterTitle = chapterTitle,
            )
        }
    }
}
