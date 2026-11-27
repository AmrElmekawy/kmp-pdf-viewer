@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.amrelmekawy.pdfviewer.internal

import io.github.amrelmekawy.pdfviewer.PdfError
import io.github.amrelmekawy.pdfviewer.PdfSource
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.posix.AF_INET
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.read
import platform.posix.shutdown
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.write
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Tests real NSURLSession reads against a deliberately changing or stalled local server. */
class IosRangeFailureIntegrationTest {
    @Test
    fun changedEntityTagFailsTheRead() =
        runBlocking {
            val server = RangeServer(stallSecondRequest = false)
            try {
                val source = assertNotNull(IosRangeSource.probe(PdfSource.Remote(server.url)))
                try {
                    val error = runCatching { source.read(0, 100) }.exceptionOrNull()
                    assertEquals(PdfError.Network(null), assertIs<PdfException>(error).error)
                } finally {
                    source.close()
                }
            } finally {
                server.dispose()
            }
        }

    @Test
    fun closingSourceUnblocksAStalledRead() =
        runBlocking {
            val server = RangeServer(stallSecondRequest = true)
            try {
                val source = assertNotNull(IosRangeSource.probe(PdfSource.Remote(server.url)))
                val result = async(Dispatchers.Default) { runCatching { source.read(0, 100) } }
                withTimeout(10_000) { server.stalled.await() }
                source.close()
                assertTrue(withTimeout(10_000) { result.await() }.isFailure)
            } finally {
                server.dispose()
            }
        }

    private class RangeServer(
        stallSecondRequest: Boolean,
    ) {
        private val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) }
        val stalled = CompletableDeferred<Unit>()
        private val release = CompletableDeferred<Unit>()
        val url: String
        private val worker: kotlinx.coroutines.Job

        init {
            val port =
                memScoped {
                    val address = alloc<sockaddr_in>()
                    address.sin_len = sizeOf<sockaddr_in>().toUByte()
                    address.sin_family = AF_INET.toUByte()
                    address.sin_port = 0u
                    address.sin_addr.s_addr = 0x0100007fu
                    check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().toUInt()) == 0)
                    val length = alloc<socklen_tVar>()
                    length.value = sizeOf<sockaddr_in>().toUInt()
                    check(getsockname(listener, address.ptr.reinterpret(), length.ptr) == 0)
                    val networkPort = address.sin_port.toInt()
                    ((networkPort and 0xff) shl 8) or (networkPort shr 8)
                }
            check(listen(listener, 8) == 0)
            url = "http://127.0.0.1:$port/test.pdf"
            worker =
                kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
                    var requestCount = 0
                    while (true) {
                        val client = accept(listener, null, null)
                        if (client < 0) break
                        try {
                            val input = ByteArray(8192)
                            val count = input.usePinned { read(client, it.addressOf(0), input.size.toULong()) }.toInt()
                            if (count <= 0) continue
                            val match = Regex("(?im)^Range: bytes=(\\d+)-(\\d+)\\r?$").find(input.decodeToString(0, count)) ?: continue
                            val start = match.groupValues[1].toInt()
                            val end = match.groupValues[2].toInt()
                            requestCount++
                            if (requestCount > 1 && stallSecondRequest) {
                                stalled.complete(Unit)
                                release.await()
                                continue
                            }
                            val tag = if (requestCount == 1) "stable" else "changed"
                            val header =
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes $start-$end/131072\r\n" +
                                    "ETag: \"$tag\"\r\nContent-Length: ${end - start + 1}\r\n" +
                                    "Connection: close\r\n\r\n"
                            val reply = header.encodeToByteArray() + ByteArray(end - start + 1)
                            reply.usePinned { write(client, it.addressOf(0), reply.size.toULong()) }
                        } finally {
                            close(client)
                        }
                    }
                }
        }

        suspend fun dispose() {
            release.complete(Unit)
            shutdown(listener, SHUT_RDWR)
            close(listener)
            worker.join()
        }
    }
}
