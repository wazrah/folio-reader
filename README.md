# Folio — a Kindle-style PDF & EPUB reader for foldables

Folio is a calm, paper-like PDF and EPUB reader for Android, built for the **Samsung Galaxy Z Fold**.
On the narrow cover screen it shows one page; unfold the phone and it opens like a book,
with two pages side by side and a page curl that follows your finger.

It uses Android's built-in PDF engine, so it has no third-party PDF library, no ads, no account
and **no internet permission**: everything stays on the phone.

<p>
  <img src="docs/two-pages.jpg" width="49%" alt="Two-page spread on the unfolded screen">
  <img src="docs/page-curl.jpg" width="49%" alt="Page curl turning over the spine">
</p>

## Features

- **Calm design.** A sage / moss / mist / ivory / sand palette, soft rounded cards, pill buttons,
  thin line icons and a matching dark mode, all drawn in code (`Calm.kt`) without extra libraries.
- **Paper colours.** White, Ivory, Kindle, Mist, Illume, Sand, Sepia and Night, plus a Custom tone with
  Warmth and Dim sliders. Pages are re-coloured at draw time (white → paper, black → ink), so
  scanned PDFs take on the tone too. Optional e-ink grayscale and paper texture.
- **Book pages or continuous scroll.**
- **Pages side by side:** Auto (two pages when unfolded, one when folded), One, Two, or **Mix**.
  Mix shows one big page with the facing page peeking in: tap the side to slide across, tap
  again to turn to the next pair.
- **Real page curl.** Drag from a corner to peel it, or from the middle of the edge to turn the
  whole page. With two pages open, the right page lifts over the spine and the next page is on
  its back. Taps and volume keys can curl, slide, or turn instantly (e-ink style).
- **EPUB books** (EPUB 2 and 3, reflowable and fixed-layout): font size, Publisher / Serif / Sans,
  line spacing and margins; pages or scroll; two columns like an open book when unfolded; the same
  page curl; table of contents; footnote links with "back to where I was"; the book's own title and
  cover in the library. DRM-protected EPUBs are refused with a clear message.
- **Password-protected PDFs** (including AES-256). Tick "Remember password" and the password is
  encrypted with an AES-GCM key held in the Android Keystore, so the book opens straight away
  next time.
- **Remembers your place** in every book, down to the spot on the page and which side of a
  Mix spread you were on, including after folding or unfolding.
- **Trim white margins.** Even and odd pages are measured separately, so the gutter of a printed
  book doesn't waste space.
- **Right-to-left page order** for Arabic books, optional cover page on its own.
- Tap zones (left/right to turn, middle for the menu), volume keys and Bluetooth page turners,
  pinch and double-tap zoom with sharp re-rendering, page slider and "go to page".
- **Open with Folio** from Files, email, WhatsApp, etc. The PDF is copied into the app's private
  library, so it can always be reopened.

<p>
  <img src="docs/mix.jpg" width="32%" alt="Mix layout">
  <img src="docs/settings.jpg" width="32%" alt="Reading settings">
  <img src="docs/password.jpg" width="17%" alt="Password prompt">
  <img src="docs/library.jpg" width="17%" alt="Library">
</p>

## Requirements

- Android 15 (API 35) or newer. Password-protected PDFs rely on `PdfRenderer` + `LoadParams`,
  which arrived in Android 15. The Galaxy Z Fold 7 ships with Android 16.

## Install

Build the APK (below) or grab one from Releases if available, copy it to the phone and open it.
If Samsung blocks the install, turn off **Auto Blocker** (Settings → Security and privacy) for
the install and allow your file manager to *install unknown apps*.

## Build

You need JDK 17 and the Android SDK (platform 35).

```bash
./gradlew assembleRelease
# -> app/build/outputs/apk/release/app-release.apk
```

The release build is signed with the local debug key so it installs directly; use your own
signing config before publishing anywhere.

## Project layout

| File | What it does |
| --- | --- |
| `LibraryActivity.kt` | Library grid, importing PDFs and EPUBs (picker, Open with, Share) |
| `ReaderActivity.kt` | Reader screen: password prompt, toolbar, "Aa" settings panel |
| `ReaderView.kt` | The page surface: layouts, gestures, zoom, rendering cache, page turns |
| `PageCurl.kt` | Geometry of the page curl |
| `EpubBook.kt` | EPUB parser: container, OPF, spine, NAV/NCX table of contents, cover, DRM check |
| `EpubView.kt` | EPUB page surface: WebView with CSS-column pagination, gestures, links, chapters |
| `EpubReaderActivity.kt` | EPUB reader screen: text settings, contents, progress |
| `TurnOverlay.kt` | Curl / slide animation between snapshots of two screens (used for EPUB) |
| `PdfDoc.kt` | Wrapper around Android's `PdfRenderer` (one render thread), margin detection |
| `Store.kt` | Library index, settings, Keystore-encrypted passwords |
| `Themes.kt` | Paper colour presets |
| `Calm.kt` | Design kit: colours, type, line icons, buttons, toggles, tabs, dialogs, notifications |
