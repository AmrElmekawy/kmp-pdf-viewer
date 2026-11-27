@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.amrelmekawy.pdfviewer.internal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import io.github.amrelmekawy.pdfviewer.PdfSource
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSTemporaryDirectory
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
import kotlin.test.assertTrue

/** Exercises the real NSURLSession, HTTP range source, provider, and renderer together. */
class IosRangeIntegrationTest {
    @Test
    fun rendersPdfThroughHttpRanges() =
        runBlocking {
            val bytes = PdfFixtures.multiPage(1).toByteArray()
            val socket = socket(AF_INET, SOCK_STREAM, 0)
            check(socket >= 0)
            val port =
                memScoped {
                    val address = alloc<sockaddr_in>()
                    address.sin_len = sizeOf<sockaddr_in>().toUByte()
                    address.sin_family = AF_INET.toUByte()
                    address.sin_port = 0u
                    address.sin_addr.s_addr = 0x0100007fu // 127.0.0.1 in network byte order on iOS.
                    check(bind(socket, address.ptr.reinterpret(), sizeOf<sockaddr_in>().toUInt()) == 0)
                    val length = alloc<socklen_tVar>()
                    length.value = sizeOf<sockaddr_in>().toUInt()
                    check(getsockname(socket, address.ptr.reinterpret(), length.ptr) == 0)
                    val networkPort = address.sin_port.toInt()
                    ((networkPort and 0xff) shl 8) or (networkPort shr 8)
                }
            check(listen(socket, 8) == 0)
            var requests = 0
            val server =
                launch(Dispatchers.Default) {
                    while (true) {
                        val client = accept(socket, null, null)
                        if (client < 0) break
                        try {
                            val input = ByteArray(8192)
                            val count = input.usePinned { read(client, it.addressOf(0), input.size.toULong()) }.toInt()
                            if (count <= 0) continue
                            val headers = input.decodeToString(0, count)
                            val range = Regex("(?im)^Range: bytes=(\\d+)-(\\d+)\\r?$").find(headers) ?: continue
                            val start = range.groupValues[1].toInt()
                            val end = range.groupValues[2].toInt()
                            requests++
                            val header =
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes $start-$end/${bytes.size}\r\n" +
                                    "ETag: \"stable\"\r\nContent-Length: ${end - start + 1}\r\n" +
                                    "Connection: close\r\n\r\n"
                            val reply = header.encodeToByteArray() + bytes.copyOfRange(start, end + 1)
                            reply.usePinned { write(client, it.addressOf(0), reply.size.toULong()) }
                        } finally {
                            close(client)
                        }
                    }
                }
            try {
                val source = PdfSource.Remote("http://127.0.0.1:$port/test.pdf")
                val document = openPdfDocument(source, CacheDir(NSTemporaryDirectory()), bypassCache = true)
                try {
                    assertTrue(document is IosProgressivePdfDocument)
                    val pixels = document.renderPage(0, 400).toPixelMap()
                    assertEquals(Color.Black, pixels[10, 10])
                    assertEquals(Color.White, pixels[390, 590])
                    assertTrue(requests >= 2)
                } finally {
                    document.close()
                }
            } finally {
                shutdown(socket, SHUT_RDWR)
                close(socket)
                server.join()
            }
        }
}
