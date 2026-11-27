@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.amrelmekawy.pdfviewer.internal

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import io.github.amrelmekawy.pdfviewer.PdfError
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextGetData
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextConcatCTM
import platform.CoreGraphics.CGContextDrawPDFPage
import platform.CoreGraphics.CGContextFillRect
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextScaleCTM
import platform.CoreGraphics.CGContextSetRGBFillColor
import platform.CoreGraphics.CGContextTranslateCTM
import platform.CoreGraphics.CGDataProviderCreateDirect
import platform.CoreGraphics.CGDataProviderDirectCallbacks
import platform.CoreGraphics.CGDataProviderRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGPDFDocumentCreateWithProvider
import platform.CoreGraphics.CGPDFDocumentGetNumberOfPages
import platform.CoreGraphics.CGPDFDocumentGetPage
import platform.CoreGraphics.CGPDFDocumentIsEncrypted
import platform.CoreGraphics.CGPDFDocumentIsUnlocked
import platform.CoreGraphics.CGPDFDocumentRef
import platform.CoreGraphics.CGPDFDocumentRelease
import platform.CoreGraphics.CGPDFPageGetBoxRect
import platform.CoreGraphics.CGPDFPageGetDrawingTransform
import platform.CoreGraphics.CGPDFPageGetRotationAngle
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Big
import platform.CoreGraphics.kCGPDFCropBox
import platform.posix.memcpy

/** Core Graphics renderer for documents backed by a direct-access provider. */
internal class IosProgressivePdfDocument private constructor(
    private val document: CGPDFDocumentRef,
    private val source: IosRandomAccess,
    private val sizes: List<Size>,
) : PdfDocument {
    private val lock = Mutex()
    private var closed = false
    override val pageCount: Int get() = sizes.size

    override fun pageSize(index: Int): Size = sizes[index]

    override suspend fun renderPage(
        index: Int,
        widthPx: Int,
    ): ImageBitmap =
        render(index, PageTile(widthPx, bitmapHeightFor(sizes[index], widthPx), 0, 0, widthPx, bitmapHeightFor(sizes[index], widthPx)))

    override suspend fun renderTile(
        index: Int,
        tile: PageTile,
    ): ImageBitmap = render(index, tile)

    private suspend fun render(
        index: Int,
        tile: PageTile,
    ): ImageBitmap =
        withContext(Dispatchers.Default) {
            lock.withLock {
                if (closed) throw CancellationException("The document is closed.")
                val page =
                    CGPDFDocumentGetPage(document, (index + 1).toULong()) ?: run {
                        source.failure?.let { throw it }
                        throw PdfException(PdfError.InvalidDocument)
                    }
                val colorSpace = CGColorSpaceCreateDeviceRGB()
                val rowBytes = tile.width * PdfRenderLimits.BYTES_PER_PIXEL
                val context =
                    CGBitmapContextCreate(
                        null,
                        tile.width.toULong(),
                        tile.height.toULong(),
                        8u,
                        rowBytes.toULong(),
                        colorSpace,
                        CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value or kCGBitmapByteOrder32Big,
                    )
                try {
                    checkNotNull(context)
                    CGContextSetRGBFillColor(context, 1.0, 1.0, 1.0, 1.0)
                    CGContextFillRect(context, CGRectMake(0.0, 0.0, tile.width.toDouble(), tile.height.toDouble()))
                    CGContextTranslateCTM(context, -tile.left.toDouble(), -(tile.pageHeight - tile.top - tile.height).toDouble())
                    CGContextScaleCTM(
                        context,
                        tile.pageWidth / sizes[index].width.toDouble(),
                        tile.pageHeight / sizes[index].height.toDouble(),
                    )
                    val bounds = CGRectMake(0.0, 0.0, sizes[index].width.toDouble(), sizes[index].height.toDouble())
                    val transform = CGPDFPageGetDrawingTransform(page, kCGPDFCropBox, bounds, 0, true)
                    CGContextConcatCTM(context, transform)
                    CGContextDrawPDFPage(context, page)
                    source.failure?.let { throw it }
                    val pixels = ByteArray(rowBytes * tile.height)
                    val data = checkNotNull(CGBitmapContextGetData(context))
                    pixels.usePinned { memcpy(it.addressOf(0), data, pixels.size.toULong()) }
                    val bitmap = Bitmap()
                    check(
                        bitmap.installPixels(
                            ImageInfo(tile.width, tile.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL),
                            pixels,
                            rowBytes,
                        ),
                    )
                    bitmap.setImmutable()
                    bitmap.asComposeImageBitmap()
                } finally {
                    CGContextRelease(context)
                    CGColorSpaceRelease(colorSpace)
                }
            }
        }

    override suspend fun close() {
        source.close()
        withContext(NonCancellable + Dispatchers.Default) {
            lock.withLock {
                if (!closed) {
                    closed = true
                    CGPDFDocumentRelease(document)
                }
            }
        }
    }

    companion object {
        fun open(source: IosRandomAccess): IosProgressivePdfDocument {
            val ref = StableRef.create(source)
            val provider =
                memScoped {
                    val callbacks = alloc<CGDataProviderDirectCallbacks>()
                    callbacks.version = 0u
                    callbacks.getBytePointer = null
                    callbacks.releaseBytePointer = null
                    callbacks.getBytesAtPosition =
                        staticCFunction { info: COpaquePointer?, buffer: COpaquePointer?, position: Long, count: ULong ->
                            try {
                                val bytes =
                                    info!!.asStableRef<IosRandomAccess>().get().read(
                                        position,
                                        count.coerceAtMost(Int.MAX_VALUE.toULong()).toInt(),
                                    )
                                if (bytes.isNotEmpty()) bytes.usePinned { memcpy(buffer, it.addressOf(0), bytes.size.toULong()) }
                                bytes.size.toULong()
                            } catch (_: Exception) {
                                0uL
                            }
                        }
                    callbacks.releaseInfo = staticCFunction { info: COpaquePointer? -> info?.asStableRef<IosRandomAccess>()?.dispose() }
                    CGDataProviderCreateDirect(ref.asCPointer(), source.size, callbacks.ptr)
                }
            if (provider == null) {
                ref.dispose()
                source.close()
                throw PdfException(PdfError.InvalidDocument)
            }
            val document = CGPDFDocumentCreateWithProvider(provider)
            CGDataProviderRelease(provider)
            try {
                source.failure?.let { throw it }
                if (document == null) throw PdfException(PdfError.InvalidDocument)
                val locked = CGPDFDocumentIsEncrypted(document) && !CGPDFDocumentIsUnlocked(document)
                source.failure?.let { throw it }
                if (locked) throw PdfException(PdfError.PasswordProtected)
                val count = CGPDFDocumentGetNumberOfPages(document).toInt()
                source.failure?.let { throw it }
                if (count <= 0) throw PdfException(PdfError.InvalidDocument)
                val sizes =
                    List(count) { index ->
                        val page =
                            CGPDFDocumentGetPage(document, (index + 1).toULong()) ?: run {
                                source.failure?.let { throw it }
                                throw PdfException(PdfError.InvalidDocument)
                            }
                        val box = CGPDFPageGetBoxRect(page, kCGPDFCropBox)
                        val size = box.useContents { Size(size.width.toFloat(), size.height.toFloat()) }
                        if (CGPDFPageGetRotationAngle(page) % 180 == 0) size else Size(size.height, size.width)
                    }
                source.failure?.let { throw it }
                return IosProgressivePdfDocument(document, source, sizes)
            } catch (e: Exception) {
                CGPDFDocumentRelease(document)
                source.close()
                throw e
            }
        }
    }
}
