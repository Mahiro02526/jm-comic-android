package com.carya.jm.ui.components

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import coil.imageLoader
import coil.request.Disposable
import coil.request.ImageRequest
import com.carya.jm.data.network.NetworkManager
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.abs

/**
 * Calculates the target image size for comic cover thumbnails.
 * Returns (width, height) in pixels at 1.35x the display card size (halving RAM vs 2x
 * while staying crisp), shared by [PreloadCovers] and [ComicCard] so cache entries match.
 *
 * Layout assumptions: 20dp horizontal padding × 2 + 12dp gap.
 */
@Composable
fun rememberCardImageSize(columns: Int = 2): Pair<Int, Int> {
    val context = LocalContext.current
    return remember(columns) {
        val dm = context.resources.displayMetrics
        val density = dm.density
        val screenWidth = dm.widthPixels
        val totalPaddingPx = ((20 * 2 + 12) * density).toInt()
        val cardWidthPx = ((screenWidth - totalPaddingPx) / columns).coerceAtLeast(1)
        val cardHeightPx = (cardWidthPx / 0.75f).toInt()
        val imgW = (cardWidthPx * 1.35f).toInt().coerceAtLeast(180)
        val imgH = (cardHeightPx * 1.35f).toInt().coerceAtLeast(240)
        imgW to imgH
    }
}

/**
 * Preloads cover images for items outside the visible viewport.
 *
 * Key optimizations:
 * - **Data-saver & fling-aware**: pauses preloading during extreme flings and caps
 *   preload ahead to 4 on metered/data-saver or 12 on Wi-Fi (down from 36)
 * - **CDN-agnostic cache key**: shares Coil memory/disk entries across CDN host changes
 * - **Bidirectional**: preloads ahead when scrolling down, behind when up
 * - **Smart cancellation**: cancels requests that left the preload window
 * - **Size-limited**: images decoded at 1.35× display card size
 */
@Composable
fun PreloadCovers(
    gridState: LazyGridState,
    coverUrls: List<String>,
    headerCount: Int,
    preloadCount: Int = 6,
    columns: Int = 2,
) {
    val context = LocalContext.current
    val imageLoader = context.imageLoader
    val activeRequests = remember { mutableMapOf<String, Disposable>() }
    val (imgW, imgH) = rememberCardImageSize(columns)

    // Cancel all preload requests when leaving composition
    DisposableEffect(Unit) {
        onDispose {
            activeRequests.values.forEach { it.dispose() }
            activeRequests.clear()
        }
    }

    LaunchedEffect(gridState, coverUrls.size) {
        var prevLastIndex = -1
        var prevTimeNs = 0L

        snapshotFlow {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
            val first = info.visibleItemsInfo.minOfOrNull { it.index } ?: -1
            Pair(first, last)
        }.distinctUntilChanged().conflate().collect { (firstVisible, lastVisible) ->
            if (lastVisible < 0 || coverUrls.isEmpty()) return@collect

            // ── Scroll velocity (items / second) ──
            val nowNs = System.nanoTime()
            val timeDeltaMs = if (prevTimeNs > 0) (nowNs - prevTimeNs) / 1_000_000 else 0L
            val indexDelta = if (prevLastIndex >= 0) abs(lastVisible - prevLastIndex) else 0
            val itemsPerSec = if (timeDeltaMs > 0)
                (indexDelta.toFloat() / timeDeltaMs * 1000).toInt() else 0

            // ── Data-saver & fling throttle ──
            val dataSaver = NetworkManager.isDataSaverActive(context)
            val flingPauseThreshold = if (dataSaver) 12 else 25

            // ── Scroll direction ──
            val scrollingDown = prevLastIndex < 0 || lastVisible >= prevLastIndex

            prevLastIndex = lastVisible
            prevTimeNs = nowNs

            // ── Clean up completed requests ──
            activeRequests.entries.removeAll { it.value.isDisposed }

            // 极速甩屏（fling）期间暂停新增预加载，避免白白拉取飞速滑过的封面浪费流量
            if (itemsPerSec > flingPauseThreshold) {
                activeRequests.values.forEach { it.dispose() }
                activeRequests.clear()
                return@collect
            }

            // ── Dynamic preload count (bounded: ≤4 in data-saver, ≤12 on Wi-Fi) ──
            val maxPreload = if (dataSaver) 4 else 12
            val basePreload = if (dataSaver) minOf(3, preloadCount) else minOf(6, preloadCount)
            val dynamicCount = when {
                itemsPerSec <= 3 -> basePreload
                itemsPerSec <= 10 -> minOf(basePreload * 2, maxPreload)
                else -> maxPreload
            }

            // ── Calculate preload range based on direction ──
            val lastComicIndex = lastVisible - headerCount
            val firstComicIndex = firstVisible - headerCount
            val rangeStart: Int
            val rangeEnd: Int

            if (scrollingDown) {
                rangeStart = (lastComicIndex + 1).coerceAtLeast(0)
                rangeEnd = minOf(lastComicIndex + dynamicCount, coverUrls.lastIndex)
            } else {
                rangeStart = maxOf(0, firstComicIndex - dynamicCount)
                rangeEnd = (firstComicIndex - 1).coerceAtLeast(0)
            }

            if (rangeStart > rangeEnd) return@collect

            // ── Determine URLs in the new range ──
            val newUrls = (rangeStart..rangeEnd).mapNotNull { i ->
                coverUrls.getOrNull(i)?.takeIf { it.isNotBlank() }
            }.toSet()

            // ── Cancel requests for URLs that left the preload window ──
            activeRequests.keys.filter { it !in newUrls }.forEach { url ->
                activeRequests.remove(url)?.dispose()
            }

            // ── Enqueue new requests (deduplicated, CDN-agnostic cache key) ──
            for (i in rangeStart..rangeEnd) {
                val url = coverUrls.getOrNull(i) ?: continue
                if (url.isBlank() || url in activeRequests) continue
                val cacheKey = NetworkManager.normalizeCoverCacheKey(url)

                val request = ImageRequest.Builder(context)
                    .data(url)
                    .memoryCacheKey(cacheKey)
                    .diskCacheKey(cacheKey)
                    .size(imgW, imgH)
                    .build()
                val disposable = imageLoader.enqueue(request)
                activeRequests[url] = disposable
            }
        }
    }
}
