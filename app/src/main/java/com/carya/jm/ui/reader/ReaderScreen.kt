package com.carya.jm.ui.reader

import android.app.Activity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowDropUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.carya.jm.data.model.Episode
import com.carya.jm.data.settings.AppSettings
import com.carya.jm.ui.components.ShimmerBox
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

/** Hook registered while ReaderScreen is active so MainActivity can forward volume-key events. */
object ReaderVolumeKeyRegistry {
    @Volatile
    var onVolumeStep: ((delta: Int) -> Boolean)? = null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    albumId: String,
    photoId: String,
    onBack: () -> Unit,
    episodes: List<Episode>? = null,
) {
    val context = LocalContext.current
    val viewModel: ReaderViewModel = viewModel(
        key = "reader_${albumId}_$photoId",
        factory = ReaderViewModel.factory(
            application = context.applicationContext as android.app.Application,
            albumId = albumId,
            photoId = photoId,
            episodes = episodes,
        ),
    )
    val state by viewModel.state.collectAsState()
    val readerMode by AppSettings.readerModeFlow.collectAsState()
    val incognitoMode by AppSettings.incognitoModeFlow.collectAsState()
    var keepScreenOn by remember { mutableStateOf(AppSettings.readerKeepScreenOn) }
    var volumeKeyNav by remember { mutableStateOf(AppSettings.readerVolumeKeyNav) }
    var autoScrolling by remember { mutableStateOf(false) }
    var autoScrollSpeed by remember { mutableFloatStateOf(AppSettings.readerAutoScrollSpeed) }
    var readerBrightness by remember { mutableFloatStateOf(AppSettings.readerBrightness) }
    var warmFilter by remember { mutableFloatStateOf(AppSettings.readerWarmFilter) }
    var cropMargins by remember { mutableStateOf(AppSettings.readerCropMargins) }

    val scope = rememberCoroutineScope()

    // ---- Immersive mode + keep screen on + custom brightness ---------------
    val view = LocalView.current
    DisposableEffect(keepScreenOn, readerBrightness) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, view) }
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        window?.let { WindowCompat.setDecorFitsSystemWindows(it, false) }
        if (keepScreenOn) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        window?.let { w ->
            val attrs = w.attributes
            attrs.screenBrightness = if (readerBrightness < 0f) {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            } else {
                readerBrightness.coerceIn(0.05f, 1.0f)
            }
            w.attributes = attrs
        }

        onDispose {
            window?.let { w ->
                w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val attrs = w.attributes
                attrs.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                w.attributes = attrs
                WindowCompat.setDecorFitsSystemWindows(w, true)
            }
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // ---- UI state ----------------------------------------------------------
    var uiVisible by rememberSaveable { mutableStateOf(false) }
    var showChapterSheet by rememberSaveable { mutableStateOf(false) }
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val totalPages = state.images.size
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { totalPages.coerceAtLeast(1) },
    )

    // Zoom & pan state (reset on chapter change or mode switch)
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var zoomOffset by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    // Track current 0-based page index cleanly across both vertical and paged modes
    var currentPageIndex by remember { mutableIntStateOf(0) }
    var isDraggingSlider by remember { mutableStateOf(false) }
    var sliderDragPage by remember { mutableFloatStateOf(0f) }

    // Track which chapter load nonce has finished initial positioning so snapshotFlow
    // never emits a stale page 0 before scrollToPage/scrollToItem settles.
    var lastAppliedNonce by remember { mutableIntStateOf(-1) }
    var positionSynced by remember { mutableStateOf(false) }

    // 1. Scroll to resumed / initial page ONCE when a new chapter finishes loading
    LaunchedEffect(state.chapterLoadNonce, state.isLoading) {
        if (state.isLoading) {
            positionSynced = false
            return@LaunchedEffect
        }
        if (state.images.isNotEmpty() && state.chapterLoadNonce != lastAppliedNonce) {
            positionSynced = false
            val target = state.initialPageIndex.coerceIn(0, state.images.lastIndex)
            zoomScale = 1f
            zoomOffset = Offset.Zero
            currentPageIndex = target
            if (readerMode == AppSettings.READER_VERTICAL) {
                listState.scrollToItem(target)
            } else {
                pagerState.scrollToPage(target)
            }
            lastAppliedNonce = state.chapterLoadNonce
            positionSynced = true
        }
    }

    // 2. Preserve the user's CURRENT page when toggling Vertical / LTR / RTL reading mode
    var lastReaderMode by remember { mutableStateOf(readerMode) }
    LaunchedEffect(readerMode) {
        if (readerMode != lastReaderMode) {
            lastReaderMode = readerMode
            if (!state.isLoading && state.images.isNotEmpty()) {
                positionSynced = false
                val keepPage = currentPageIndex.coerceIn(0, state.images.lastIndex)
                zoomScale = 1f
                zoomOffset = Offset.Zero
                if (readerMode == AppSettings.READER_VERTICAL) {
                    listState.scrollToItem(keepPage)
                } else {
                    pagerState.scrollToPage(keepPage)
                }
                positionSynced = true
            }
        }
    }

    // Sync visible page index -> ViewModel (only after initial chapter position has settled)
    LaunchedEffect(listState, state.currentEpisodeId, readerMode, totalPages, positionSynced) {
        if (positionSynced && readerMode == AppSettings.READER_VERTICAL) {
            snapshotFlow { listState.firstVisibleItemIndex }
                .collect { idx ->
                    if (totalPages > 0 && lastAppliedNonce == state.chapterLoadNonce) {
                        val clamped = idx.coerceIn(0, totalPages - 1)
                        currentPageIndex = clamped
                        viewModel.updateVisibleIndex(clamped)
                    }
                }
        }
    }

    LaunchedEffect(pagerState, state.currentEpisodeId, readerMode, totalPages, positionSynced) {
        if (positionSynced && readerMode != AppSettings.READER_VERTICAL) {
            snapshotFlow { pagerState.currentPage }
                .collect { page ->
                    if (totalPages > 0 && lastAppliedNonce == state.chapterLoadNonce) {
                        val clamped = page.coerceIn(0, totalPages - 1)
                        currentPageIndex = clamped
                        viewModel.updateVisibleIndex(clamped)
                    }
                }
        }
    }

    // Webtoon smooth auto-scroll loop (vertical mode only, pauses when menus/zoom active)
    LaunchedEffect(autoScrolling, autoScrollSpeed, readerMode, uiVisible, showSettingsSheet, showChapterSheet, zoomScale) {
        if (autoScrolling &&
            readerMode == AppSettings.READER_VERTICAL &&
            !uiVisible &&
            !showSettingsSheet &&
            !showChapterSheet &&
            zoomScale <= 1.05f
        ) {
            while (isActive) {
                val pxPerTick = autoScrollSpeed * 3.8f
                val consumed = listState.scrollBy(pxPerTick)
                if (consumed < 0.1f && !listState.canScrollForward) {
                    autoScrolling = false
                    break
                }
                delay(16L)
            }
        }
    }

    // Volume-key page navigation hook
    DisposableEffect(volumeKeyNav, readerMode, totalPages) {
        if (volumeKeyNav) {
            ReaderVolumeKeyRegistry.onVolumeStep = { delta ->
                if (totalPages > 0) {
                    scope.launch {
                        if (readerMode == AppSettings.READER_VERTICAL) {
                            val scrollPx = (containerSize.height * 0.72f).coerceAtLeast(600f)
                            listState.scrollBy(delta * scrollPx)
                        } else {
                            val next = (pagerState.currentPage + delta).coerceIn(0, totalPages - 1)
                            pagerState.animateScrollToPage(next)
                        }
                    }
                    true
                } else {
                    false
                }
            }
        } else {
            ReaderVolumeKeyRegistry.onVolumeStep = null
        }
        onDispose {
            ReaderVolumeKeyRegistry.onVolumeStep = null
        }
    }

    val displayedPageIndex by remember {
        derivedStateOf {
            if (isDraggingSlider) sliderDragPage.roundToInt() else currentPageIndex
        }
    }

    val readingProgress by remember {
        derivedStateOf {
            if (totalPages == 0) 0f else (displayedPageIndex + 1).toFloat() / totalPages.toFloat()
        }
    }

    val prevEp = viewModel.prevEpisode()
    val nextEp = viewModel.nextEpisode()

    val latestReaderMode by rememberUpdatedState(readerMode)
    val latestTotalPages by rememberUpdatedState(totalPages)
    val latestContainerSize by rememberUpdatedState(containerSize)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { containerSize = it }
            // Two-finger pinch zoom & zoomed single-finger pan (does not consume 1x scroll gestures!)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pointerCount = event.changes.count { it.pressed }
                        if (pointerCount >= 2 || zoomScale > 1.01f) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val newScale = (zoomScale * zoomChange).coerceIn(1f, 3.5f)
                            if (pointerCount >= 2 || newScale > 1.01f) {
                                val maxX = (latestContainerSize.width * (newScale - 1f)) / 2f
                                val maxY = (latestContainerSize.height * (newScale - 1f)) / 2f
                                zoomScale = newScale
                                zoomOffset = if (newScale <= 1.01f) {
                                    Offset.Zero
                                } else {
                                    Offset(
                                        x = (zoomOffset.x + panChange.x).coerceIn(-maxX, maxX),
                                        y = (zoomOffset.y + panChange.y).coerceIn(-maxY, maxY),
                                    )
                                }
                                if (pointerCount >= 2) {
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            // Tap zones + double-tap zoom (stable Unit key so inset/size changes never cancel an in-flight swipe)
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        if (zoomScale > 1.05f) {
                            zoomScale = 1f
                            zoomOffset = Offset.Zero
                        } else {
                            zoomScale = 2.2f
                            zoomOffset = Offset.Zero
                        }
                    },
                    onTap = { tapOffset ->
                        val mode = latestReaderMode
                        val pages = latestTotalPages
                        if (mode != AppSettings.READER_VERTICAL && pagerState.isScrollInProgress) {
                            return@detectTapGestures
                        }
                        val width = latestContainerSize.width.toFloat().coerceAtLeast(1f)
                        val relX = tapOffset.x / width
                        if (mode == AppSettings.READER_VERTICAL) {
                            // Center 60% toggles toolbar — prevents accidental triggers at screen edges
                            if (relX in 0.2f..0.8f) {
                                uiVisible = !uiVisible
                            }
                        } else {
                            // Paged mode: left/right 25% turn pages, center 50% toggles toolbar
                            val isRtl = mode == AppSettings.READER_PAGED_RTL
                            val basePage = pagerState.settledPage.coerceIn(0, (pages - 1).coerceAtLeast(0))
                            when {
                                relX < 0.25f -> {
                                    val delta = if (isRtl) 1 else -1
                                    val target = (basePage + delta).coerceIn(0, (pages - 1).coerceAtLeast(0))
                                    scope.launch { pagerState.animateScrollToPage(target) }
                                }
                                relX > 0.75f -> {
                                    val delta = if (isRtl) -1 else 1
                                    val target = (basePage + delta).coerceIn(0, (pages - 1).coerceAtLeast(0))
                                    scope.launch { pagerState.animateScrollToPage(target) }
                                }
                                else -> uiVisible = !uiVisible
                            }
                        }
                    },
                )
            },
    ) {
        // ---- Content states ------------------------------------------------
        when {
            state.isLoading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                ) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(2.dp),
                        color = Color.White,
                        trackColor = Color.White.copy(alpha = 0.15f),
                    )
                    Text(
                        text = "正在加载章节信息…",
                        color = Color.White.copy(alpha = 0.7f),
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }

            state.error != null -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = state.error!!,
                            color = Color.White,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        TextButton(onClick = { viewModel.loadChapter(state.currentEpisodeId) }) {
                            Text("重试", color = Color.White)
                        }
                    }
                }
            }

            else -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = zoomScale
                            scaleY = zoomScale
                            translationX = zoomOffset.x
                            translationY = zoomOffset.y
                        },
                ) {
                    if (readerMode == AppSettings.READER_VERTICAL) {
                        LazyColumn(
                            state = listState,
                            userScrollEnabled = zoomScale <= 1.05f,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(state.images, key = { imgState ->
                                when (imgState) {
                                    is ReaderImageState.Loading -> imgState.index
                                    is ReaderImageState.Ready -> imgState.index
                                    is ReaderImageState.Error -> imgState.index
                                }
                            }) { imgState ->
                                ReaderPageItem(
                                    imgState = imgState,
                                    fillMaxSize = false,
                                    onRetry = { viewModel.retryImage(it) },
                                )
                            }

                            // Seamless chapter footer at end of chapter
                            if (state.images.isNotEmpty()) {
                                item(key = "chapter_footer") {
                                    ChapterEndFooter(
                                        nextEpisode = nextEp,
                                        onNextChapter = { viewModel.loadNextChapter() },
                                        onBack = onBack,
                                    )
                                }
                            }
                        }
                    } else if (state.images.isNotEmpty()) {
                        HorizontalPager(
                            state = pagerState,
                            key = { it },
                            beyondViewportPageCount = 1,
                            reverseLayout = readerMode == AppSettings.READER_PAGED_RTL,
                            userScrollEnabled = zoomScale <= 1.05f,
                            modifier = Modifier.fillMaxSize(),
                        ) { pageIndex ->
                            val imgState = state.images.getOrNull(pageIndex)
                            if (imgState != null) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    ReaderPageItem(
                                        imgState = imgState,
                                        fillMaxSize = true,
                                        onRetry = { viewModel.retryImage(it) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ---- Edge system-gesture exclusion in Paged mode (prevents right/left edge swipes from
        //      triggering Android System Back or cancelling HorizontalPager mid-swipe; top/bottom corners
        //      still allow system back gestures) ----
        if (readerMode != AppSettings.READER_VERTICAL && !state.isLoading && state.error == null) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(40.dp)
                    .height(200.dp)
                    .systemGestureExclusion(),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(40.dp)
                    .height(200.dp)
                    .systemGestureExclusion(),
            )
        }

        // ---- Warm eye-care filter overlay (non-interactive passthrough) ----
        if (warmFilter > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFFFF9800).copy(alpha = warmFilter)),
            )
        }

        // ---- Top app bar (animated) ---------------------------------------
        AnimatedVisibility(
            visible = uiVisible && !state.isLoading && state.error == null,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.82f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
                        .height(52.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                            tint = Color.White,
                        )
                    }
                    Text(
                        text = viewModel.currentEpisodeTitle(),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.isOfflineChapter) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFF2E7D32).copy(alpha = 0.82f),
                            modifier = Modifier.padding(end = 4.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CheckCircle,
                                    contentDescription = "离线本地章节",
                                    tint = Color.White,
                                    modifier = Modifier.size(12.dp),
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "离线",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                    if (incognitoMode) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color.White.copy(alpha = 0.18f),
                            modifier = Modifier.padding(end = 4.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.VisibilityOff,
                                    contentDescription = "无痕模式",
                                    tint = Color.White,
                                    modifier = Modifier.size(12.dp),
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = "无痕",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                    if (readerMode == AppSettings.READER_VERTICAL) {
                        IconButton(onClick = {
                            autoScrolling = !autoScrolling
                            if (autoScrolling) uiVisible = false
                        }) {
                            Icon(
                                imageVector = if (autoScrolling) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (autoScrolling) "暂停自动滚动" else "开始自动滚动",
                                tint = Color.White,
                            )
                        }
                    }
                    if (state.episodes.size > 1) {
                        IconButton(onClick = { showChapterSheet = true }) {
                            Icon(
                                imageVector = Icons.Filled.ArrowDropDown,
                                contentDescription = "选择章节",
                                tint = Color.White,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                    IconButton(onClick = { showSettingsSheet = true }) {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = "阅读设置",
                            tint = Color.White,
                        )
                    }
                }
            }
        }

        // ---- Bottom draggable progress bar + controls (when UI visible) ----
        AnimatedVisibility(
            visible = uiVisible && !state.isLoading && state.error == null && totalPages > 0,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Surface(
                color = Color.Black.copy(alpha = 0.85f),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = 16.dp,
                            end = 16.dp,
                            top = 10.dp,
                            bottom = WindowInsets.navigationBars.asPaddingValues()
                                .calculateBottomPadding() + 12.dp,
                        ),
                ) {
                    // Page counter + draggable Slider
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${(displayedPageIndex + 1).coerceIn(1, totalPages)} / $totalPages",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.width(64.dp),
                        )
                        if (totalPages > 1) {
                            Slider(
                                value = displayedPageIndex.toFloat().coerceIn(0f, (totalPages - 1).toFloat()),
                                onValueChange = { value ->
                                    isDraggingSlider = true
                                    sliderDragPage = value
                                },
                                onValueChangeFinished = {
                                    val target = sliderDragPage.roundToInt().coerceIn(0, totalPages - 1)
                                    isDraggingSlider = false
                                    currentPageIndex = target
                                    viewModel.updateVisibleIndex(target)
                                    scope.launch {
                                        if (readerMode == AppSettings.READER_VERTICAL) {
                                            listState.scrollToItem(target)
                                        } else {
                                            pagerState.scrollToPage(target)
                                        }
                                    }
                                },
                                valueRange = 0f..(totalPages - 1).toFloat(),
                                modifier = Modifier.weight(1f),
                                colors = SliderDefaults.colors(
                                    thumbColor = Color.White,
                                    activeTrackColor = Color.White,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                                ),
                            )
                        } else {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    // Chapter navigation & quick reading mode switch
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { viewModel.loadPrevChapter() },
                            enabled = prevEp != null,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                contentDescription = null,
                                tint = if (prevEp != null) Color.White else Color.White.copy(alpha = 0.3f),
                            )
                            Text(
                                text = "上一话",
                                color = if (prevEp != null) Color.White else Color.White.copy(alpha = 0.3f),
                            )
                        }

                        Surface(
                            onClick = {
                                val nextMode = when (readerMode) {
                                    AppSettings.READER_VERTICAL -> AppSettings.READER_PAGED_LTR
                                    AppSettings.READER_PAGED_LTR -> AppSettings.READER_PAGED_RTL
                                    else -> AppSettings.READER_VERTICAL
                                }
                                AppSettings.readerMode = nextMode
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = Color.White.copy(alpha = 0.14f),
                        ) {
                            Text(
                                text = when (readerMode) {
                                    AppSettings.READER_VERTICAL -> "竖向条漫"
                                    AppSettings.READER_PAGED_LTR -> "左→右翻页"
                                    else -> "右→左日漫"
                                },
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }

                        TextButton(
                            onClick = { viewModel.loadNextChapter() },
                            enabled = nextEp != null,
                        ) {
                            Text(
                                text = "下一话",
                                color = if (nextEp != null) Color.White else Color.White.copy(alpha = 0.3f),
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = if (nextEp != null) Color.White else Color.White.copy(alpha = 0.3f),
                            )
                        }
                    }
                }
            }
        }

        // ---- Always-visible subtle progress bar + corner pills when UI hidden ----
        if (!uiVisible && !state.isLoading && state.error == null && totalPages > 0) {
            if (autoScrolling && readerMode == AppSettings.READER_VERTICAL) {
                Surface(
                    onClick = { autoScrolling = false },
                    shape = RoundedCornerShape(14.dp),
                    color = Color.Black.copy(alpha = 0.65f),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 12.dp, bottom = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Pause,
                            contentDescription = "暂停自动滚动",
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "自动滚动中",
                            color = Color.White.copy(alpha = 0.9f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color.Black.copy(alpha = 0.55f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 12.dp, bottom = 14.dp),
            ) {
                Text(
                    text = "${(displayedPageIndex + 1).coerceIn(1, totalPages)}/$totalPages",
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            LinearProgressIndicator(
                progress = { readingProgress },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(3.dp),
                color = Color.White.copy(alpha = 0.85f),
                trackColor = Color.White.copy(alpha = 0.16f),
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
        }
    }

    if (showChapterSheet) {
        ChapterSelectorSheet(
            episodes = state.episodes,
            currentEpisodeId = state.currentEpisodeId,
            onDismiss = { showChapterSheet = false },
            onSelect = { ep ->
                showChapterSheet = false
                if (ep.id != state.currentEpisodeId) {
                    viewModel.loadChapter(ep.id, resumeSavedPage = false)
                }
            },
        )
    }

    if (showSettingsSheet) {
        ReaderSettingsSheet(
            readerMode = readerMode,
            keepScreenOn = keepScreenOn,
            volumeKeyNav = volumeKeyNav,
            autoScrolling = autoScrolling,
            autoScrollSpeed = autoScrollSpeed,
            brightness = readerBrightness,
            warmFilter = warmFilter,
            cropMargins = cropMargins,
            incognitoMode = incognitoMode,
            onSelectMode = {
                AppSettings.readerMode = it
                if (it != AppSettings.READER_VERTICAL) autoScrolling = false
            },
            onToggleKeepScreenOn = {
                keepScreenOn = it
                AppSettings.readerKeepScreenOn = it
            },
            onToggleVolumeKeyNav = {
                volumeKeyNav = it
                AppSettings.readerVolumeKeyNav = it
            },
            onToggleAutoScroll = {
                autoScrolling = it
                if (it) {
                    showSettingsSheet = false
                    uiVisible = false
                }
            },
            onAutoScrollSpeedChange = {
                autoScrollSpeed = it
                AppSettings.readerAutoScrollSpeed = it
            },
            onBrightnessChange = {
                readerBrightness = it
                AppSettings.readerBrightness = it
            },
            onWarmFilterChange = {
                warmFilter = it
                AppSettings.readerWarmFilter = it
            },
            onToggleCropMargins = {
                cropMargins = it
                AppSettings.readerCropMargins = it
                viewModel.reloadCurrentChapterPreservingPage()
            },
            onToggleIncognito = {
                AppSettings.incognitoMode = it
            },
            onDismiss = { showSettingsSheet = false },
        )
    }
}

@Composable
private fun ReaderPageItem(
    imgState: ReaderImageState,
    fillMaxSize: Boolean,
    onRetry: (Int) -> Unit,
) {
    when (imgState) {
        is ReaderImageState.Loading -> {
            Box(
                modifier = if (fillMaxSize) Modifier.fillMaxSize() else Modifier
                    .fillMaxWidth()
                    .aspectRatio(imgState.aspectRatio),
                contentAlignment = Alignment.Center,
            ) {
                ShimmerBox(
                    modifier = Modifier.fillMaxSize(),
                    baseColor = Color(0xFF141414),
                    highlightColor = Color(0xFF23262A),
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        color = Color.White.copy(alpha = 0.55f),
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "${imgState.index + 1}",
                        color = Color.White.copy(alpha = 0.4f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        is ReaderImageState.Ready -> {
            val ctx = LocalContext.current
            AsyncImage(
                model = remember(imgState.path) {
                    ImageRequest.Builder(ctx)
                        .data(File(imgState.path))
                        .crossfade(false)
                        .build()
                },
                contentDescription = null,
                contentScale = if (fillMaxSize) ContentScale.Fit else ContentScale.FillWidth,
                modifier = if (fillMaxSize) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(imgState.aspectRatio)
                },
            )
        }

        is ReaderImageState.Error -> {
            Box(
                modifier = (if (fillMaxSize) Modifier.fillMaxSize() else Modifier
                    .fillMaxWidth()
                    .height(220.dp))
                    .background(Color(0xFF1A1A1A))
                    .clickable { onRetry(imgState.index) },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "重试",
                        tint = Color.White.copy(alpha = 0.7f),
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "第 ${imgState.index + 1} 页加载失败，点击重试",
                        color = Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChapterEndFooter(
    nextEpisode: Episode?,
    onNextChapter: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF111111))
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = if (nextEpisode != null) "本章已结束" else "已读完最后一章",
            color = Color.White.copy(alpha = 0.65f),
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(modifier = Modifier.height(14.dp))
        if (nextEpisode != null) {
            Button(
                onClick = onNextChapter,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.White,
                    contentColor = Color.Black,
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "下一话：${nextEpisode.title.ifBlank { "第 ${nextEpisode.index} 话" }}",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            TextButton(onClick = onBack) {
                Text("返回详情页", color = Color.White)
            }
        }
        Spacer(modifier = Modifier.height(24.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderSettingsSheet(
    readerMode: String,
    keepScreenOn: Boolean,
    volumeKeyNav: Boolean,
    autoScrolling: Boolean,
    autoScrollSpeed: Float,
    brightness: Float,
    warmFilter: Float,
    cropMargins: Boolean,
    incognitoMode: Boolean,
    onSelectMode: (String) -> Unit,
    onToggleKeepScreenOn: (Boolean) -> Unit,
    onToggleVolumeKeyNav: (Boolean) -> Unit,
    onToggleAutoScroll: (Boolean) -> Unit,
    onAutoScrollSpeedChange: (Float) -> Unit,
    onBrightnessChange: (Float) -> Unit,
    onWarmFilterChange: (Float) -> Unit,
    onToggleCropMargins: (Boolean) -> Unit,
    onToggleIncognito: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val darkScheme = darkColorScheme(
        surface = Color(0xFF171A1C),
        onSurface = Color(0xFFE6E8E9),
        surfaceVariant = Color(0xFF22272A),
        onSurfaceVariant = Color(0xFF9BA3A7),
        primary = Color.White,
        onPrimary = Color.Black,
    )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = darkScheme.surface,
    ) {
        MaterialTheme(colorScheme = darkScheme) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = 20.dp,
                        end = 20.dp,
                        top = 8.dp,
                        bottom = WindowInsets.navigationBars.asPaddingValues()
                            .calculateBottomPadding() + 20.dp,
                    ),
            ) {
                Text(
                    text = "阅读设置",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(14.dp))
                Text(
                    text = "阅读方向",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        AppSettings.READER_VERTICAL to "竖向条漫",
                        AppSettings.READER_PAGED_LTR to "左→右翻页",
                        AppSettings.READER_PAGED_RTL to "右→左日漫",
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = readerMode == key,
                            onClick = { onSelectMode(key) },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color.White,
                                selectedLabelColor = Color.Black,
                            ),
                        )
                    }
                }

                // 自动滚动（条漫模式）
                if (readerMode == AppSettings.READER_VERTICAL) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("条漫自动滚动", color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                "当前速度：${String.format("%.1f", autoScrollSpeed)}x",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = autoScrolling, onCheckedChange = onToggleAutoScroll)
                    }
                    Slider(
                        value = autoScrollSpeed,
                        onValueChange = onAutoScrollSpeedChange,
                        valueRange = 0.3f..4.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                        ),
                    )
                }

                // 自定义阅读亮度
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (brightness < 0f) "亮度：跟随系统" else "亮度：${(brightness * 100).roundToInt()}%",
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (brightness >= 0f) {
                        TextButton(onClick = { onBrightnessChange(-1f) }) {
                            Text("跟随系统", color = Color.White)
                        }
                    }
                }
                Slider(
                    value = if (brightness < 0f) 0.5f else brightness,
                    onValueChange = onBrightnessChange,
                    valueRange = 0.05f..1.0f,
                    colors = SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = Color.White,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                )

                // 护眼暖色滤镜
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "护眼暖色滤镜：${if (warmFilter <= 0.01f) "关闭" else "${((warmFilter / 0.45f) * 100).roundToInt()}%"}",
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (warmFilter > 0.01f) {
                        TextButton(onClick = { onWarmFilterChange(0f) }) {
                            Text("关闭", color = Color.White)
                        }
                    }
                }
                Slider(
                    value = warmFilter,
                    onValueChange = onWarmFilterChange,
                    valueRange = 0f..0.45f,
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFFFFB74D),
                        activeTrackColor = Color(0xFFFFB74D),
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                )

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("自动裁切页面白边", color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            "智能裁切漫画左右多余纯白边距（复用本地缓存）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = cropMargins, onCheckedChange = onToggleCropMargins)
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("无痕阅读模式", color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            "开启后不记录观看历史与阅读页码进度",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = incognitoMode, onCheckedChange = onToggleIncognito)
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("阅读时屏幕常亮", color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            "防止阅读期间自动息屏",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = keepScreenOn, onCheckedChange = onToggleKeepScreenOn)
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("音量键翻页 / 滚动", color = MaterialTheme.colorScheme.onSurface)
                        Text(
                            "按音量减向下翻页，按音量加向上翻页",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = volumeKeyNav, onCheckedChange = onToggleVolumeKeyNav)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChapterSelectorSheet(
    episodes: List<Episode>,
    currentEpisodeId: String,
    onDismiss: () -> Unit,
    onSelect: (Episode) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val darkScheme = darkColorScheme(
        surface = Color(0xFF171A1C),
        onSurface = Color(0xFFE6E8E9),
        surfaceVariant = Color(0xFF22272A),
        onSurfaceVariant = Color(0xFF9BA3A7),
        primary = Color(0xFF8FA3A8),
        primaryContainer = Color(0xFF354348),
        onPrimaryContainer = Color(0xFFDCE4E6),
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = darkScheme.surface,
    ) {
        MaterialTheme(colorScheme = darkScheme) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = WindowInsets.navigationBars.asPaddingValues()
                        .calculateBottomPadding()),
            ) {
                Text(
                    text = "选择章节",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(
                            if (episodes.size > 10) 420.dp
                            else (episodes.size * 56).dp
                        ),
                ) {
                    items(episodes, key = { it.id }) { ep ->
                        val isCurrent = ep.id == currentEpisodeId
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 3.dp)
                                .clickable { onSelect(ep) },
                            shape = RoundedCornerShape(8.dp),
                            color = if (isCurrent)
                                MaterialTheme.colorScheme.primaryContainer
                            else
                                MaterialTheme.colorScheme.surface,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = ep.index,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isCurrent)
                                        MaterialTheme.colorScheme.primary
                                    else
                                        MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(width = 32.dp, height = 20.dp),
                                )
                                Text(
                                    text = ep.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (isCurrent)
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    else
                                        MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isCurrent) {
                                    Icon(
                                        imageVector = Icons.Filled.ArrowDropUp,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}
