# Folio

**A calm, Kindle-style PDF and EPUB reader for Android foldables.**

Folio is built for the Samsung Galaxy Z Fold. On the narrow cover screen it shows one page. Unfold
the phone and it opens like a book: two pages side by side, and a page curl that follows your
finger. It has no ads, no account and **no internet permission**, so your books never leave the
phone.

<p align="center">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/unfolded-two-pages.jpg" width="370" alt="Two pages side by side on the unfolded Galaxy Z Fold">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/unfolded-page-curl.jpg" width="370" alt="The page curl lifting the right-hand page">
</p>

## What it does

### Reads like paper
- **Paper colours:** White, Ivory, Kindle, Mist, Illume, Sand, Sepia and Night, plus a Custom tone
  with Warmth and Dim sliders, for PDFs and EPUBs alike. Scanned PDFs take on the tone too.
- **E-ink look** (grayscale) and an optional **paper texture**.
- **Book pages or continuous scroll.**

### Made for the fold
- **Pages side by side:** Auto (one page folded, two unfolded), One, Two, or **Folio mode**.
- **Folio mode** shows one big page with the facing page peeking in. Tap the side to slide across
  to it, and tap again to turn to the next pair.
- **A real page curl.** Drag from a corner to peel it, or from the middle of the edge to turn the
  whole page; the next page is printed on its back. Taps and volume keys can curl, slide, or
  turn instantly.
- Folding or unfolding keeps your exact place.

<p align="center">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/unfolded-folio-mode.jpg" width="370" alt="Folio mode: one big page with the next page peeking in">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/unfolded-epub.jpg" width="370" alt="An EPUB in two columns on the unfolded screen">
</p>

### Less white, more text
- **White margins: Keep, Trim or Tight**, set per book. Trim cuts the blank paper around the text.
  Tight also removes running headers, page numbers and footers, so the text grows as large as
  the screen allows, especially in Folio mode.
- Even and odd pages are measured separately, so a printed book's gutter doesn't waste space.

### PDFs as text
- **Text,** next to Book pages and Continuous in "Aa", shows the words of a PDF laid out again for the
  screen, at your text size, font, spacing and margins: one or two pages side by side, or one long page.
- Paragraphs are put back together, and running headers, footers and page numbers are left out.
- **Photos and charts** sit in the text, scaled down. The round button on the corner enlarges them.
- **Footnotes** stay out of the reading. A small **?** stands where the number was; tap it to read the note.
- **Contents pages** keep one entry to a line, with the dots cut to fit and the page number at the end.
- **Two page numberings:** the text has its own pages, with the real PDF page beside them. Tap the
  number to switch which one leads. The page selector takes either.
- Switching between Book pages and Text stays at the same words, and each book remembers its view.
- **Tables** show as printed, scaled to the width of the text and in the colour of your paper; the
  round button under one opens it on the whole screen. Lists printed in columns stay in columns.
- **Glossaries** keep each word beside its meaning.
- Forms read better in Book pages, and scanned PDFs have no words to lay out.

### Locked PDFs open straight away
- Password-protected PDFs, including AES-256.
- Tick **Remember password** and Folio stores it encrypted with a key held in the Android
  Keystore. Next time the book just opens.
- Forget one book's password from the library, or all of them from Settings. If the phone's secure
  storage won't keep a password, Folio tells you and leaves the switch off.

### EPUB books
- EPUB 2 and 3, reflowable and fixed-layout (pinch or double tap to zoom).
- Older books in other encodings, such as windows-1256 for Arabic, read as they should.
- Text size; Publisher, Serif or Sans fonts; line spacing; margins.
- Pages or scroll, and two columns like an open book when unfolded.
- The same page curl, a table of contents, and footnote links with "back to where I was".
- **Keeps your sentence:** folding, turning the phone sideways, or changing the text size always
  comes back to the page with the word you were at.
- DRM-protected EPUBs are refused with a clear message, and a chapter that is missing or damaged
  in the file says so instead of showing an empty page.

<p align="center">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/phone-library.jpg" width="240" alt="The library on the cover screen">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/phone-reading-settings.jpg" width="240" alt="The reading settings sheet">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/phone-password.jpg" width="240" alt="Password prompt for a protected PDF">
</p>

### Search inside a book
- Tap the magnifier in the top bar and type. The search field comes down from the top of the
  screen, so the keyboard never covers it. Results appear as you type, in PDFs and EPUBs, each
  with its page (or chapter) and the passage around it, in the space above the keyboard.
- Tap a result to jump there. The words are marked on the page in amber, and a small bar at the
  bottom steps to the previous or next match; tap its text to see the list again.
- Capitals and accents don't matter, and in Arabic neither do the vowel marks (tashkeel), the
  hamza on alef (أ إ آ ا), ى or ي, ة or ه, or the stretched letters (ـ).
- Scanned PDFs (pictures of pages) have no text to search, and Folio says so.

### Highlights and bookmarks (PDF)
- **Highlight text:** press and hold a word, then slide your finger (or drag the blue handles) to
  mark more. In Arabic the handles sit where the lines start and end, on the right and the left.
  Pick yellow, green, blue or pink, or just copy the text. Tap a highlight later to change its
  colour, copy it or remove it.
- **Translate** shows the picked text in Google Translate's popup, right over the page.
- **A magnifier** floats above your finger while you pick text, so you can see the words under it.
- **Ask AI** sends a word to Claude, ChatGPT or Gemini (choose in Settings) to define, or a longer
  passage to explain, with the book's title for context. Each tap opens a new chat in that app,
  which answers with your own account there: no API key, no API cost, and Folio itself still
  never goes online.
- **In EPUBs and the quick preview too:** press and hold a word, slide (or drag the handles) to pick
  more, then **Copy**, **Translate** or **Ask AI**. EPUB text can't be highlighted yet.
- **More** (⋯) on the card lists what the phone offers for selected text: Share, Search the web, and
  every app that adds a selected-text action (a dictionary, Google search, a notes app…).
- **Bookmark pages:** tap the ribbon in the top bar. Bookmarked pages show a small ribbon in the
  corner. With two pages side by side, the bookmark goes on the first of the two.
- **In Text view** a bookmark is kept on the words, with a small ribbon beside their line, and
  highlights show in both views.
- **Find them again:** the list button in the top bar shows every bookmark and highlight in the
  book; tap one to jump straight to its page.
- Saved per book on the phone and in its backup, and kept when you change the margins or the page
  layout. Removing a book deletes them too, and Folio tells you how many first.
  Scanned PDFs (pictures of pages) have no text to highlight, but can still be bookmarked.

### Comfortable to use
- **Reading settings ("Aa")** slide up from the bottom of the screen. Swipe the sheet down to close it.
- **Remembers your place** in every book, down to the spot on the page.
- Tap the sides to turn, the middle for the menu, which shows straight away. Volume keys and
  Bluetooth page turners work too. The back gesture closes the menu or a sheet first, then the book.
- Pinch or double-tap to zoom with sharp re-rendering, a page slider, and "go to page". Zoomed in,
  turning the page keeps the zoom and the column you're reading, and starts at the top of the next page.
- **Keep screen on** while you read. A book left open lets the screen sleep after 10 minutes
  without a touch.
- **Save battery**: while the phone's Battery Saver is on, the screen can sleep after 3 minutes, pages
  slide instead of curling, and Text shows "about" page numbers instead of working through the whole book.
- Tapping Folio's icon brings back the book you were reading.
- **Right-to-left page order** for Arabic books, switched on by itself when a book's text or
  language is Arabic, and an option to show the cover on its own.
- **Open with Folio** from Files, email or WhatsApp, including apps that send a book without saying
  what kind of file it is (Folio looks inside and turns away anything else). Share several books
  at once and they are all added. Folio keeps its own copy, so the book stays in your library.
  A new PDF shows its cover in the library straight away.
- **Rename a book or set its author:** press and hold it in the library, then **Edit title and
  author**. Searching the library finds authors as well as titles, with the same forgiving matching
  as search inside a book.
- **Backed up with your phone.** Android's backup to your Google account keeps the library list,
  reading places, settings, bookmarks and highlights, end-to-end encrypted with your screen lock.
  The books themselves are too big for it: after a restore, add the same files again and they
  pick up where you left off. Moving to a new phone by cable or Wi-Fi brings the books too.
  Saved passwords are never backed up.

### Settings
- **App colours:** Light, Dark, or follow the phone.
- **Language:** follows the phone, or pick English, Arabic (fully right-to-left), Spanish or French.
- **Privacy:** forget all saved passwords.

<p align="center">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/phone-settings.jpg" width="240" alt="Settings page">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/phone-dark.jpg" width="240" alt="The library in dark mode">
  <img src="https://raw.githubusercontent.com/wazrah/folio-reader/main/docs/screens/phone-arabic.jpg" width="240" alt="The library in Arabic">
</p>

<p align="center"><sub>Screenshots use sample books written for this project.</sub></p>

## Requirements

Android 15 (API 35) or newer. Password-protected PDFs rely on Android's own PDF engine
(`PdfRenderer` with `LoadParams`), which arrived in Android 15. The Galaxy Z Fold 7 ships with
Android 16.

## Install

Download the APK from the latest [release](https://github.com/wazrah/folio-reader/releases/latest),
or build it yourself (below), then copy it to the phone and open it. If Samsung blocks the install, turn off
**Auto Blocker** for the install (Settings → Security and privacy) and allow your file manager to
*install unknown apps*.

## What's new

See [CHANGELOG.md](CHANGELOG.md) for what each version brought.

## Build

You need JDK 17 and the Android SDK (platform 35).

```bash
./gradlew assembleRelease
# -> app/build/outputs/apk/release/app-release.apk
```

The release build is signed with the local debug key so it installs directly. Use your own
signing config before publishing it anywhere.

## How it's built

Plain Kotlin and Android framework widgets: no AndroidX, no third-party PDF library. PDFs are drawn
by Android's built-in `PdfRenderer`; EPUBs (and PDFs as text) are paginated in a WebView with CSS columns.

| File | What it does |
| --- | --- |
| `LibraryActivity.kt` | Library grid; importing PDFs and EPUBs (picker, Open with, Share) |
| `OpenActivity.kt` | Passes "Open with" and "Share" on to the library, in Folio's own task |
| `SettingsActivity.kt` | App colours, language, privacy, about |
| `ReaderActivity.kt` | PDF reader screen: password prompt, toolbar, the "Aa" sheet |
| `ReaderView.kt` | The PDF page surface: layouts, Folio mode, gestures, zoom, rendering cache, page turns |
| `PageCurl.kt` | Geometry of the page curl |
| `PdfDoc.kt` | Wrapper around `PdfRenderer` (one render thread) and margin detection |
| `PdfFlow.kt` | Turns a PDF's lines into paragraphs, headings, captions and pictures (no Android in it) |
| `PdfText.kt` | Text view: feeds `PdfFlow` to `EpubView`, and keeps the two page numberings |
| `PictureViewer.kt` | A picture from the text on the whole screen, with zoom |
| `EpubBook.kt` | EPUB parser: container, OPF, spine, NAV/NCX contents, cover, DRM check |
| `EpubView.kt` | EPUB and Text view surface: WebView with CSS-column pagination, gestures, links, the place being read |
| `EpubReaderActivity.kt` | EPUB reader screen: text settings, contents, progress |
| `TextControls.kt` | Text size, font, spacing and margins in "Aa", for EPUBs and Text view |
| `TurnOverlay.kt` | Curl and slide animation between two screens (used for EPUB) |
| `Store.kt` | Library index, settings, Keystore-encrypted passwords |
| `TextDir.kt` | Tells right-to-left (Arabic) text from left-to-right: page direction, selection handles |
| `Find.kt` | Search matching that ignores case, accents and Arabic vowel marks (mirrored in `EpubView`'s script) |
| `BookSearch.kt` | The search sheet, its results and the bar that steps through them |
| `Themes.kt` | Paper colour presets |
| `Calm.kt` | Design kit: colours, type, line icons, buttons, toggles, tabs, dialogs |
| `Ui.kt` | Shared views, including the bottom sheet that slides in and swipes away |
| `res/values*/strings.xml` | All text, in English, Arabic, Spanish and French |
