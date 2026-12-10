package com.folio.reader

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * The AI apps that "Ask" can hand picked text to. Each one answers in its own app, on the
 * reader's own account, so Folio needs no API key and still never goes online. The names are
 * the apps' own and are not translated.
 */
enum class AiApp(val pkg: String, val label: String) {
    CLAUDE("com.anthropic.claude", "Claude"),
    CHATGPT("com.openai.chatgpt", "ChatGPT"),
    GEMINI("com.google.android.apps.bard", "Gemini");

    fun installed(c: Context): Boolean = try {
        c.packageManager.getPackageInfo(pkg, 0); true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** What happened when Folio tried to hand over a question. */
    enum class Sent { SHARED, COPIED, MISSING }

    /**
     * Opens a fresh chat in this app with [text] in it. The app is started in a new, cleared task:
     * an app that is already open with a chat on screen would otherwise drop the text into that
     * chat's box instead of starting a new one. If the app is installed but takes no shared text,
     * the question goes on the clipboard and the app opens, for the reader to paste.
     */
    fun send(c: Context, text: String): Sent {
        if (!installed(c)) return Sent.MISSING
        val share = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .setPackage(pkg)
            .putExtra(Intent.EXTRA_TEXT, text)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        try {
            c.startActivity(share)
            return Sent.SHARED
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
        val launch = c.packageManager.getLaunchIntentForPackage(pkg) ?: return Sent.MISSING
        c.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
        return try {
            c.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            Sent.COPIED
        } catch (_: ActivityNotFoundException) {
            Sent.MISSING
        } catch (_: SecurityException) {
            Sent.MISSING
        }
    }

    companion object {
        fun of(i: Int): AiApp = entries.getOrElse(i) { CLAUDE }
    }
}
