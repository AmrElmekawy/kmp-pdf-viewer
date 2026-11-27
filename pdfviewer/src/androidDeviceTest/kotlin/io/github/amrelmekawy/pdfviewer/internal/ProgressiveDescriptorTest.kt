package io.github.amrelmekawy.pdfviewer.internal

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.amrelmekawy.pdfviewer.PdfSource
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import android.graphics.pdf.PdfDocument as PdfWriter

@RunWith(AndroidJUnit4::class)
class ProgressiveDescriptorTest {
    @Test
    fun nativeRendererReadsThroughRangeProxy() =
        runBlocking {
            assumeTrue(Build.VERSION.SDK_INT >= 26)
            val writer = PdfWriter()
            val page = writer.startPage(PdfWriter.PageInfo.Builder(200, 300, 1).create())
            page.canvas.drawText("hello", 20f, 20f, android.graphics.Paint())
            writer.finishPage(page)
            val bytes = ByteArrayOutputStream().also { writer.writeTo(it) }.toByteArray()
            writer.close()
            val server = ServerSocket(0)
            val requests = AtomicInteger()
            val serving =
                thread(isDaemon = true) {
                    while (!server.isClosed) {
                        val client =
                            try {
                                server.accept()
                            } catch (_: Exception) {
                                break
                            }
                        client.use { socket ->
                            val reader = socket.getInputStream().bufferedReader()
                            var range: String? = null
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
                            }
                            val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range ?: "") ?: return@use
                            val start = match.groupValues[1].toInt()
                            val end = match.groupValues[2].toInt()
                            requests.incrementAndGet()
                            val output = socket.getOutputStream()
                            val header =
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes $start-$end/${bytes.size}\r\n" +
                                    "ETag: \"stable\"\r\nContent-Length: ${end - start + 1}\r\n" +
                                    "Connection: close\r\n\r\n"
                            output.write(header.toByteArray())
                            output.write(bytes, start, end - start + 1)
                            output.flush()
                        }
                    }
                }
            try {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val descriptor =
                    assertNotNull(openProgressiveDescriptor(context, PdfSource.Remote("http://127.0.0.1:${server.localPort}/file.pdf")))
                val document = AndroidPdfDocument.open(descriptor.descriptor, failure = descriptor.failure)
                try {
                    assertEquals(1, document.pageCount)
                    assertEquals(200, document.renderPage(0, 200).width)
                    assertTrue(requests.get() >= 2)
                } finally {
                    document.close()
                }
            } finally {
                server.close()
                serving.join(2000)
            }
        }
}
