package io.github.amrelmekawy.pdfviewer.internal

import androidx.compose.ui.geometry.Rect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PageTileTest {
    @Test
    fun unzoomedPageNeedsNoTiles() {
        assertTrue(visibleTiles(ZoomBounds(500f, 500f, 500f, 500f), ZoomTransform()).isEmpty())
    }

    @Test
    fun visibleTilesFollowPanAndStayInsidePage() {
        val bounds = ZoomBounds(256f, 256f, 256f, 256f)
        val left = visibleTiles(bounds, ZoomTransform(2f, 128f, 128f))
        val right = visibleTiles(bounds, ZoomTransform(2f, -128f, -128f))
        assertEquals(listOf(PageTile(512, 512, 0, 0, 256, 256)), left)
        assertEquals(listOf(PageTile(512, 512, 256, 256, 256, 256)), right)
    }

    @Test
    fun clipSelectsOnlyTheVisiblePartOfATallPage() {
        val bounds = ZoomBounds(256f, 1024f, 256f, 1024f)
        val tiles = visibleTiles(bounds, ZoomTransform(2f), Rect(0f, 0f, 256f, 256f))
        assertTrue(tiles.isNotEmpty())
        assertTrue(tiles.all { it.top < 768 })
        assertTrue(tiles.none { it.top >= 768 })
    }

    @Test
    fun pathologicalViewportDoesNotEnumerateAnUnboundedTileGrid() {
        val bounds = ZoomBounds(1000000f, 1000000f, 1000000f, 1000000f)
        val tiles = visibleTiles(bounds, ZoomTransform(2f))
        assertTrue(tiles.size <= 121)
    }

    @Test
    fun edgeTilesAndMemoryAreBounded() {
        val tiles = visibleTiles(ZoomBounds(10000f, 10000f, 501f, 499f), ZoomTransform(2f))
        assertTrue(tiles.size <= 128)
        assertTrue(tiles.all { it.left + it.width <= it.pageWidth && it.top + it.height <= it.pageHeight })
        assertTrue(tiles.any { it.width < 256 || it.height < 256 })
    }
}
