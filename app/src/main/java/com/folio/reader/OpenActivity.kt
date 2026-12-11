package com.folio.reader

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Takes "Open with" and "Share" from other apps. A single file opened with "Open with" shows the
 * quick preview sheet first (unless it is turned off in Settings); everything else goes to the
 * library, in Folio's own task. The library is no longer a single-task activity, so tapping
 * Folio's icon while a book is open brings back the book instead of clearing it away to the library.
 */
class OpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = intent
        val preview = src.action == Intent.ACTION_VIEW && src.data != null &&
            src.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
            Settings(this).quickPreview
        try {
            startActivity(if (preview) PreviewActivity.intentFor(this, src) else toLibrary(this, src))
        } catch (_: Exception) {
        }
        finish()
    }

    companion object {
        /** The same file, handed to the library: into Folio's task, back to its library (closing an open book), with the right to read the file. */
        fun toLibrary(ctx: android.content.Context, src: Intent): Intent {
            val fwd = Intent(src.action).setClass(ctx, LibraryActivity::class.java)
            if (src.data != null) fwd.setDataAndType(src.data, src.type) else fwd.type = src.type
            src.extras?.let { fwd.putExtras(it) }
            fwd.clipData = src.clipData
            fwd.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            return fwd
        }
    }
}
