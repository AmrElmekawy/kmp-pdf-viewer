package io.github.amrelmekawy.pdfviewer.internal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One page, fitted into the available space, zoomable, rendered through [cache].
 *
 * Container-agnostic: it fills whatever space it gets, so a future vertical list can reuse it.
 * The render is cancelled when the page leaves the composition.
 *
 * @param isProtected whether a page's bitmap must not be evicted (the current page).
 */
@Composable
internal fun PdfPage(
    document: PdfDocument,
    cache: PageBitmapCache,
    index: Int,
    isCurrent: Boolean,
    isProtected: (page: Int) -> Boolean,
    contentDescription: String,
    onZoomedChange: (Boolean) -> Unit,
    onRenderError: (Exception) -> Unit,
    modifier: Modifier = Modifier,
    visibleClip: Rect? = null,
    tilesEnabled: Boolean = true,
) {
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val viewport = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val pageSize = document.pageSize(index)
        val fitted = fit(pageSize, viewport)
        var transform by remember(index) { mutableStateOf(ZoomTransform()) }
        var tiles by remember(document, index) { mutableStateOf<Map<PageTile, ImageBitmap>>(emptyMap()) }
        val bounds = ZoomBounds(viewport.width, viewport.height, fitted.width, fitted.height)
        val visible = if (isCurrent && tilesEnabled) visibleTiles(bounds, transform, visibleClip) else emptyList()
        val renderSize = renderSizeFor(pageSize, fitted.width.roundToInt())

        LaunchedEffect(document, index, visible) {
            if (visible.isEmpty()) {
                tiles = emptyMap()
            } else {
                // Keep already-rendered visible tiles, then fill the viewport from the center out.
                tiles = tiles.filterKeys { it in visible }
                delay(100)
                for (tile in visible) {
                    if (tile !in tiles) {
                        try {
                            val bitmap = document.renderTile(index, tile)
                            tiles = tiles + (tile to bitmap)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            onRenderError(e)
                        }
                    }
                }
            }
        }

        if (fitted.width >= 1f && fitted.height >= 1f) {
            LaunchedEffect(document, cache, index, renderSize, isCurrent) {
                try {
                    cache.load(index, renderSize, prefetch = !isCurrent, isProtected = isProtected) {
                        document.renderPage(index, renderSize.widthPx)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onRenderError(e)
                }
            }
        }

        ZoomableBox(
            bounds = bounds,
            isCurrent = isCurrent,
            onZoomedChange = onZoomedChange,
            onZoomSettled = {},
            onTransformChanged = { transform = it },
            modifier = Modifier.fillMaxSize(),
        ) {
            val fittedDp = with(LocalDensity.current) { fitted.toDpSize() }
            Box(
                Modifier
                    .size(fittedDp)
                    .background(Color.White)
                    .semantics {
                        this.contentDescription = contentDescription
                        role = Role.Image
                    },
            ) {
                val bitmap = cache.bitmap(index)
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds,
                    )
                }
                if (tiles.isNotEmpty()) {
                    Canvas(Modifier.fillMaxSize()) {
                        tiles.forEach { (tile, image) ->
                            val x0 = (size.width * tile.left / tile.pageWidth).roundToInt()
                            val y0 = (size.height * tile.top / tile.pageHeight).roundToInt()
                            val x1 = (size.width * (tile.left + tile.width) / tile.pageWidth).roundToInt()
                            val y1 = (size.height * (tile.top + tile.height) / tile.pageHeight).roundToInt()
                            drawImage(
                                image,
                                dstOffset = IntOffset(x0, y0),
                                dstSize = IntSize((x1 - x0).coerceAtLeast(1), (y1 - y0).coerceAtLeast(1)),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The largest size with the aspect ratio of [page] that fits in [viewport]. */
internal fun fit(
    page: Size,
    viewport: Size,
): Size {
    if (page.width <= 0f || page.height <= 0f) return Size.Zero
    val scale = min(viewport.width / page.width, viewport.height / page.height)
    return Size(page.width * scale, page.height * scale)
}
