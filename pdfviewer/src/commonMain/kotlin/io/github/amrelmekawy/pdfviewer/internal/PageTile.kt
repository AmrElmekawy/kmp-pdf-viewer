package io.github.amrelmekawy.pdfviewer.internal

import androidx.compose.ui.geometry.Rect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** A rectangle in the pixel coordinates of an entirely rendered page. */
internal data class PageTile(
    val pageWidth: Int,
    val pageHeight: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

/** Select tiles intersecting the viewport. All calculations use physical pixels. */
internal fun visibleTiles(
    bounds: ZoomBounds,
    transform: ZoomTransform,
    clip: Rect? = null,
): List<PageTile> {
    if (!transform.isZoomed || bounds.contentWidth < 1f || bounds.contentHeight < 1f) return emptyList()
    // Quantize scale to keep existing tiles while the gesture is settling.
    val scale = ceil(transform.scale * 10f) / 10f
    val width = (bounds.contentWidth * scale).roundToInt().coerceAtLeast(1)
    val height = (bounds.contentHeight * scale).roundToInt().coerceAtLeast(1)
    val actualScale = transform.scale
    val pageLeft = (bounds.viewportWidth - bounds.contentWidth * actualScale) / 2f + transform.offsetX
    val pageTop = (bounds.viewportHeight - bounds.contentHeight * actualScale) / 2f + transform.offsetY
    val ratio = scale / actualScale
    val visible = clip ?: Rect(0f, 0f, bounds.viewportWidth, bounds.viewportHeight)
    val left = floor(((visible.left - pageLeft) * ratio).coerceIn(0f, width.toFloat())).toInt()
    val top = floor(((visible.top - pageTop) * ratio).coerceIn(0f, height.toFloat())).toInt()
    val right = ceil(((visible.right - pageLeft) * ratio).coerceIn(0f, width.toFloat())).toInt()
    val bottom = ceil(((visible.bottom - pageTop) * ratio).coerceIn(0f, height.toFloat())).toInt()
    if (left >= right || top >= bottom) return emptyList()
    // Cap before allocating, so even pathological page sizes cannot create a huge list.
    val centerTileX = ((left.toLong() + right) / 2 / TILE_SIZE).toInt()
    val centerTileY = ((top.toLong() + bottom) / 2 / TILE_SIZE).toInt()
    val firstX = maxOf(left / TILE_SIZE, centerTileX - MAX_TILE_AXIS / 2)
    val firstY = maxOf(top / TILE_SIZE, centerTileY - MAX_TILE_AXIS / 2)
    val lastX = minOf((right - 1) / TILE_SIZE, firstX + MAX_TILE_AXIS - 1)
    val lastY = minOf((bottom - 1) / TILE_SIZE, firstY + MAX_TILE_AXIS - 1)
    val tiles = mutableListOf<PageTile>()
    for (y in firstY..lastY) {
        for (x in firstX..lastX) {
            val tileLeft = x * TILE_SIZE
            val tileTop = y * TILE_SIZE
            tiles += PageTile(width, height, tileLeft, tileTop, minOf(TILE_SIZE, width - tileLeft), minOf(TILE_SIZE, height - tileTop))
        }
    }
    // Bound tile memory, including exceptionally large displays. The preview fills any gap.
    val centerX = (left.toLong() + right) / 2
    val centerY = (top.toLong() + bottom) / 2
    return tiles
        .sortedBy { tile ->
            val dx = tile.left + tile.width / 2L - centerX
            val dy = tile.top + tile.height / 2L - centerY
            dx * dx + dy * dy
        }.take(MAX_VISIBLE_TILES)
}

private const val TILE_SIZE = 256
private const val MAX_VISIBLE_TILES = 128
private const val MAX_TILE_AXIS = 11
