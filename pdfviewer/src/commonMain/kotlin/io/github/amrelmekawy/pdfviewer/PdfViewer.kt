package io.github.amrelmekawy.pdfviewer

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.PagerScope
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.amrelmekawy.pdfviewer.internal.PdfPage

/**
 * Shows the document held by [state] as swipeable pages with pinch zoom, pan while zoomed,
 * and double-tap zoom/reset.
 *
 * Pages swipe horizontally by default, or vertically with [orientation]. Horizontal pages
 * follow the layout direction, so in a right-to-left layout the next page is on the left.
 * Page content is never mirrored.
 *
 * ```
 * val state = rememberPdfViewerState(PdfSource.Remote("https://example.com/file.pdf"))
 * PdfViewer(
 *     state = state,
 *     modifier = Modifier.fillMaxSize(),
 *     pageContentDescription = { page, count -> "صفحة ${page + 1} من $count" },
 * )
 * ```
 *
 * @param state the state that owns the document; see [rememberPdfViewerState].
 * @param modifier the modifier for the viewer.
 * @param orientation the direction pages are swiped in: [Orientation.Horizontal] (the default)
 * or [Orientation.Vertical], where the next page is below.
 * @param reverseLayout whether to reverse the page order: relative to the layout direction
 * when horizontal, or with the next page above when vertical.
 * @param pageSpacing the space between pages while swiping.
 * @param pageContentDescription the accessibility description of a page, given its 0-based
 * index and the page count. Pass your own to localize it.
 * @param loading shown while the document loads.
 * @param error shown when the document fails to load; call `retry` to load it again.
 */
@Composable
public fun PdfViewer(
    state: PdfViewerState,
    modifier: Modifier = Modifier,
    orientation: Orientation = Orientation.Horizontal,
    reverseLayout: Boolean = false,
    pageSpacing: Dp = 0.dp,
    pageContentDescription: (page: Int, pageCount: Int) -> String = PdfViewerDefaults::pageContentDescription,
    loading: @Composable () -> Unit = { PdfViewerDefaults.Loading() },
    error: @Composable (error: PdfError, retry: () -> Unit) -> Unit = { e, retry -> PdfViewerDefaults.Error(e, retry) },
) {
    PdfViewer(state, modifier, orientation, reverseLayout, pageSpacing, pageContentDescription, loading, error, false)
}

/**
 * Shows [state] with optional continuous vertical scrolling. When [continuousScroll] is true,
 * pages form a continuous list and [orientation] is ignored.
 */
@Composable
public fun PdfViewer(
    state: PdfViewerState,
    modifier: Modifier = Modifier,
    orientation: Orientation = Orientation.Horizontal,
    reverseLayout: Boolean = false,
    pageSpacing: Dp = 0.dp,
    pageContentDescription: (page: Int, pageCount: Int) -> String = PdfViewerDefaults::pageContentDescription,
    loading: @Composable () -> Unit = { PdfViewerDefaults.Loading() },
    error: @Composable (error: PdfError, retry: () -> Unit) -> Unit = { e, retry -> PdfViewerDefaults.Error(e, retry) },
    continuousScroll: Boolean,
) {
    LaunchedEffect(state, continuousScroll, state.loadState) { state.setContinuous(continuousScroll) }
    Box(modifier, contentAlignment = Alignment.Center) {
        when (val loadState = state.loadState) {
            PdfLoadState.Loading -> loading()
            is PdfLoadState.Failed -> error(loadState.error, state::reload)
            is PdfLoadState.Ready -> {
                val pagerState = state.pagerState ?: return@Box
                val document = state.document ?: return@Box
                val cache = state.bitmapCache
                var isCurrentPageZoomed by remember(pagerState) { mutableStateOf(false) }

                val pageContent: @Composable PagerScope.(Int) -> Unit = { index ->
                    PdfPage(
                        document = document,
                        cache = cache,
                        index = index,
                        isCurrent = index == pagerState.currentPage,
                        isProtected = { it == pagerState.currentPage },
                        contentDescription = pageContentDescription(index, loadState.pageCount),
                        onZoomedChange = { isCurrentPageZoomed = it },
                        onRenderError = { state.reportPageError(document, it) },
                    )
                }
                if (continuousScroll) {
                    val listState = state.listState ?: return@Box
                    var zoomedPage by remember(listState) { mutableStateOf<Int?>(null) }
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val width = maxWidth
                        val widthPx = with(LocalDensity.current) { width.toPx() }
                        val lastSize = document.pageSize(loadState.pageCount - 1)
                        val lastRatio = if (lastSize.width > 0f && lastSize.height > 0f) lastSize.height / lastSize.width else 1f
                        val trailingSpace = (maxHeight - width * lastRatio).coerceAtLeast(0.dp)
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(pageSpacing),
                            contentPadding =
                                if (reverseLayout) PaddingValues(top = trailingSpace) else PaddingValues(bottom = trailingSpace),
                            reverseLayout = reverseLayout,
                            userScrollEnabled = zoomedPage == null,
                        ) {
                            items(count = loadState.pageCount, key = { it }) { index ->
                                DisposableEffect(index) {
                                    onDispose { if (zoomedPage == index) zoomedPage = null }
                                }
                                val layout = listState.layoutInfo
                                val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
                                val visibleClip =
                                    item?.let {
                                        Rect(
                                            left = 0f,
                                            top = (layout.viewportStartOffset - it.offset).coerceIn(0, it.size).toFloat(),
                                            right = widthPx,
                                            bottom = (layout.viewportEndOffset - it.offset).coerceIn(0, it.size).toFloat(),
                                        )
                                    }
                                val size = document.pageSize(index)
                                val ratio = if (size.width > 0f && size.height > 0f) size.height / size.width else 1f
                                PdfPage(
                                    document = document,
                                    cache = cache,
                                    index = index,
                                    isCurrent = true,
                                    isProtected = { it == listState.firstVisibleItemIndex },
                                    contentDescription = pageContentDescription(index, loadState.pageCount),
                                    onZoomedChange = { zoomed ->
                                        if (zoomed) {
                                            zoomedPage = index
                                        } else if (zoomedPage == index) {
                                            zoomedPage = null
                                        }
                                    },
                                    onRenderError = { state.reportPageError(document, it) },
                                    modifier = Modifier.fillMaxWidth().height(width * ratio),
                                    visibleClip = visibleClip,
                                    tilesEnabled = zoomedPage == index,
                                )
                            }
                        }
                    }
                } else {
                    when (orientation) {
                        Orientation.Horizontal ->
                            HorizontalPager(
                                state = pagerState,
                                modifier = Modifier.fillMaxSize(),
                                pageSize = PageSize.Fill,
                                pageSpacing = pageSpacing,
                                beyondViewportPageCount = 1,
                                reverseLayout = reverseLayout,
                                userScrollEnabled = !isCurrentPageZoomed,
                                pageContent = pageContent,
                            )
                        Orientation.Vertical ->
                            VerticalPager(
                                state = pagerState,
                                modifier = Modifier.fillMaxSize(),
                                pageSize = PageSize.Fill,
                                pageSpacing = pageSpacing,
                                beyondViewportPageCount = 1,
                                reverseLayout = reverseLayout,
                                userScrollEnabled = !isCurrentPageZoomed,
                                pageContent = pageContent,
                            )
                    }
                }
            }
        }
    }
}
