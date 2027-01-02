# Changelog

What each version of Folio brought. The newest version is at the top.
Every version has a [GitHub Release](https://github.com/wazrah/folio-reader/releases) with its notes,
and the APK to install where one is attached.

## 1.1 (not released yet)

For keyboards, mice and large screens, after Google's list for foldable phones and tablets.

### Added
- **The whole app with a keyboard.** Tab and the arrows go to every button, with a ring around the one it is on. While
  reading, Tab goes from one link or highlight to the next and Enter opens it, or the menu when there is none. Home and
  End go to the beginning and the end.
- **Shortcuts.** Ctrl+F searches, F3 goes to the next place found, Ctrl+G to a page, Ctrl+D bookmarks it. Ctrl+A picks
  what is on screen and Ctrl+C copies it. Ctrl with + and - makes the page or the text larger and smaller, and Ctrl+0
  puts it back. Ctrl+O in the library opens a file. Meta and / lists them all.
- **Esc** closes what is open, clears a search and lets go of picked words.
- **The right mouse button** shows the actions for a word, a highlight or a book, beside the pointer.
- **Ctrl and the wheel, or two fingers on a trackpad,** zoom PDFs, the quick preview and pictures, and change the text
  size in EPUBs and Text view.
- Buttons show when the pointer is over them.
- **Less battery while the phone's Battery Saver is on.** The screen can sleep after 3 minutes without a touch instead of
  10, pages slide instead of curling, and the Text view of a PDF no longer works through the whole book for exact page
  numbers. "Save battery" in Aa, under Display, turns this off.

### Changed
- On an unfolded phone or a tablet, Settings shows its sections in two columns, and the reader's menu, the search box and
  the library's tabs no longer stretch from edge to edge. A book's menu opens beside the book.
- A search through a book waits while Folio is in the background or the screen is off.
- Curling a page takes less drawing. It looks the same.
- Every button is at least 48 dp high and wide. On a narrow cover screen the card of a picked word has two lines, so that
  its buttons keep their size.

### Fixed
- Esc no longer closes "Adding to your library…" while the book is still being copied.

## 1.0 for Google Play (2026-12-30)

The first version for Google Play, so the numbers start again at 1.0. It does everything 1.9.15 does.

### Added
- **Mouse and trackpad.** The wheel scrolls PDFs, EPUBs, the quick preview and enlarged pictures, and turns the
  pages of books that show a page at a time. Dragging over words picks them, and so does a double click. A drag that
  starts beside the words still moves or turns the page.

### Fixed
- Connecting a keyboard or mouse no longer starts the library, Settings or the quick preview again.
- The library keeps the words searched for and its place in the list, and Settings its place, when the phone goes
  over to dark mode.
- An EPUB or the Text view of a PDF, folded, unfolded or turned: the page is hidden until it fits the new screen,
  instead of showing words from another place for a moment.
- An EPUB of fixed layout, such as a picture book, is no longer cut off when the phone is unfolded or turned while it is open.

### Changed
- Android knows Folio by a new package name, `online.dqtech.folio`. It installs as a separate app beside a Folio
  of version 1.9.15 or older, and starts with an empty library: Android keeps the files of the two apart.

## 1.9.15 (2026-12-30)

### Added
- Settings, under About: the privacy policy. A tap opens it in the browser, in Arabic when Folio is in Arabic and
  in English otherwise.

## 1.9.14 (2026-12-29)

### Added
- Settings, under About: "Powered by dqtech.online" and the X account @wazrah. A tap opens the site or the account.

### Fixed
- A closed book is let go of at once, instead of staying in memory for up to ten minutes when the screen is kept on
  while reading.

## 1.9.13 (2026-12-29)

### Changed
- **Scans get sharp sooner when you zoom in deep in the quick preview.** Near the edge of a page the drawing went
  back and forth between two pages and read both again each time. It now finishes the page at hand first.
- While you look at a zoomed page, the largest zoom is drawn ahead of time too.

### Fixed
- Leaving an EPUB while it was still opening could close Folio.
- A damaged page in a PDF says that it can't be shown on Android 16 too.
- Quick preview: with the phone held sideways, Open is beside the book's name instead of below the edge of the
  screen, and the app behind stays dimmed after a switch to dark mode.

## 1.9.12 (2026-12-29)

### Fixed
**PDFs**
- One damaged page no longer keeps a PDF from opening. The other pages show as always, and the damaged one says
  that it can't be shown instead of staying empty.
- A highlight is kept also when you leave the book right after making it, and Folio says so when the phone's
  storage is full and a change couldn't be saved.
- **Text:** program listings keep their lines and columns, instead of being half shown as a table. A caption that
  the PDF joins with a label of its figure starts with its first words again.
- Pages drawn ahead are let go when Folio is in the background, so Android is less likely to close it.

**Quick preview**
- It stays on the page you were reading when you fold, unfold or turn the phone, or when it goes over to dark mode.
- Long PDFs show their first page sooner: the other pages are measured when you get to them.

**EPUBs**
- The chapter's name is right in books that keep several chapters in one file: under the page, in the menu, in
  the contents, over the slider and in search results.
- Folio no longer closes when Android takes memory away from a book's page (also in Text). The book comes back at
  the same words.
- Books of fixed layout: links work, a pinch or a double tap makes the page larger, and one tap turns one page.
- Chapters in older encodings, such as windows-1256 for Arabic, are readable and can be searched.
- Entries of the contents that led nowhere go to the nearest chapter, and a link out of the book's pages says so.
- All of a book's authors are shown, not only the first.

**Library**
- Sorting by title puts É with E.
- It opens faster with many books, and coming back to it no longer draws every book again.
- A book being added opens when it is ready, also if the phone goes over to dark mode or you look at another app
  meanwhile.
- Half-made copies are cleared away if Folio was closed while adding a book.

## 1.9.11 (2026-12-29)

### Changed
- Zooming further in the quick preview, past a double tap, and zooming right after it opens get sharp sooner.

## 1.9.10 (2026-12-29)

### Changed
- **Zooming in the quick preview stays sharp.** The pages are drawn sharp ahead of time, while you look at them,
  so a pinch or a double tap no longer goes blurry first and sharp a moment later. What was drawn is kept while
  you zoom and move about, instead of being thrown away at every change. If a page is slow to draw, the sharp
  part fades in without a jump.

## 1.9.9 (2026-12-23)

### Fixed
- **Each figure shows once and whole in Text.** Diagrams with long straight lines, such as a pyramid or rows of
  filled blocks, were partly taken for tables: they came in pieces, or parts of them showed a second time. Whole
  drawings are found first now, and each is judged once, as a table or as a figure.
- Tables close together no longer show each other's rows, tall arrows beside a diagram belong to it, and a caption
  stays with its own picture when another picture or table follows.
- The enlarge button stands under every drawing that reaches into its corner, also when the words there are part
  of the picture.

## 1.9.8 (2026-12-22)

### Changed
- **A PDF opens in Text at once from the second time on.** The text, the page numbers, the notes and the
  pictures worked out the first time are kept on the phone, so nothing has to be done again. They go when the
  book is removed. A locked book's text is kept only while its password is remembered.
- **The first time is faster too.** A page of the PDF is read once instead of dozens of times, which had
  slowed down books with tables most, and the words show first, with the pictures right after them.
- Long books open faster in the page view as well.

### Fixed
- The names of the columns right above a diagram are part of its picture in Text.
- The enlarge button stands under a picture that has words in its corner, instead of on top of them.

## 1.9.7 (2026-12-22)

### Fixed
- **Figures stay in one piece in Text.** A diagram with large coloured shapes was taken for a table in its
  middle and cut in three. Rows of labelled shapes above each other are one picture now too.
- **The words that belong to a figure stay with it:** labels beside its rows, and those between it and its
  caption, such as "(a)" and "(b)", are part of the picture instead of loose lines in the text.

## 1.9.6 (2026-12-22)

### Fixed
- **Glossaries with long meanings in Text.** A word whose meaning fills the whole line no longer falls
  out of its list, and the first line of a long meaning no longer lands with the word above it. The first entries of a list no
  longer turn into headings.
- **Titles only a little larger than the text** show as headings, also where they stand over a list of
  names or a short section.
- **Lines repeated at the edge of a page,** such as who a copy was sold to, are left out of Text also in
  short PDFs and where only some pages carry them.

## 1.9.5 (2026-12-22)

### Fixed
- **No words go missing at the foot of a page in Text.** Where a footnote ran on from the page before, a
  short last line of the page itself could end up inside the note.
- **Footnotes with numbers printed very high or large** are found too, and the lines that hold them no
  longer turn into headings.
- **The dots in contents and index pages are back.** 1.9.4 hid them.
- **Glossaries:** a short form is never broken in two, short lists are kept together, and a meaning
  stays with its own word whichever of the two the PDF holds first.

## 1.9.4 (2026-12-22)

### Fixed
- **Glossaries and lists of short forms read properly in Text.** Each word or short form stands on the
  left with its meaning beside it, also when the page has two such lists side by side, or the word is
  printed halfway down a meaning of two or three lines. Some of them used to turn into headings and run
  into the next one.
- **Tables and lists with wide gaps are found in more PDFs,** also where Android reports a whole line of
  a table as one piece.

## 1.9.3 (2026-12-22)

### Added
- **Tables in Text look as they do on the page.** A table is shown whole, as printed, scaled down to the
  width of the text. The round button under it opens it on the whole screen, where you can pinch to look
  closer. It takes the colour of your paper, and on dark paper its words turn light. Tables are found
  with or without lines around their cells. A search result or bookmark inside one takes you to it.

### Fixed
- **Lists printed in columns stay in columns in Text.** Names or words printed side by side used to come
  out one to a line, or run together as a paragraph. They now stand in as many columns as fit, in the
  order they are read on the page.
- **Contents pages without dots** keep each entry on its own line too, with its page number at the end.
- **The three dots on the picked-text card** opened a sheet that showed only the words you picked. Share,
  Search the web and the actions of your other apps were pushed off the screen.

## 1.9.2 (2026-12-22)

### Fixed
- **Contents and index pages in Text.** Each entry now has its words on the left, as many dots as fit,
  and its page number at the end of the line. The long rows of dots used to spill over two or three
  lines. Entries under a chapter stay set in, and a title printed on two lines is put back together.

## 1.9.1 (2026-12-22)

### Added
- **Footnotes open with a tap in Text.** The small print at the foot of a PDF page no longer runs into
  the reading. A small **?** stands where the footnote's number was; tap it and the note slides up from
  the bottom, with its number and working web links. A note that runs on to the next page is put back
  together, and notes whose number can't be found in the text open from the end of that page's last
  paragraph. A search result inside a footnote takes you to its **?**.

### Changed
- **Text sits beside the other layouts.** In **Aa**, Layout now has three choices in one row: **Book
  pages**, **Continuous** and **Text**. The Page and Text switch at the top is gone.
- **One or two pages in Text.** Text has the same "Pages side by side" choice as the printed pages:
  Auto, One or Two, and also Scroll for one long page. Each book remembers it apart from the choice for
  its printed pages.

## 1.9.0 (2026-12-21)

### Added
- **Read a PDF as text.** The top of the **Aa** sheet has a new switch in PDFs: **Page** (the printed
  page, as before) and **Text**. Text takes the words out of the PDF and lays them out again for the
  screen, at the size, font, line spacing and margins you choose: one column when folded, two when
  unfolded. Lines are joined into paragraphs, broken words are mended, and running headers and page
  numbers are left out. Paper colours, the page curl, scroll, search, Copy, Translate and Ask AI
  all work in it. Each book remembers which of the two you chose.
- **Photos and charts stay in the text,** scaled down, with their captions. A round button on the
  corner opens the picture on the whole screen, where you can pinch to look closer or go to the
  printed page it is on.
- **Two page numberings in Text.** The text has its own page numbers, with the real PDF page beside
  them. Tap the number to switch which of the two leads; the slider follows it. Until the whole book
  has been counted, the total is a close guess, marked "~".
- **A page-turning button for the page selector.** It replaces the plain page button in the bottom
  card, and also stands beside the small page number while you read. In Text, the selector takes a
  text page or a PDF page and shows the other one as you type.
- **Bookmarks and highlights in Text** are saved on the words themselves, so they come back to the
  same sentence at any text size, folded or unfolded, and highlights show in both views.
- **Arabic PDFs in Text** read right to left, and words that some PDFs store back to front are put in
  the right order.

### Fixed
- **EPUBs keep your exact place.** Folding, unfolding, turning the phone sideways, or changing the
  text size could move an EPUB a page or more away from what you were reading, and in Scroll every
  reopening moved it a little. Folio now remembers the first word on the screen and always comes
  back to the page that holds it.
- **Letters no longer go missing in some PDFs.** Files that note how a letter or word should be read
  (many Arabic PDFs, and English ones with joined letters such as "fl") lost letters when you
  searched, copied or highlighted. Search, picked text and the quick preview now get every word.
- **Swiping page after page** in an EPUB could leave the old words on the screen while the page number
  moved on. The words now always follow.
- **Quick preview:** sliding, or dragging the blue handles, now picks more than one word.
- **Search and the page selector** work with Enter on a real keyboard.

### Good to know
- Tables and forms are easier to read in Page. Scanned PDFs have no words to lay out, so they stay in Page.

## 1.8.9 (2026-12-21)

### Added
- **Copy in the quick preview.** In the preview that opens when you tap a PDF in another app, press
  and hold a word, then slide (or drag the blue handles) to pick more. The same card as in the
  reader offers **Copy**, **Translate**, **Ask AI** and **More**.
- **More on every picked-text card.** A new **⋯ More** button (PDFs, EPUBs and the quick preview)
  lists what the phone itself offers for selected text: **Share**, **Search the web**, and every app
  that adds an action for selected text (a dictionary, Google search, a notes app and so on), each
  with its own icon and name.

## 1.8.8 (2026-12-21)

### Added
- **Copy text in EPUB books.** Press and hold a word in an EPUB, then slide your finger (or drag
  the blue handles) to pick more, just like in PDFs. A small card offers **Copy**, **Translate** and
  **Ask AI**. Copied text keeps its paragraph breaks. A magnifier shows the words under your finger
  while you pick. Tap anywhere else to put the picked words down.

## 1.8.7 (2026-12-19)

### Fixed
- **Turning the screen while text is picked.** Rotating the phone (or folding or resizing the window)
  while a word was picked or a highlight's colour card was open closed the book and dropped you back
  in the library. The card now just closes and you stay on your page.
- **Book title on narrow screens.** On a foldable's cover screen the reader's top card cut the title
  down to its first word. When the buttons leave too little room, the title and progress now get their
  own line under them, and go back beside them when the screen is wide again.

## 1.8.6 (2026-12-19)

### Changed
- **Ready for Google Play.** Folio now targets Android 16 (API 36), which Google Play requires for
  new apps, and release builds are signed with Folio's own upload key instead of the debug key.
  Nothing changes in how Folio looks or works. Because the signature is new, this build won't install
  over an earlier Folio APK: uninstall the old one first (that clears the library, highlights and
  bookmarks).

## 1.8.5 (2026-12-18)

### Changed
- **Save locally in the quick preview.** The **⋯** menu of the quick preview (a PDF or EPUB opened
  from another app) now has **Save locally**, which keeps a copy of the file on your phone in a
  folder you pick. **Open in another app** is gone from that menu.

## 1.8.4 (2026-12-14)

### Changed
- **Page turn hides in continuous scroll.** Pages don't turn while you scroll, so in **Aa** the
  Page turn choice (Curl / Slide / None) now hides together with the pages side by side (PDF) or
  columns (EPUB) options when you pick continuous scroll, and comes back with book pages. In
  Settings > Reading defaults it hides when both the PDF and the EPUB default are scroll.

## 1.8.3 (2026-12-14)

### Fixed
- **The keyboard no longer hides the page selector.** On some phones and foldables the number pad
  covered the page selector completely. It now opens as a card at the top of the screen, so the
  keyboard can't cover it.

## 1.8.2 (2026-12-14)

### New
- **Each book remembers all its reading settings.** Whatever you change in **Aa** while reading now
  stays with that book only: page colour, the Custom paper's warmth and dim, layout and pages side by
  side, page turn, e-ink look, paper texture, and for EPUB the text size, font, line spacing and
  margins. Other books keep following the defaults. It happens quietly, with no note in Aa.
- **Settings > Reading defaults.** The old Reading layout section now holds the default for all of
  these: page colour (with Warmth and Dim for Custom), PDF and EPUB layout, page turn, e-ink and
  texture, and EPUB text. Books you haven't changed follow it.
- **Put a book back on the defaults.** Settings > Reading defaults lists the books that have their
  own settings: pick one to put it back, or all of them at once. A book's long-press menu in the
  library also has **Use the default settings** when it has its own.

### Unchanged
- Volume keys and keeping the screen on stay the same for every book, since they are about the
  phone rather than the book. White margins, the cover alone and right-to-left pages were already
  kept per book.

## 1.8.1 (2026-12-14)

### New
- **Tap the page number to jump.** One tap on the page number opens a small page selector: the
  small "Page 42 of 318" at the bottom while you read (no need to open the menu first), or the page
  label in the bottom card. The number pad comes up with the current page already picked, so you
  just type the new page and press **Go**. **First page** and **Last page** jump straight there.
  A number past the last page shows a short hint instead of silently jumping to the end. Swiping and
  the slider work as before. PDF only (the EPUB reader shows the chapter there).

## 1.8.0 (2026-12-14)

### New
- **Spanish and French.** Folio's whole interface is now in English, Arabic, Spanish and French.
- **Follows your phone's language.** Folio uses the phone's language when it has it (English
  otherwise), unless you pick another one in Settings > Language. Each language is listed in its own
  name with its name in your current language underneath, and the same choice appears in the phone's
  Settings > Apps > Folio > Language.

### Changed
- **No more "Kept for this book" note in Aa.** The note with **Use default** and **Make default**
  under the layout choices is gone. Each book still quietly remembers its own layout, and Settings >
  Reading layout still sets the default and can put all books back on it.

## 1.7.8 (2026-12-13)

### Fixed
- **Page options only show when they matter.** Auto / 1 / 2 / Folio (PDF) and the columns choice
  (EPUB) now hide when continuous scroll is picked, since they do nothing there, and come back as
  soon as you pick book pages. This applies in the **Aa** panel and in Settings > Reading layout.

## 1.7.7 (2026-12-12)

### New
- **Each book remembers its layout.** Switch a book to continuous scroll, or to two pages side by
  side, in the **Aa** panel and that book opens the same way next time. Other books are not changed.
- **A default layout in Settings.** The new **Reading layout** section sets how books open when they
  don't keep their own: book pages or continuous scroll, and pages side by side (PDF) or columns (EPUB).
- Under the layout choices in **Aa**, a book with its own layout says **Kept for this book**, with
  **Use default** to go back to the Settings layout and **Make default** to use its layout for every book.
- Settings can put **all books back on the default** at once.
- Books you already have keep opening the way they do today until you change one.

## 1.7.6 (2026-12-11)

### New
- **Scroll and zoom in the quick preview.** A PDF with more than one page now scrolls through all of
  its pages right in the preview sheet, with a small "3 / 12" label showing where you are.
- **Pinch** with two fingers to zoom in and out, or **double-tap** to zoom in on a spot and double-tap
  again to go back. When zoomed in, drag to move around the page; the text sharpens once you stop.

## 1.7.5 (2026-12-11)

### New
- **Quick preview.** Open a PDF or EPUB from another app with "Open with" (WhatsApp, Files, Gmail…)
  and Folio shows it in a small sheet over that app instead of opening the whole app: the file
  name, its type, pages and size, and the first page (or the book's cover).
- **Open** takes it on to the full reader, where it lands in your library. **×**, Back, tapping
  outside, or pulling the sheet down closes it and you stay in the other app.
- The **⋯** menu can **Add to library**, **Share** it, or **Open in another app**.
- A locked PDF says it has a password; opening it asks for the password as before.
- **On by default,** with a **Quick preview** switch in Settings under **Opening files**. Sharing a
  file to Folio still adds it to the library directly.

## 1.7.4 (2026-12-10)

### New
- **Magnifier.** While you pick text (or drag a blue handle), a loupe floats just above your finger
  and shows the words under it, enlarged.
- **Choose your AI.** Settings has a new **Ask AI** section: Claude, ChatGPT or Gemini. The star
  button on picked text says "Ask Claude", "Ask ChatGPT" or "Ask Gemini" to match.
- **A new chat every time.** Asking opens a fresh chat in the chosen app instead of dropping the
  question into the chat you had open there.
- If an app takes no shared text, Folio copies the question and opens the app so you can paste it.

## 1.7.3 (2026-12-10)

### New
- **Ask Claude.** Pick text in a PDF (or tap a saved highlight) and press the star button. A word
  or short phrase gets a definition and a plain explanation, a longer passage gets explained with
  its hard words defined. The book's title (and author, if set) goes along for context.
- Claude answers in the Claude app with your own account: no API key, no API cost, and Folio still
  has no internet permission.

### Better
- The highlight card's buttons shrink a little on the narrow cover screen so they fit on one line.

## 1.7.2 (2026-12-07)

### New
- **Translate.** Pick text in a PDF (or tap a saved highlight) and press **Translate**. Google
  Translate's popup opens over the page; close it and you are back in the same spot.
  Folio still has no internet permission: the text goes to the Google Translate app on your phone.
- If Google Translate isn't installed, Folio offers to open its Play Store page.

### Better
- Text from PDFs is cleaned up before translating: Arabic letter forms are normalised, soft
  hyphens are dropped and words split across lines are joined.

## 1.7.1 (2026-12-02)

### Better
- **Search opens at the top of the screen,** so the keyboard no longer covers it. Results fill the
  space between the search box and the keyboard. Tap below the panel, or press Back, to close it.
- **New app icon:** the open book now has depth, with a hardback cover, page edges and a soft
  shadow. Themed (monochrome) icons keep the flat book.

## 1.7.0 (2026-12-02)

### New
- **Search inside a book,** for PDFs and EPUBs. Tap the magnifier in the top bar; results appear as
  you type, each with its page or chapter and the words around it. Tap one to jump there.
- Matches are marked in amber on the page, and a small bar steps to the previous or next match.
- Search ignores case, accents and Arabic vowel marks, and treats similar Arabic letters alike
  (hamza forms, alef maqsura and yaa, taa marbuta and haa, tatweel).
- **Rename a book and set its author** from the library. Library search matches authors too.
- EPUBs get the **Custom paper colour** with its Warmth and Dim sliders.
- **Open several shared files at once,** and "Open with" accepts more PDF and EPUB file types.

### Fixed and better
- The screen can sleep after 10 minutes without a touch, even with "Keep screen on".
- Tapping Folio's icon brings back the open book instead of the library.
- Turning the page while zoomed in keeps the zoom.
- A newly added PDF shows its cover in the library straight away.
- The menu opens faster after a tap in the middle of the page, and a tap closes it.
- In a two-page spread, a bookmark goes on the spread's first page.
- A missing or damaged EPUB chapter shows a short message instead of a blank page.
- "Remember password" says when the phone's secure storage refuses it.
- Back gesture support is ready for Android 16.

## 1.6.1 (2026-12-02)

### New
- **Backup.** Your library list, reading places, settings, bookmarks and highlights are kept in
  your Google account backup (book files are left out because of its size limit; add the same
  file again and its place and notes come back). Moving to a new phone brings the books too.
  Saved passwords are never backed up.
- **Automatic right-to-left** for Arabic books, judged once per book. Turning the switch by hand
  always wins.
- Removing a book now warns how many highlights and bookmarks go with it.

### Fixed
- Sliders filled from the wrong end in Arabic.
- Text selection handles sat on the wrong side for Arabic text.

## 1.6.0 (2026-12-02)

### New
- **Highlights in PDFs.** Press and hold a word, slide or drag the handles to pick more, then
  highlight it in yellow, green, blue or pink, or copy it. Tap a highlight to recolour, copy or
  remove it.
- **Bookmarks.** The ribbon button bookmarks the page you are reading.
- **Bookmarks and highlights list** to jump to any of them or delete them.
- Notes are saved per book and survive margin trimming and layout changes.

## 1.5.2 (2026-12-02)

### New
- **Settings page:** app colours (Light, Dark, System), language, and "forget all passwords".
- **Arabic interface,** right to left.
- **Folio mode** (formerly "Mix"): one big page with the facing page peeking in.
- **White margins: Keep, Trim or Tight.** Tight also removes running headers, page numbers and
  footers.

### Better
- The "Aa" settings sheet slides up from the bottom and can be swiped away.

## 1.4.1 (2026-12-02)

### New
- **EPUB support:** text size, font, spacing and margins, pages or scroll, two columns when
  unfolded, links with "back to where I was", and the same page curl as PDFs.
- **Calm redesign:** a new library with search, sort, a "Continue reading" card and
  All / Reading / Finished tabs, floating reader bars, a dark mode, and Ivory, Mist and Sand
  paper colours.

### Fixed
- Your place is kept across folding and unfolding, and progress uses the last page on screen.
- Right-to-left books mirror the page slider and arrow keys.
- Larger touch targets and better contrast in dark mode.
- Many smaller fixes from a code review.

## 1.2 (2026-12-01)

The first version in this repository: a Kindle-style PDF reader for foldable phones.
- Paper colour themes, book pages or continuous scroll.
- Two pages side by side when unfolded, and a page curl that follows your finger.
- Password-protected PDFs, with passwords saved securely.
- Remembers where you stopped, trims white margins and reads right-to-left books.

## Earlier test builds

Versions 1.0, 1.1, 1.3, 1.4, 1.5 and 1.5.1 were test builds made between the versions above.
Their changes are included in the next version listed here.
