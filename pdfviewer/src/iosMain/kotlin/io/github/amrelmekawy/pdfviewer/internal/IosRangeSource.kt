@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.amrelmekawy.pdfviewer.internal

import io.github.amrelmekawy.pdfviewer.PdfError
import io.github.amrelmekawy.pdfviewer.PdfSource
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseCancel
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.Foundation.setValue
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.NSObject
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.posix.memcpy

/** Block-based, authenticated random access for Core Graphics' synchronous callbacks. */
internal interface IosRandomAccess {
    val size: Long
    val failure: Exception?

    fun read(
        offset: Long,
        count: Int,
    ): ByteArray

    fun close()
}

internal class IosRangeSource private constructor(
    private val source: PdfSource.Remote,
    override val size: Long,
    private val etag: String,
    private val session: NSURLSession,
    private val delegate: RangeDelegate,
) : IosRandomAccess {
    private val blocks = mutableMapOf<Long, ByteArray>()
    private val order = mutableListOf<Long>()
    override var failure: Exception? = null
        private set

    override fun read(
        offset: Long,
        count: Int,
    ): ByteArray {
        try {
            if (offset < 0 || count < 0) throw PdfException(PdfError.Network(null))
            if (offset >= size) return ByteArray(0)
            val output = ByteArray(minOf(count.toLong(), size - offset).toInt())
            var written = 0
            while (written < output.size) {
                val position = offset + written
                val index = position / BLOCK_SIZE
                val block =
                    blocks[index] ?: fetch(index).also {
                        blocks[index] = it
                        order.add(index)
                        if (order.size > 64) blocks.remove(order.removeAt(0))
                    }
                val within = (position % BLOCK_SIZE).toInt()
                val length = minOf(output.size - written, block.size - within)
                if (length <= 0) throw PdfException(PdfError.Network(null))
                block.copyInto(output, written, within, within + length)
                written += length
            }
            return output
        } catch (e: Exception) {
            failure = e
            throw e
        }
    }

    private fun fetch(index: Long): ByteArray {
        val start = index * BLOCK_SIZE
        val end = minOf(size - 1, start + BLOCK_SIZE - 1)
        val response = request(session, delegate, source, start, end, etag) ?: throw PdfException(PdfError.Network(null))
        if (response.code != 206 ||
            response.etag != etag ||
            response.range != "bytes $start-$end/$size" ||
            response.bytes.size.toLong() != end - start + 1 ||
            response.encoding?.lowercase()?.let { it != "identity" } == true
        ) {
            throw PdfException(PdfError.Network(null))
        }
        return response.bytes
    }

    override fun close() {
        session.invalidateAndCancel()
    }

    companion object {
        private const val BLOCK_SIZE = 64 * 1024L

        suspend fun probe(source: PdfSource.Remote): IosRangeSource? {
            val delegate = RangeDelegate()
            val session =
                NSURLSession.sessionWithConfiguration(
                    NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
                        timeoutIntervalForRequest = PdfRenderLimits.READ_TIMEOUT_MILLIS / 1000.0
                        URLCache = null
                    },
                    delegate,
                    delegateQueue = null,
                )
            try {
                return coroutineScope {
                    val completed = MutableStateFlow(false)
                    val watcher =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                awaitCancellation()
                            } finally {
                                if (!completed.value) session.invalidateAndCancel()
                            }
                        }
                    val response =
                        try {
                            request(session, delegate, source, 0, 0, null)
                        } finally {
                            completed.value = true
                            watcher.cancel()
                        }
                    val tag = response?.etag
                    val length =
                        response?.range?.let {
                            Regex("bytes 0-0/(\\d+)")
                                .matchEntire(it)
                                ?.groupValues
                                ?.get(1)
                                ?.toLongOrNull()
                        }
                    if (response == null ||
                        response.code != 206 ||
                        response.bytes.size != 1 ||
                        tag == null ||
                        tag.startsWith("W/") ||
                        !tag.startsWith('"') ||
                        !tag.endsWith('"') ||
                        length == null ||
                        length <= 0 ||
                        response.encoding?.lowercase()?.let { it != "identity" } == true
                    ) {
                        session.invalidateAndCancel()
                        return@coroutineScope null
                    }
                    try {
                        checkDownloadSize(length)
                    } catch (e: Exception) {
                        session.invalidateAndCancel()
                        throw e
                    }
                    IosRangeSource(source, length, tag, session, delegate)
                }
            } catch (e: CancellationException) {
                session.invalidateAndCancel()
                throw e
            }
        }
    }
}

private data class RangeResponse(
    val code: Int,
    val range: String?,
    val etag: String?,
    val encoding: String?,
    val bytes: ByteArray,
)

private fun request(
    session: NSURLSession,
    delegate: RangeDelegate,
    source: PdfSource.Remote,
    start: Long,
    end: Long,
    etag: String?,
): RangeResponse? {
    val url = NSURL.URLWithString(source.url) ?: return null
    if (url.scheme?.lowercase() !in listOf("http", "https")) return null
    val request =
        NSMutableURLRequest.requestWithURL(url).apply {
            source.headers.forEach { (name, value) -> setValue(value, forHTTPHeaderField = name) }
            setValue("bytes=$start-$end", forHTTPHeaderField = "Range")
            setValue("identity", forHTTPHeaderField = "Accept-Encoding")
            if (etag != null) setValue(etag, forHTTPHeaderField = "If-Range")
        }
    delegate.prepare((end - start + 1).toInt())
    val task = session.dataTaskWithRequest(request)
    task.resume()
    return delegate.await()
}

private class RangeDelegate :
    NSObject(),
    NSURLSessionDataDelegateProtocol {
    private var semaphore = dispatch_semaphore_create(0)
    private var maximum = 0
    private var response: NSHTTPURLResponse? = null
    private var bytes = ByteArray(0)
    private var failed = false

    fun prepare(maximum: Int) {
        semaphore = dispatch_semaphore_create(0)
        this.maximum = maximum
        response = null
        bytes = ByteArray(0)
        failed = false
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        response = didReceiveResponse as? NSHTTPURLResponse
        failed = response?.statusCode != 206L || didReceiveResponse.expectedContentLength > maximum
        completionHandler(if (failed) NSURLSessionResponseCancel else NSURLSessionResponseAllow)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        if (didReceiveData.length > (maximum - bytes.size).toULong()) {
            failed = true
            dataTask.cancel()
        } else {
            bytes += didReceiveData.toByteArray()
        }
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        if (didCompleteWithError != null) failed = true
        dispatch_semaphore_signal(semaphore)
    }

    fun await(): RangeResponse? {
        dispatch_semaphore_wait(semaphore, DISPATCH_TIME_FOREVER)
        val http = response ?: return null
        if (failed) return null

        fun header(name: String): String? =
            http.allHeaderFields.entries
                .firstOrNull {
                    (it.key as? String)?.equals(name, ignoreCase = true) == true
                }?.value as? String
        return RangeResponse(http.statusCode.toInt(), header("Content-Range"), header("ETag"), header("Content-Encoding"), bytes)
    }
}

private fun NSData.toByteArray(): ByteArray =
    ByteArray(length.toInt()).also { target ->
        if (target.isNotEmpty()) target.usePinned { memcpy(it.addressOf(0), bytes, length) }
    }
