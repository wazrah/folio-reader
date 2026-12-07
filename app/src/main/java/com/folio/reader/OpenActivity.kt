package com.folio.reader

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Takes "Open with" and "Share" from other apps and hands the file to the library, in Folio's
 * own task. The library is no longer a single-task activity, so tapping Folio's icon while a
 * book is open brings back the book instead of clearing it away to the library.
 */
class OpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = intent
        val fwd = Intent(src.action).setClass(this, LibraryActivity::class.java)
        if (src.data != null) fwd.setDataAndType(src.data, src.type) else fwd.type = src.type
        src.extras?.let { fwd.putExtras(it) }
        fwd.clipData = src.clipData
        // into Folio's task, back to its library (closing an open book), with the right to read the file
        fwd.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        try {
            startActivity(fwd)
        } catch (_: Exception) {
        }
        finish()
    }
}
