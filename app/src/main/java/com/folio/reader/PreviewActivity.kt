package com.folio.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Quick preview: a PDF or EPUB opened from another app with "Open with" first shows up in a small
 * sheet over that app, with its name, type, pages and size, and its pages to scroll through and
 * zoom (an EPUB shows its cover). Close
 * goes back to the other app; Open goes on to the full reader. Settings > Opening files turns it off.
 */
class PreviewActivity : Activity() {

    companion object {
        private const val REQ_SAVE = 11
        private const val STATE_PLACE = "place"

        fun intentFor(ctx: Context, src: Intent): Intent =
            Intent(Intent.ACTION_VIEW).setClass(ctx, PreviewActivity::class.java)
                .setDataAndType(src.data, src.type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** What the background load found. */
    private class Loaded(
        val name: String,
        val format: String?,          // "pdf", "epub", or null when it isn't a book
        val pages: Int = 0,
        val size: Long = -1,
        val image: Bitmap? = null,
        val pdf: PreviewPdf? = null,
        val locked: Boolean = false,
        val author: String? = null,
        val error: String? = null,
    )

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var c: CalmColors
    private lateinit var uri: Uri

    private lateinit var root: FrameLayout
    private lateinit var scrim: View
    private lateinit var sheet: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var metaView: TextView
    private lateinit var pageHost: FrameLayout
    private lateinit var openButton: View

    private var loaded: Loaded? = null
    private var pdf: PreviewPdf? = null
    private var cacheFile: File? = null
    private var closing = false
    private var topInset = 0
    private var bottomInset = 0
    private lateinit var header: LinearLayout
    private lateinit var openRow: FrameLayout
    private var pages: PreviewPagesView? = null
    private var coverView: ImageView? = null
    /** Where the pages were before the phone made this screen anew. */
    private var place: FloatArray? = null
    /** Copy / Translate / Ask / More for words picked on a page. */
    private var pickCard: View? = null
    private val picked by lazy {
        PickedText(this, c, Settings(this), loaded?.name ?: name(), loaded?.author) { Notice.show(root, c, it, top = true, offsetPx = topInset + dp(8)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = intent.data ?: run { finish(); return }
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        CalmType.init(this)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        c = CalmColors(night)
        window.setDecorFitsSystemWindows(false)
        window.isNavigationBarContrastEnforced = false
        place = savedInstanceState?.getFloatArray(STATE_PLACE)
        buildUi(again = savedInstanceState != null)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            goBack()
        }
        load()
    }

    private fun goBack() { if (pages?.hasPick() == true) pages?.clearPick() else close() }

    /** The words picked on a page, for Ctrl+C. */
    private var pickedWords: String? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val v = pages
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) { if (event.repeatCount == 0) goBack(); return true }
        if (event.isAltPressed || event.isMetaPressed) return super.onKeyDown(keyCode, event)
        if (event.isCtrlPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_INSERT -> pickedWords?.let { v?.clearPick(); picked.copy(it) }
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> v?.zoomStep(1)
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> v?.zoomStep(-1)
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> v?.zoomStep(0)
                else -> return super.onKeyDown(keyCode, event)
            }
            return true
        }
        // with the focus on a button the arrows go from one to the next, but these always move the pages
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN -> { v?.scrollStep(1, whole = true); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { v?.scrollStep(-1, whole = true); return true }
            KeyEvent.KEYCODE_MOVE_HOME -> { v?.toEdge(false); return true }
            KeyEvent.KEYCODE_MOVE_END -> { v?.toEdge(true); return true }
        }
        if (currentFocus.let { it != null && it !== root }) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> v?.scrollStep(1, whole = false)
            KeyEvent.KEYCODE_DPAD_UP -> v?.scrollStep(-1, whole = false)
            KeyEvent.KEYCODE_SPACE -> v?.scrollStep(if (event.isShiftPressed) -1 else 1, whole = true)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (event.repeatCount == 0) openFully()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    /** The preview is made anew when the phone goes dark, say: it comes back to the same place. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        (pages?.place() ?: place)?.let { outState.putFloatArray(STATE_PLACE, it) }
    }

    /** Folded, unfolded or turned: the sheet takes its new size and the pages stay where they are. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::pageHost.isInitialized) return
        pages?.clearPick()
        arrange()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) pages?.trim()
    }

    override fun onDestroy() {
        super.onDestroy()
        pdf?.close()
        io.shutdown()
        // the copy (if any) goes once the renderer has let go of it
        val copy = cacheFile
        if (copy != null) Thread { try { io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}; copy.delete() }.start()
    }

    // =====================================================================
    // Layout
    // =====================================================================

    private fun buildUi(again: Boolean) {
        root = FrameLayout(this).apply {
            // holds the focus while no button has it, so that the first key already counts
            isFocusableInTouchMode = true
            defaultFocusHighlightEnabled = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        scrim = View(this).apply {
            setBackgroundColor(Color.argb(92, 0, 0, 0))
            alpha = 0f
            setOnClickListener { close() }
            isFocusable = false // Esc does the same
        }
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val frame = MaxWidthFrame(this, dp(640))
        sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            swallowTaps() // taps on the sheet don't fall through to the scrim
            val r = dpf(28f)
            background = GradientDrawable().apply {
                setColor(c.card)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            soften(c, 10f)
            setPaddingRelative(dp(22), dp(12), dp(22), dp(24))
        }
        frame.addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        root.addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

        // drag handle
        val handle = FrameLayout(this).apply {
            addView(View(context).apply { background = roundRect(c.line, dpf(2f)) }, FrameLayout.LayoutParams(dp(40), dp(4), Gravity.CENTER))
        }
        sheet.addView(handle, LinearLayout.LayoutParams(MATCH_PARENT, dp(16)).apply { bottomMargin = dp(10) })

        // name, details, "..." and close
        header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = calmText(uri.lastPathSegment?.substringAfterLast('/') ?: "", 19f, c.text, CalmType.semibold).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE // keeps the ".pdf" end of a long name
        }
        metaView = calmText(" ", 13.5f, c.text2).apply { setPaddingRelative(0, dp(5), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        texts.addView(titleView)
        texts.addView(metaView)
        header.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(circleButton(c, LineIcon.Kind.MORE, raised = false) { showMenu() }.apply {
            contentDescription = getString(R.string.preview_more)
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(12) })
        header.addView(circleButton(c, LineIcon.Kind.CLOSE, raised = false) { close() }.apply {
            contentDescription = getString(R.string.preview_close)
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(10) })
        sheet.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // the first page (or the cover), with a spinner until it is drawn
        pageHost = FrameLayout(this).apply {
            background = roundRect(c.mist, dpf(16f))
            clipToOutline = false
        }
        pageHost.addView(ProgressBar(this).apply { indeterminateTintList = ColorStateList.valueOf(c.accent) },
            FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        sheet.addView(pageHost, LinearLayout.LayoutParams(MATCH_PARENT, pageBoxHeight()).apply { topMargin = dp(20) })

        // Open: on to the full reader
        openRow = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        openButton = primaryButton(c, getString(R.string.preview_open), null) { openFully() }.apply { minimumWidth = dp(180) }
        openRow.addView(openButton, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        sheet.addView(openRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })

        dragToDismiss(handle)
        dragToDismiss(texts)

        setContentView(root)
        root.requestFocus()
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            sheet.setPadding(sheet.paddingLeft, sheet.paddingTop, sheet.paddingRight, dp(24) + b.bottom)
            (frame.layoutParams as FrameLayout.LayoutParams).topMargin = b.top + dp(12)
            topInset = b.top
            bottomInset = b.bottom
            arrange()
            insets
        }

        if (again) { scrim.alpha = 1f; return }
        // slide up over the other app
        sheet.translationY = resources.displayMetrics.heightPixels.toFloat()
        sheet.post {
            sheet.translationY = sheet.height.toFloat()
            sheet.animate().translationY(0f).setDuration(280).setInterpolator(DecelerateInterpolator(2f)).start()
            scrim.animate().alpha(1f).setDuration(220).start()
        }
    }

    /** A phone held sideways: too low for a button under the page. */
    private val low get() = resources.displayMetrics.heightPixels < dp(480)

    /** Fits the sheet to the screen; on a low one Open goes up beside the name. */
    private fun arrange() {
        val home = if (low) header else openRow
        if (openButton.parent !== home) {
            (openButton.parent as? ViewGroup)?.removeView(openButton)
            openButton.minimumWidth = if (low) 0 else dp(180)
            if (low) header.addView(openButton, 1, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(12) })
            else openRow.addView(openButton, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }
        openRow.visibility = if (low) View.GONE else View.VISIBLE
        val h = pageBoxHeight()
        val lp = pageHost.layoutParams
        if (lp.height != h) { lp.height = h; pageHost.layoutParams = lp }
        coverView?.maxHeight = h
    }

    /** Height of the page area: most of a tall phone screen, less when it is held sideways. */
    private fun pageBoxHeight(): Int {
        val h = resources.displayMetrics.heightPixels
        // all but what stands above and below it: the gap over the sheet, its handle, the name and the edges
        if (low) return max(dp(96), h - topInset - bottomInset - dp(150))
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        return (h * if (landscape) 0.42f else 0.56f).toInt()
    }

    /** Pull the sheet down by its handle or title to close it. */
    @SuppressLint("ClickableViewAccessibility")
    private fun dragToDismiss(v: View) {
        var downY = 0f
        var dy = 0f
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; dy = 0f; sheet.animate().cancel(); true }
                MotionEvent.ACTION_MOVE -> {
                    dy = max(0f, e.rawY - downY)
                    sheet.translationY = dy
                    scrim.alpha = 1f - min(1f, dy / max(1, sheet.height))
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dy > sheet.height * 0.22f) close()
                    else {
                        sheet.animate().translationY(0f).setDuration(180).setInterpolator(DecelerateInterpolator()).start()
                        scrim.animate().alpha(1f).setDuration(180).start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun close() {
        if (closing) return
        closing = true
        scrim.animate().alpha(0f).setDuration(180).start()
        sheet.animate().translationY((sheet.height + dp(40)).toFloat()).setDuration(200)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { finish() }
            .start()
    }

    // =====================================================================
    // Loading
    // =====================================================================

    private fun load() {
        val pageWidth = min(resources.displayMetrics.widthPixels, dp(640)) - dp(44)
        io.execute {
            val result = try {
                read(pageWidth)
            } catch (e: UserError) {
                Loaded(name = name(), format = null, error = getString(e.res))
            } catch (e: Throwable) {
                Loaded(name = name(), format = null, error = getString(R.string.err_read_file))
            }
            runOnUiThread {
                if (isDestroyed) result.pdf?.close() else show(result)
            }
        }
    }

    private fun name(): String = Importer.displayName(this, uri) ?: uri.lastPathSegment ?: "?"

    private fun size(): Long {
        if (uri.scheme == "file") return uri.path?.let { File(it).length() } ?: -1
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cur ->
                if (cur.moveToFirst() && !cur.isNull(0)) cur.getLong(0) else -1L
            } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }

    /** Background thread. Works out what the file is and draws its first page or cover. */
    private fun read(pageWidth: Int): Loaded {
        val name = name()
        var size = size()
        val head = ByteArray(1024)
        var n = 0
        (contentResolver.openInputStream(uri) ?: throw UserError(R.string.err_read_file)).use { inp ->
            while (n < head.size) {
                val k = inp.read(head, n, head.size - n)
                if (k < 0) break
                n += k
            }
        }
        val headStr = String(head, 0, n, Charsets.ISO_8859_1)
        if (!Importer.looksLikeBook(headStr)) throw UserError(R.string.err_not_supported)

        if (headStr.contains("%PDF")) {
            // straight from the other app when it hands over a seekable file; otherwise a private copy
            val direct = try { contentResolver.openFileDescriptor(uri, "r") } catch (e: Exception) { null }
            if (direct != null) {
                if (size <= 0) size = direct.statSize
                try {
                    return openPdf(direct, name, size)
                } catch (e: SecurityException) {
                    return Loaded(name, "pdf", size = size, locked = true)
                } catch (e: Exception) {
                    // not seekable (a pipe), or the like: fall back to a copy
                }
            }
            val copy = copyToCache()
            if (size <= 0) size = copy.length()
            return try {
                openPdf(ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY), name, size)
            } catch (e: SecurityException) {
                Loaded(name, "pdf", size = size, locked = true)
            }
        }

        // a zip: an EPUB, or not a book at all
        val copy = copyToCache()
        if (size <= 0) size = copy.length()
        if (!EpubBook.looksLikeEpub(copy)) throw UserError(R.string.err_not_supported)
        EpubBook.open(copy).use { e ->
            val cover = e.coverBitmap(pageWidth)
            return Loaded(
                name = e.title.takeIf { it.isNotBlank() } ?: name,
                format = "epub",
                size = size,
                image = cover,
                author = e.author?.takeIf { it.isNotBlank() },
            )
        }
    }

    /** Opens the PDF for the scrolling pages; it stays open until the preview closes. */
    private fun openPdf(pfd: ParcelFileDescriptor, name: String, size: Long): Loaded {
        val pdf = PreviewPdf.open(io, pfd, File(cacheDir, "preview"))
        if (isDestroyed) { pdf.close(); return Loaded(name, "pdf", size = size) }
        return Loaded(name, "pdf", pages = pdf.pageCount, size = size, pdf = pdf.takeIf { it.pageCount > 0 })
    }

    private fun copyToCache(): File {
        cacheFile?.let { if (it.exists()) return it }
        val dir = File(cacheDir, "preview").apply { mkdirs() }
        val f = File(dir, "preview-${System.nanoTime()}")
        cacheFile = f
        (contentResolver.openInputStream(uri) ?: throw UserError(R.string.err_read_file)).use { inp ->
            FileOutputStream(f).use { out -> inp.copyTo(out, 256 * 1024) }
        }
        return f
    }

    // =====================================================================
    // Showing it
    // =====================================================================

    private fun show(l: Loaded) {
        loaded = l
        titleView.text = l.name
        val parts = ArrayList<String>()
        when (l.format) {
            "pdf" -> {
                parts += getString(R.string.pdf_label)
                if (l.locked) parts += getString(R.string.preview_locked)
                else if (l.pages > 0) parts += resources.getQuantityString(R.plurals.pages_count, l.pages, l.pages)
            }
            "epub" -> {
                parts += getString(R.string.epub_label)
                l.author?.let { parts += it }
            }
        }
        if (l.size > 0) parts += Formatter.formatShortFileSize(this, l.size)
        metaView.text = parts.joinToString(" · ").ifEmpty { " " }

        pageHost.removeAllViews()
        val img = l.image
        if (l.pdf != null) {
            // every page, scrolling, with pinch and double-tap zoom
            pdf = l.pdf
            pageHost.clipToOutline = true
            val v = PreviewPagesView(this, l.pdf, c)
            v.start = place
            // press and hold a word to pick it, as in the reader: Copy, Translate, Ask, More
            v.onPick = { text, anchor -> onPick(v, text, anchor) }
            pages = v
            pageHost.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else if (img != null) {
            pageHost.background = null
            val iv = ImageView(this).apply {
                setImageBitmap(img)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                maxHeight = pageBoxHeight()
                background = roundRect(Color.WHITE, dpf(6f))
                clipToOutline = true
                soften(c, 3f)
            }
            coverView = iv
            pageHost.addView(iv, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        } else {
            // locked, no cover, or not readable: a badge and a line of text
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPaddingRelative(dp(28), 0, dp(28), 0)
            }
            val kind = when {
                l.locked -> LineIcon.Kind.LOCK
                l.error != null -> LineIcon.Kind.INFO
                else -> LineIcon.Kind.BOOK
            }
            col.addView(iconBadge(c, kind, 64), LinearLayout.LayoutParams(dp(64), dp(64)))
            val msg = when {
                l.locked -> getString(R.string.preview_locked_body)
                l.error != null -> l.error
                else -> l.name
            }
            col.addView(calmText(msg, 14.5f, c.text2).apply { gravity = Gravity.CENTER_HORIZONTAL; setPaddingRelative(0, dp(14), 0, 0) })
            pageHost.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        if (l.format == null) {
            openButton.alpha = 0.5f
            openButton.isEnabled = false
            openButton.isClickable = false
        }
    }

    // =====================================================================
    // Picked text
    // =====================================================================

    private fun onPick(v: PreviewPagesView, text: String?, anchor: RectF?) {
        hidePickCard()
        if (text == null || anchor == null || closing) return
        // the page view's coordinates, moved to the screen-wide root (the sheet may be mid-slide)
        val a = IntArray(2); val b = IntArray(2)
        v.getLocationInWindow(a); root.getLocationInWindow(b)
        val r = RectF(anchor)
        r.offset((a[0] - b[0]).toFloat(), (a[1] - b[1]).toFloat())
        // keep the card on the page area, not over the title or the Open button
        val hostTop = a[1] - b[1]
        r.top = r.top.coerceAtLeast(hostTop.toFloat())
        r.bottom = r.bottom.coerceAtMost((hostTop + v.height).toFloat()).coerceAtLeast(r.top)
        pickedWords = text
        pickCard = picked.showCard(root, r, 0, topInset, 0, 0, text) { v.clearPick() }
    }

    private fun hidePickCard() {
        pickedWords = null
        val card = pickCard ?: return
        pickCard = null
        PickedText.remove(root, card)
    }

    // =====================================================================
    // Actions
    // =====================================================================

    /** The full reader: the library adds the book (or finds it) and opens it where it was left. */
    private fun openFully() {
        if (closing || (loaded != null && loaded?.format == null)) return
        closing = true
        try {
            startActivity(OpenActivity.toLibrary(this, intent))
        } catch (_: Exception) {
        }
        finish()
    }

    private fun mime(): String = when (loaded?.format) {
        "epub" -> "application/epub+zip"
        "pdf" -> "application/pdf"
        else -> intent.type ?: "application/pdf"
    }

    private fun showMenu() {
        if (closing) return
        val book = loaded?.format != null
        val shareable = uri.scheme == "content"
        val d = CalmDialog(this, c, sheet = true)
        if (book) d.row(LineIcon.Kind.PLUS, getString(R.string.preview_add), getString(R.string.preview_add_sub)) { addToLibrary() }
        if (book) d.row(LineIcon.Kind.SAVE, getString(R.string.preview_save), getString(R.string.preview_save_sub)) { saveLocally() }
        if (shareable) d.row(LineIcon.Kind.SHARE, getString(R.string.preview_share)) { share() }
        if (!book && !shareable) return
        d.show()
    }

    /** Keeps the book in the library without leaving the other app. */
    private fun addToLibrary() {
        io.execute {
            val error = try {
                Importer.importOne(this, uri); null
            } catch (e: UserError) {
                getString(e.res)
            } catch (e: Exception) {
                getString(R.string.err_read_file)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (error == null) Notice.show(root, c, getString(R.string.preview_added), null, top = true, offsetPx = topInset)
                else Notice.show(root, c, getString(R.string.couldnt_add), error, ok = false, top = true, offsetPx = topInset)
            }
        }
    }

    private fun share() {
        val send = Intent(Intent.ACTION_SEND)
            .setType(mime())
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        try {
            startActivity(Intent.createChooser(send, null))
        } catch (_: Exception) {
        }
    }

    /** Asks where to keep a copy on the phone (the system "Save to" picker); the copy is made once a place is picked. */
    private fun saveLocally() {
        val ext = if (loaded?.format == "epub") "epub" else "pdf"
        var fileName = Importer.displayName(this, uri)?.takeIf { it.isNotBlank() } ?: "book.$ext"
        if (!fileName.lowercase().endsWith(".$ext")) fileName += ".$ext"
        val pick = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime())
            .putExtra(Intent.EXTRA_TITLE, fileName)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(pick, REQ_SAVE)
        } catch (_: Exception) {
            Notice.show(root, c, getString(R.string.preview_save_failed), null, ok = false, top = true, offsetPx = topInset)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SAVE || resultCode != RESULT_OK) return
        val target = data?.data ?: return
        io.execute {
            val ok = try {
                // the private copy when there is one (some apps hand over a stream that can only be read once)
                val source = cacheFile?.takeIf { it.exists() }
                val inp = if (source != null) source.inputStream() else contentResolver.openInputStream(uri)
                (inp ?: throw UserError(R.string.err_read_file)).use { i ->
                    (contentResolver.openOutputStream(target, "wt") ?: throw UserError(R.string.err_read_file)).use { o ->
                        i.copyTo(o, 256 * 1024)
                    }
                }
                true
            } catch (e: Exception) {
                try { DocumentsContract.deleteDocument(contentResolver, target) } catch (_: Exception) {}
                false
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (ok) Notice.show(root, c, getString(R.string.preview_saved), null, top = true, offsetPx = topInset)
                else Notice.show(root, c, getString(R.string.preview_save_failed), getString(R.string.err_read_file), ok = false, top = true, offsetPx = topInset)
            }
        }
    }
}
