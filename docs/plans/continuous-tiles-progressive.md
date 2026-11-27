# Continuous scrolling, tiled rendering, and progressive loading

This plan records the implementation and verification approach for the Android and iOS viewer. It excludes Desktop and Web. The existing horizontal and vertical pagers remain the default; features must not silently change existing source behavior. The original Compose function signature remains available; continuous scrolling is exposed by an additional overload. Review and update the API dumps and check binary compatibility.

## Phase 0 — Design and API discovery

- Use [pdfmp](https://github.com/dshatz/pdfmp) as a behavioral reference for continuous document layout, visible tile rendering and range loading. The existing viewer uses platform-native renderers and need not copy pdfmp's PDFium backend.
- Compose [LazyColumn](https://developer.android.com/develop/ui/compose/lists) and `LazyListState` support lazy layout and programmatic item navigation.
- Android's [PdfRenderer.Page.render](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer.Page#render(android.graphics.Bitmap,%20android.graphics.Rect,%20android.graphics.Matrix,%20int)) accepts a transform for rendering page regions. [StorageManager.openProxyFileDescriptor](https://developer.android.com/reference/android/os/storage/StorageManager#openProxyFileDescriptor(int,%20android.os.ProxyFileDescriptorCallback,%20android.os.Handler)) provides seekable proxy reads only from API 26.
- On iOS, PDFKit/Core Graphics render pages into graphics contexts. [CGDataProviderDirectCallbacks](https://developer.apple.com/documentation/coregraphics/cgdataproviderdirectcallbacks) provides position-based reads to the progressive Core Graphics renderer; PDFKit is retained for complete local files.
- Follow HTTP [range request semantics](https://www.rfc-editor.org/rfc/rfc9110.html#name-range-requests) and validate the actual response and entity consistency; do not infer support solely from advertised headers.

## Phase 1 — Continuous vertical scrolling

- Add an opt-in continuous mode with a `LazyColumn`; size each page to the available width using its own aspect ratio. Preserve existing paged orientations, spacing, reverse layout, initial page, page state and programmatic navigation. Add trailing space when needed to navigate to a short last page.
- Keep scrolling and zoom gestures coordinated for every visible page. Pass the actual visible item rectangle to the tile selector. Keep enough preview cache entries for visible short pages while retaining a byte budget.
- Verify with mixed page sizes, simultaneous visible pages, gesture navigation, short last pages, initial page, layout switching, reverse layout and `scrollToPage`. Avoid using a fixed pager-sized item or assuming all pages have the same size.

## Phase 2 — Tiled rendering

- Render a low-resolution full-page preview, then generate tiles intersecting the clipped viewport at the current zoom. Prioritize visible tiles, debounce high-resolution work, cancel stale requests and bound the number of retained tiles. Render cropped tiles with the platform's native transform and reuse page locking and close semantics.
- Keep at most the active zoomed continuous page's tiles; document the tile memory allowance separately from the existing preview cache. Restore the preview when zoom returns to normal.
- Verify tile geometry, pan/zoom and viewport clipping, page edges, rotation and pixel alignment against whole-page rendering on Android and iOS. Test cancellation and memory bounds. Do not render the entire page at arbitrarily high zoom or assume the two platforms use the same coordinate origin.

## Phase 3 — Progressive remote loading

- On Android 26+ and iOS, probe range support and a strong entity validator; provide seekable, bounded block reads to `PdfRenderer` through a proxy file descriptor or to Core Graphics through a direct data provider. Preserve request headers and enforce the existing size limit. Validate every partial response and surface read failures; clean up descriptors, workers and HTTP resources on cancellation, retry and close.
- Fall back to the existing full download and disk cache where a safe random-access source is unavailable, including Android API 24–25 or servers without acceptable range/validator behavior. Use the existing full-download path on either platform whenever the probe cannot establish safe random access.
- Verify valid partial responses, repeated reads/cache hits, absent ranges, malformed or short responses, changing validators, credentials, size limits, cancellation, errors after opening and cleanup. Never serve bytes from different document versions as one file.

## Final verification

- Run the relevant Android host/device and iOS simulator tests, lint, API validation and the repository's full `check` where the toolchain and devices permit. Exercise a large remote PDF through a range-capable test server and a non-range server.
- Check that source compatibility, byte and tile budgets, lifecycle cleanup and documented platform fallbacks match the actual implementation. Record any checks that cannot run and any remaining platform gaps rather than claiming parity without evidence.
