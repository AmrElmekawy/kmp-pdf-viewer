package io.github.amrelmekawy.pdfviewer.internal

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi
import io.github.amrelmekawy.pdfviewer.PdfError
import io.github.amrelmekawy.pdfviewer.PdfSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** A seekable descriptor whose reads are translated into HTTP range requests. */
@RequiresApi(Build.VERSION_CODES.O)
internal suspend fun openProgressiveDescriptor(
    context: Context,
    source: PdfSource.Remote,
): ProgressiveDescriptor? =
    coroutineScope {
        val cancellation = HttpConnectionCancellation()
        val probeComplete = AtomicBoolean(false)
        val watcher =
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!probeComplete.get()) cancellation.cancel()
                }
            }
        val range =
            try {
                HttpRangeSource.probe(source, cancellation)
            } finally {
                probeComplete.set(true)
                watcher.cancel()
            } ?: return@coroutineScope null
        val storage = context.getSystemService(StorageManager::class.java) ?: return@coroutineScope null
        val thread = HandlerThread("pdf-range-reader").apply { start() }
        val failure = ProgressiveFailure(range)
        val callback =
            object : ProxyFileDescriptorCallback() {
                override fun onGetSize(): Long = range.size

                override fun onRead(
                    offset: Long,
                    size: Int,
                    data: ByteArray,
                ): Int =
                    try {
                        range.read(offset, data, size)
                    } catch (e: Exception) {
                        val ioError = e as? IOException ?: IOException("Range read failed", e)
                        failure.cause = ioError
                        throw ErrnoException("read", OsConstants.EIO, ioError)
                    }

                override fun onRelease() {
                    range.close()
                    thread.quitSafely()
                }
            }
        try {
            ProgressiveDescriptor(
                storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper)),
                failure,
            )
        } catch (_: IOException) {
            thread.quitSafely()
            null
        } catch (_: UnsupportedOperationException) {
            thread.quitSafely()
            null
        }
    }

internal class ProgressiveFailure(
    private val source: HttpRangeSource,
) {
    @Volatile var cause: IOException? = null

    fun throwIfFailed() {
        cause?.let { throw PdfException(PdfError.Network(null), it) }
    }

    fun cancel() = source.close()
}

internal data class ProgressiveDescriptor(
    val descriptor: ParcelFileDescriptor,
    val failure: ProgressiveFailure,
)
