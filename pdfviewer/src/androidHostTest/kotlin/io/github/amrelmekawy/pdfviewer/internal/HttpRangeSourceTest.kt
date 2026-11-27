package io.github.amrelmekawy.pdfviewer.internal

import com.sun.net.httpserver.HttpServer
import io.github.amrelmekawy.pdfviewer.PdfSource
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HttpRangeSourceTest {
    @Test
    fun closingInterruptsAnInFlightRangeRequest() {
        val bodyStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("ETag", "\"stable\"")
            exchange.responseHeaders.add("Content-Range", "bytes 0-0/1")
            exchange.sendResponseHeaders(206, 1)
            if (exchange.requestHeaders.getFirst("If-Range") != null) {
                bodyStarted.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            runCatching { exchange.responseBody.use { it.write(byteArrayOf(1)) } }
        }
        server.start()
        try {
            val range = assertNotNull(HttpRangeSource.probe(PdfSource.Remote("http://127.0.0.1:${server.address.port}/")))
            val worker = thread { runCatching { range.read(0, ByteArray(1), 1) } }
            assertEquals(true, bodyStarted.await(3, TimeUnit.SECONDS))
            val closer = thread { range.close() }
            worker.join(3_000)
            closer.join(3_000)
            assertEquals(false, worker.isAlive, "read should stop when source closes")
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test
    fun readsOnlyRequiredBlocksAndCachesThem() {
        val bytes = ByteArray(150_000) { (it % 251).toByte() }
        var requests = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests++
            assertEquals("Bearer secret", exchange.requestHeaders.getFirst("Authorization"))
            val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(exchange.requestHeaders.getFirst("Range"))!!
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt()
            val body = bytes.copyOfRange(start, end + 1)
            exchange.responseHeaders.add("ETag", "\"stable\"")
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${bytes.size}")
            exchange.sendResponseHeaders(206, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val source = PdfSource.Remote("http://127.0.0.1:${server.address.port}/", mapOf("Authorization" to "Bearer secret"))
            val range = assertNotNull(HttpRangeSource.probe(source))
            val result = ByteArray(20)
            assertEquals(20, range.read(65_530, result, result.size))
            assertContentEquals(bytes.copyOfRange(65_530, 65_550), result)
            assertEquals(3, requests)
            range.read(65_530, result, result.size)
            assertEquals(3, requests)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unsupportedRangeFallsBack() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 1)
            exchange.responseBody.use { it.write(byteArrayOf(1)) }
        }
        server.start()
        try {
            assertNull(HttpRangeSource.probe(PdfSource.Remote("http://127.0.0.1:${server.address.port}/")))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun changedEntityIsRejected() {
        var requests = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests++
            exchange.responseHeaders.add("ETag", if (requests == 1) "\"old\"" else "\"new\"")
            exchange.responseHeaders.add("Content-Range", "bytes 0-0/1")
            exchange.sendResponseHeaders(206, 1)
            exchange.responseBody.use { it.write(byteArrayOf(1)) }
        }
        server.start()
        try {
            val range = assertNotNull(HttpRangeSource.probe(PdfSource.Remote("http://127.0.0.1:${server.address.port}/")))
            assertFailsWith<IOException> { range.read(0, ByteArray(1), 1) }
        } finally {
            server.stop(0)
        }
    }
}
