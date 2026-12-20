package com.carya.jm.ui.profile

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.carya.jm.data.auth.SecureAuthStore
import com.carya.jm.data.cache.CacheManager
import com.carya.jm.data.model.ComicItem
import com.carya.jm.data.model.FavoriteFolder
import com.carya.jm.data.model.parseComicItems
import com.carya.jm.data.model.parseFavoriteFolders
import com.carya.jm.data.python.PythonService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** UI state for the full favorites page (with folder filtering). */
data class FavoritesUiState(
    val items: List<ComicItem> = emptyList(),
    val folders: List<FavoriteFolder> = emptyList(),
    val selectedFolderId: String = "0",
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val error: String? = null,
    val page: Int = 1,
    val hasMore: Boolean = true,
    val total: Int = 0,
)

class FavoritesViewModel(
    application: Application,
) : AndroidViewModel(application) {

    private val python = PythonService()
    private val authStore = SecureAuthStore(application)

    private val _state = MutableStateFlow(FavoritesUiState(isLoading = true, hasMore = true))
    val state: StateFlow<FavoritesUiState> = _state.asStateFlow()

    init {
        loadFavorites()
    }

    fun loadFavorites() {
        val cur = _state.value
        _state.value = cur.copy(
            isLoading = true,
            error = null,
            items = emptyList(),
            page = 1,
            hasMore = true,
        )
        viewModelScope.launch { requestPage(1, reset = true, folderId = cur.selectedFolderId) }
    }

    fun selectFolder(folderId: String) {
        if (_state.value.selectedFolderId == folderId) return
        _state.value = _state.value.copy(
            selectedFolderId = folderId,
            isLoading = true,
            error = null,
            items = emptyList(),
            page = 1,
            hasMore = true,
        )
        viewModelScope.launch { requestPage(1, reset = true, folderId = folderId) }
    }

    private suspend fun requestPage(page: Int, reset: Boolean, folderId: String) {
        try {
            val result = withContext(Dispatchers.IO) {
                python.favoriteFolder(page = page, folderId = folderId)
            }
            if (_state.value.selectedFolderId != folderId) return

            if (result.optBoolean("ok", false)) {
                val parsedFolders = parseFavoriteFolders(result)
                val foldersToKeep = if (parsedFolders.isNotEmpty()) parsedFolders else _state.value.folders
                if (reset) {
                    val items = parseComicItems(result).distinctBy { it.id }
                    val total = result.optInt("total", items.size)
                    if (folderId == "0") {
                        CacheManager.get().cacheFavorites(items)
                    }
                    _state.value = FavoritesUiState(
                        items = items,
                        folders = foldersToKeep,
                        selectedFolderId = folderId,
                        isLoading = false,
                        hasMore = items.isNotEmpty() && items.size < total,
                        page = 1,
                        total = total,
                    )
                } else {
                    val current = _state.value
                    val existingIds = current.items.map { it.id }.toSet()
                    val newItems = parseComicItems(result)
                        .distinctBy { it.id }
                        .filter { it.id !in existingIds }
                    val total = result.optInt("total", current.total)
                    _state.value = current.copy(
                        items = current.items + newItems,
                        folders = foldersToKeep,
                        page = page,
                        isLoadingMore = false,
                        hasMore = newItems.isNotEmpty() && (current.items.size + newItems.size) < total,
                        total = total,
                    )
                }
            } else {
                val err = result.optString("error", "加载收藏失败")
                if (isAuthError(err)) {
                    authStore.clear()
                }
                if (reset) {
                    _state.value = _state.value.copy(
                        isLoading = false,
                        error = if (isAuthError(err)) "登录状态已过期，请重新登录" else err,
                    )
                } else {
                    _state.value = _state.value.copy(isLoadingMore = false, hasMore = false)
                }
            }
        } catch (e: Exception) {
            if (reset) {
                _state.value = _state.value.copy(isLoading = false, error = e.message ?: "网络错误")
            } else {
                _state.value = _state.value.copy(isLoadingMore = false)
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        if (current.isLoadingMore || !current.hasMore || current.isLoading) return

        _state.value = current.copy(isLoadingMore = true)
        viewModelScope.launch {
            requestPage(current.page + 1, reset = false, folderId = current.selectedFolderId)
        }
    }

    fun refresh() {
        loadFavorites()
    }

    private fun isAuthError(err: String): Boolean =
        err.contains("请先登入") ||
            err.contains("登录") ||
            err.contains("401") ||
            err.contains("login", ignoreCase = true) ||
            err.contains("cookie", ignoreCase = true)

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    FavoritesViewModel(application) as T
            }
    }
}
