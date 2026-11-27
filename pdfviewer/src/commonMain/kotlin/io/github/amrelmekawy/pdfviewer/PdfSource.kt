package io.github.amrelmekawy.pdfviewer

/**
 * Where a PDF document comes from.
 *
 * Pass a source to [rememberPdfViewerState]. When the source changes (by `equals`),
 * the old document is closed and the new one is opened.
 */
public sealed interface PdfSource {
    /**
     * A PDF file on the device, given by its absolute [path].
     *
     * The library only reads the file; it never modifies or deletes it.
     * Compared by value, so building it inline during recomposition does not reopen the document.
     */
    public data class File(
        val path: String,
    ) : PdfSource

    /**
     * A PDF held in memory.
     *
     * Compared by **identity**, not by content: pass the same [Bytes] instance (or remember it)
     * to keep the document open across recompositions. The library never modifies [bytes],
     * and the caller must not modify them while the document is shown.
     */
    public class Bytes(
        public val bytes: ByteArray,
    ) : PdfSource {
        override fun toString(): String = "Bytes(size=${bytes.size})"
    }

    /**
     * A PDF loaded over HTTP(S) from [url], sending [headers] with each request.
     *
     * On iOS and Android 26+, servers that support byte ranges and provide a strong ETag
     * are read progressively using a bounded in-memory block cache. Opening reads page
     * sizes eagerly, which may fetch metadata for pages outside the viewport. No complete
     * disk copy is kept for progressive sources.
     *
     * Android 24–25 and servers without suitable range responses or a strong ETag use a full
     * download cached on disk per URL and header set. [PdfViewerState.reload] bypasses any
     * existing disk copy. Closing the document cancels active network access; cancellation
     * of an individual offscreen render may wait for the read timeout.
     *
     * Compared by value. [toString] omits header values, which often hold credentials.
     */
    public data class Remote(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
    ) : PdfSource {
        override fun toString(): String = "Remote(url=$url, headers=${headers.keys})"
    }
}
