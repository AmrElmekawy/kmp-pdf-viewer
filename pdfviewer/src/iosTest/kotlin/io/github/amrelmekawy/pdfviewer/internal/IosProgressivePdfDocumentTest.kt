package io.github.amrelmekawy.pdfviewer.internal

import androidx.compose.ui.graphics.toPixelMap
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IosProgressivePdfDocumentTest {
    @Test
    fun croppedPageMatchesPdfKit() =
        runBlocking {
            val bytes = PdfFixtures.cropped().toByteArray()
            val progressive = IosProgressivePdfDocument.open(MemoryRandomAccess(bytes))
            val ordinary =
                openPdfDocument(
                    io.github.amrelmekawy.pdfviewer.PdfSource
                        .Bytes(bytes),
                    CacheDir(platform.Foundation.NSTemporaryDirectory()),
                    false,
                )
            try {
                assertEquals(ordinary.pageSize(0), progressive.pageSize(0))
                val expected = ordinary.renderPage(0, 300).toPixelMap()
                val actual = progressive.renderPage(0, 300).toPixelMap()
                for (y in listOf(10, 100, 390)) for (x in listOf(10, 100, 290)) assertEquals(expected[x, y], actual[x, y])
            } finally {
                progressive.close()
                ordinary.close()
            }
        }

    @Test
    fun rotatedPageMatchesPdfKit() =
        runBlocking {
            val bytes = PdfFixtures.rotated().toByteArray()
            val progressive = IosProgressivePdfDocument.open(MemoryRandomAccess(bytes))
            val ordinary =
                openPdfDocument(
                    io.github.amrelmekawy.pdfviewer.PdfSource
                        .Bytes(bytes),
                    CacheDir(platform.Foundation.NSTemporaryDirectory()),
                    false,
                )
            try {
                assertEquals(ordinary.pageSize(0), progressive.pageSize(0))
                val expected = ordinary.renderPage(0, 300).toPixelMap()
                val actual = progressive.renderPage(0, 300).toPixelMap()
                for (y in listOf(10, 100, 190)) for (x in listOf(10, 100, 290)) assertEquals(expected[x, y], actual[x, y])
            } finally {
                progressive.close()
                ordinary.close()
            }
        }

    @Test
    fun directProviderMatchesPdfKitPageAndTilePixels() =
        runBlocking {
            val bytes = PdfFixtures.multiPage(1).toByteArray()
            val source = MemoryRandomAccess(bytes)
            val progressive = IosProgressivePdfDocument.open(source)
            val ordinary =
                openPdfDocument(
                    io.github.amrelmekawy.pdfviewer.PdfSource
                        .Bytes(bytes),
                    CacheDir(platform.Foundation.NSTemporaryDirectory()),
                    false,
                )
            try {
                assertEquals(ordinary.pageSize(0), progressive.pageSize(0))
                val expected = ordinary.renderPage(0, 400).toPixelMap()
                val actual = progressive.renderPage(0, 400).toPixelMap()
                val tile = progressive.renderTile(0, PageTile(400, 600, 0, 300, 200, 300)).toPixelMap()
                for (y in listOf(10, 100, 290)) {
                    for (x in listOf(10, 100, 190)) {
                        assertEquals(expected[x, y], actual[x, y])
                        assertEquals(expected[x, y + 300], tile[x, y])
                    }
                }
                assertTrue(source.reads > 0)
            } finally {
                progressive.close()
                ordinary.close()
            }
            assertTrue(source.closed)
        }

    private class MemoryRandomAccess(
        private val bytes: ByteArray,
    ) : IosRandomAccess {
        override val size: Long get() = bytes.size.toLong()
        override val failure: Exception? get() = null
        var reads = 0
        var closed = false

        override fun read(
            offset: Long,
            count: Int,
        ): ByteArray {
            reads++
            val start = offset.toInt().coerceAtMost(bytes.size)
            return bytes.copyOfRange(start, minOf(bytes.size, start + count))
        }

        override fun close() {
            closed = true
        }
    }
}
