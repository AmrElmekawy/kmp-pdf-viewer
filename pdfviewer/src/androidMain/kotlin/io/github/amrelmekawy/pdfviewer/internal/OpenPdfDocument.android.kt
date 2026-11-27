package io.github.amrelmekawy.pdfviewer.internal

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.amrelmekawy.pdfviewer.PdfError
import io.github.amrelmekawy.pdfviewer.PdfSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal actual suspend fun openPdfDocument(
    source: PdfSource,
    cacheDir: CacheDir,
    bypassCache: Boolean,
): PdfDocument =
    openOn(Dispatchers.IO) {
        when (source) {
            is PdfSource.File -> {
                val file = File(source.path)
                if (!file.isFile) throw PdfException(PdfError.NotFound)
                AndroidPdfDocument.open(file)
            }
            // PdfRenderer needs a seekable file descriptor, so the bytes go to a temporary file.
            is PdfSource.Bytes -> {
                val dir = File(cacheDir.libraryDir()).apply { mkdirs() }
                val temp = File.createTempFile("bytes-", ".pdf", dir)
                try {
                    temp.writeBytes(source.bytes)
                } catch (e: Exception) {
                    temp.delete()
                    throw e
                }
                AndroidPdfDocument.open(temp, ownedFile = temp)
            }
            is PdfSource.Remote -> {
                val cached = File(cacheDir.remoteFile(source))
                if (bypassCache) cached.delete()
                val context = cacheDir.platformContext as? Context
                val descriptor =
                    if (!cached.isFile && context != null && Build.VERSION.SDK_INT >= 26) {
                        openProgressiveDescriptor(context, source)
                    } else {
                        null
                    }
                if (descriptor == null) {
                    AndroidPdfDocument.open(downloadPdf(source, cacheDir, bypassCache))
                } else {
                    try {
                        openProgressiveDocument(descriptor)
                    } catch (e: PdfException) {
                        if (e.error !is PdfError.Network) throw e
                        AndroidPdfDocument.open(downloadPdf(source, cacheDir, bypassCache))
                    }
                }
            }
        }
    }

@Composable
internal actual fun rememberCacheDir(): CacheDir {
    val context = LocalContext.current.applicationContext
    return remember(context) { CacheDir(context.cacheDir.absolutePath, context) }
}

private suspend fun openProgressiveDocument(descriptor: ProgressiveDescriptor): AndroidPdfDocument {
    var opened: AndroidPdfDocument? = null
    try {
        return coroutineScope {
            val complete = AtomicBoolean(false)
            val watcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!complete.get()) descriptor.failure.cancel()
                    }
                }
            try {
                AndroidPdfDocument.open(descriptor.descriptor, failure = descriptor.failure).also { opened = it }
            } finally {
                complete.set(true)
                watcher.cancel()
            }
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable) { opened?.close() }
        throw e
    }
}
