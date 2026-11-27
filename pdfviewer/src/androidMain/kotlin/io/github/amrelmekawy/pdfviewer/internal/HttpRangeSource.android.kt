package io.github.amrelmekawy.pdfviewer.internal

import io.github.amrelmekawy.pdfviewer.PdfSource
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A bounded, identity-checked HTTP random-access source. Calls are made on a worker thread. */
internal class HttpRangeSource private constructor(
    private val source: PdfSource.Remote,
    val size: Long,
    private val etag: String,
) {
    private val cancellation = HttpConnectionCancellation()
    private val blocks =
        object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > 64
        }

    @Synchronized
    fun read(
        offset: Long,
        destination: ByteArray,
        count: Int,
    ): Int {
        if (offset < 0 || count < 0 || count > destination.size) throw IOException("Invalid read")
        if (offset >= size) return 0
        val total = minOf(count.toLong(), size - offset).toInt()
        var written = 0
        while (written < total) {
            val position = offset + written
            val blockIndex = position / BLOCK_SIZE
            val block = blocks[blockIndex] ?: fetch(blockIndex).also { blocks[blockIndex] = it }
            val within = (position % BLOCK_SIZE).toInt()
            val amount = minOf(total - written, block.size - within)
            if (amount <= 0) throw IOException("Short range response")
            block.copyInto(destination, written, within, within + amount)
            written += amount
        }
        return total
    }

    private fun fetch(index: Long): ByteArray {
        val start = index * BLOCK_SIZE
        val end = minOf(size - 1, start + BLOCK_SIZE - 1)
        val connection = connection(source, start, end)
        try {
            cancellation.attach(connection)
            connection.setRequestProperty("If-Range", etag)
            if (connection.responseCode != 206 ||
                connection.getHeaderField("ETag") != etag ||
                connection.getHeaderField("Content-Range") != "bytes $start-$end/$size" ||
                connection.contentLengthLong != end - start + 1 ||
                connection.getHeaderField("Content-Encoding")?.lowercase()?.let { it != "identity" } == true
            ) {
                throw IOException("Invalid range response")
            }
            return connection.inputStream.use { input ->
                val result = ByteArray((end - start + 1).toInt())
                var read = 0
                while (read < result.size) {
                    val n = input.read(result, read, result.size - read)
                    if (n < 0) throw IOException("Short range response")
                    read += n
                }
                result
            }
        } finally {
            cancellation.detach(connection)
            connection.disconnect()
        }
    }

    fun close() = cancellation.cancel()

    companion object {
        private const val BLOCK_SIZE = 64 * 1024L

        /** Returns null when range access or an entity validator is unavailable. */
        fun probe(
            source: PdfSource.Remote,
            cancellation: HttpConnectionCancellation = HttpConnectionCancellation(),
        ): HttpRangeSource? {
            val connection =
                try {
                    connection(source, 0, 0)
                } catch (_: IOException) {
                    return null
                }
            try {
                cancellation.attach(connection)
                if (connection.responseCode != 206) return null
                val etag = connection.getHeaderField("ETag") ?: return null
                if (etag.startsWith("W/") || !etag.startsWith('"') || !etag.endsWith('"')) return null
                val range = connection.getHeaderField("Content-Range") ?: return null
                val length =
                    Regex("bytes 0-0/(\\d+)")
                        .matchEntire(range)
                        ?.groupValues
                        ?.get(1)
                        ?.toLongOrNull() ?: return null
                if (length <= 0 ||
                    connection.contentLengthLong != 1L ||
                    connection.getHeaderField("Content-Encoding")?.lowercase()?.let { it != "identity" } == true
                ) {
                    return null
                }
                checkDownloadSize(length)
                return HttpRangeSource(source, length, etag)
            } catch (_: IOException) {
                return null
            } finally {
                cancellation.detach(connection)
                connection.disconnect()
            }
        }

        private fun connection(
            source: PdfSource.Remote,
            start: Long,
            end: Long,
        ): HttpURLConnection {
            val url = URL(source.url)
            if (url.protocol != "http" && url.protocol != "https") throw IOException("Unsupported URL")
            return (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = PdfRenderLimits.CONNECT_TIMEOUT_MILLIS
                readTimeout = PdfRenderLimits.READ_TIMEOUT_MILLIS
                source.headers.forEach { (name, value) -> setRequestProperty(name, value) }
                setRequestProperty("Range", "bytes=$start-$end")
                setRequestProperty("Accept-Encoding", "identity")
            }
        }
    }
}

/** Allows another thread to interrupt the active blocking request when its owner is closed. */
internal class HttpConnectionCancellation {
    private val lock = Any()
    private var active: HttpURLConnection? = null
    private var cancelled = false

    fun attach(connection: HttpURLConnection) {
        synchronized(lock) {
            if (cancelled) throw IOException("Request cancelled")
            active = connection
        }
    }

    fun detach(connection: HttpURLConnection) {
        synchronized(lock) { if (active === connection) active = null }
    }

    fun cancel() {
        val current =
            synchronized(lock) {
                cancelled = true
                active.also { active = null }
            }
        current?.disconnect()
    }
}
