package com.folio.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

class LibraryActivity : Activity() {

    private companion object {
        const val REQ_OPEN = 7
    }

    private val io = Executors.newSingleThreadExecutor()
    private lateinit var grid: GridView
    private lateinit var empty: TextView
    private lateinit var countView: TextView
    private var books: List<Book> = emptyList()
    private val thumbs = HashMap<String, Bitmap>()
    private val loading = HashSet<String>()
    private val adapter = BookAdapter()
    private var busy: AlertDialog? = null

    private var night = false
    private var bg = 0
    private var fg = 0
    private var muted = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        bg = if (night) 0xFF131313.toInt() else 0xFFF7F4EE.toInt()
        fg = if (night) 0xFFE9E6E0.toInt() else 0xFF1C1B18.toInt()
        muted = Themes.withAlpha(fg, 150)
        window.setDecorFitsSystemWindows(false)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        buildUi()
        window.insetsController?.setSystemBarsAppearance(if (night) 0 else mask, mask)
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        busy?.dismiss()
        io.shutdown()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_OPEN || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let(uris::add) }
        if (uris.isEmpty()) data.data?.let(uris::add)
        if (uris.isNotEmpty()) importUris(uris)
    }

    // =====================================================================
    // UI
    // =====================================================================

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(18), dp(18), dp(10))
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(TextView(this).apply {
            text = "Library"
            textSize = 30f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            setTextColor(fg)
        })
        countView = TextView(this).apply {
            textSize = 13f
            setTextColor(muted)
        }
        titles.addView(countView)
        header.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val add = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply { cornerRadius = dpf(24f); setColor(fg) }
            isClickable = true
            isFocusable = true
            contentDescription = "Open PDF"
            setOnClickListener { pickPdf() }
        }
        add.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(bg)
        }, LinearLayout.LayoutParams(dp(20), dp(20)))
        add.addView(TextView(this).apply {
            text = "Open PDF"
            textSize = 15f
            setTextColor(bg)
            setPadding(dp(6), 0, 0, 0)
        })
        header.addView(add)
        root.addView(header)

        val body = FrameLayout(this)
        grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(118)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(16)
            verticalSpacing = dp(22)
            setPadding(dp(18), dp(8), dp(18), dp(24))
            clipToPadding = false
            selector = GradientDrawable() // no grey highlight box
            adapter = this@LibraryActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> openBook(books[pos].id) }
            setOnItemLongClickListener { _, _, pos, _ -> bookOptions(books[pos]); true }
        }
        body.addView(grid, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        empty = TextView(this).apply {
            text = "Your library is empty.\n\nTap “Open PDF” to add a book,\nor open any PDF with Folio from\nyour Files app, email or WhatsApp."
            textSize = 16f
            typeface = Typeface.SERIF
            gravity = Gravity.CENTER
            setTextColor(muted)
            setPadding(dp(32), 0, dp(32), dp(80))
        }
        body.addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        setContentView(root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, 0)
            grid.setPadding(dp(18), dp(8), dp(18), b.bottom + dp(24))
            insets
        }
    }

    private fun refresh() {
        books = Library.all(this)
        countView.text = when (books.size) {
            0 -> "No books yet"
            1 -> "1 book"
            else -> "${books.size} books"
        }
        empty.visibility = if (books.isEmpty()) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun openBook(id: String) {
        startActivity(Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_ID, id))
    }

    private fun bookOptions(b: Book) {
        val hasPw = Secrets.has(this, b.id)
        val items = ArrayList<String>()
        if (hasPw) items += "Forget saved password"
        items += "Remove from library"
        AlertDialog.Builder(this)
            .setTitle(b.title)
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "Forget saved password" -> {
                        Secrets.forget(this, b.id)
                        Session.passwords.remove(b.id)
                        Toast.makeText(this, "Password forgotten", Toast.LENGTH_SHORT).show()
                    }
                    "Remove from library" -> confirmRemove(b)
                }
            }
            .show()
    }

    private fun confirmRemove(b: Book) {
        AlertDialog.Builder(this)
            .setTitle("Remove “${b.title}”?")
            .setMessage("Folio's copy, reading position and saved password will be deleted. Your original file is not touched.")
            .setPositiveButton("Remove") { _, _ ->
                Library.remove(this, b.id)
                thumbs.remove(b.id)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // =====================================================================
    // Importing
    // =====================================================================

    private fun pickPdf() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/pdf")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_OPEN)
    }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri != null) importUris(listOf(uri))
    }

    private fun importUris(uris: List<Uri>) {
        showBusy()
        io.execute {
            val added = ArrayList<String>()
            var error: String? = null
            for (u in uris) {
                try {
                    added += importOne(u)
                } catch (e: Exception) {
                    error = e.message ?: e.toString()
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                hideBusy()
                refresh()
                if (error != null) Toast.makeText(this, "Couldn't add file: $error", Toast.LENGTH_LONG).show()
                if (added.size == 1) openBook(added[0])
            }
        }
    }

    /** Copies the PDF into private storage (so it can always be reopened) and returns its id. */
    private fun importOne(uri: Uri): String {
        val name = displayName(uri)?.removeSuffix(".pdf")?.removeSuffix(".PDF")?.takeIf { it.isNotBlank() } ?: "Untitled"
        val dir = Library.booksDir(this)
        val tmp = File(dir, "import-${System.nanoTime()}.tmp")
        val md = MessageDigest.getInstance("SHA-256")
        val head = ByteArray(1024)
        var headLen = 0
        try {
            val input = contentResolver.openInputStream(uri) ?: throw IOException("can't read the file")
            input.use { inp ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (headLen < head.size) {
                            val k = min(n, head.size - headLen)
                            System.arraycopy(buf, 0, head, headLen, k)
                            headLen += k
                        }
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!String(head, 0, headLen, Charsets.ISO_8859_1).contains("%PDF")) throw IOException("this file isn't a PDF")
            val id = md.digest().take(8).joinToString("") { "%02x".format(it) }
            val dest = Library.file(this, id)
            if (dest.exists()) tmp.delete() else if (!tmp.renameTo(dest)) throw IOException("couldn't save the file")
            val existing = Library.get(this, id)
            if (existing == null) Library.save(this, Book(id = id, title = name, addedAt = System.currentTimeMillis()))
            return id
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        } ?: uri.lastPathSegment
    }

    private fun showBusy() {
        if (busy?.isShowing == true) return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(ProgressBar(this@LibraryActivity), LinearLayout.LayoutParams(dp(36), dp(36)))
            addView(TextView(this@LibraryActivity).apply {
                text = "Adding to library…"
                textSize = 16f
                setPadding(dp(18), 0, 0, 0)
            })
        }
        busy = AlertDialog.Builder(this).setView(row).setCancelable(false).show()
    }

    private fun hideBusy() {
        busy?.dismiss()
        busy = null
    }

    // =====================================================================
    // Grid
    // =====================================================================

    private fun thumbFor(b: Book): Bitmap? {
        thumbs[b.id]?.let { return it }
        val f = Library.thumb(this, b.id)
        if (f.exists() && loading.add(b.id)) {
            io.execute {
                val bm = BitmapFactory.decodeFile(f.path)
                runOnUiThread {
                    loading.remove(b.id)
                    if (bm != null && !isDestroyed) {
                        thumbs[b.id] = bm
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        }
        return null
    }

    private inner class Tile : LinearLayout(this@LibraryActivity) {
        val cover = AspectFrame(context, 1.45f)
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val placeholder = TextView(context).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.SERIF
            textSize = 15f
            setPadding(dp(10), dp(10), dp(10), dp(10))
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
        }
        val lock = ImageView(context).apply {
            setImageResource(R.drawable.ic_lock)
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }
        val bar = ProgressLine(context)
        val title = TextView(context).apply {
            textSize = 13.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(7), 0, 0)
        }
        val meta = TextView(context).apply { textSize = 11.5f }

        init {
            orientation = VERTICAL
            cover.addView(placeholder, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            cover.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            cover.addView(lock, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(6), dp(6), 0)
            })
            cover.elevation = dpf(3f)
            cover.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dpf(4f))
                }
            }
            cover.clipToOutline = true
            addView(cover, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(bar, LayoutParams(MATCH_PARENT, dp(3)).apply { topMargin = dp(8) })
            addView(title, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(meta, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            title.setTextColor(fg)
            meta.setTextColor(muted)
            bar.trackColor = Themes.withAlpha(fg, 30)
            bar.fillColor = fg
            lock.imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            lock.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
        }

        fun bind(b: Book) {
            title.text = b.title
            meta.text = when {
                b.pageCount == 0 -> "New"
                b.page == 0 && b.lastOpenedAt == 0L -> "${b.pageCount} pages"
                else -> "${(b.progress * 100).roundToInt()}%  ·  page ${b.page + 1} of ${b.pageCount}"
            }
            bar.progress = if (b.pageCount == 0) 0f else b.progress
            bar.visibility = if (b.pageCount == 0) View.INVISIBLE else View.VISIBLE
            lock.visibility = if (b.encrypted) View.VISIBLE else View.GONE
            val bm = thumbFor(b)
            image.setImageBitmap(bm)
            image.visibility = if (bm != null) View.VISIBLE else View.GONE
            placeholder.text = b.title
            val hue = (b.id.hashCode() and 0x7fffffff) % 360
            val hsv = floatArrayOf(hue.toFloat(), if (night) 0.25f else 0.18f, if (night) 0.32f else 0.86f)
            placeholder.setBackgroundColor(android.graphics.Color.HSVToColor(hsv))
            placeholder.setTextColor(if (night) 0xFFEDE8DF.toInt() else 0xFF2A251E.toInt())
        }
    }

    private inner class BookAdapter : BaseAdapter() {
        override fun getCount() = books.size
        override fun getItem(position: Int) = books[position]
        override fun getItemId(position: Int) = books[position].id.hashCode().toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val t = convertView as? Tile ?: Tile()
            t.bind(books[position])
            return t
        }
    }
}
