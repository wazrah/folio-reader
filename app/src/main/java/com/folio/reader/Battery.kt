package com.folio.reader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager

/** A book left open on the table lets the screen sleep after this many minutes without a touch. */
const val KEEP_AWAKE_MINUTES = 10
/** The same while the phone's Battery Saver is on. */
const val KEEP_AWAKE_MINUTES_SAVING = 3

/**
 * The phone's Battery Saver, as a reader screen follows it between [start] and [stop]. While [on],
 * the screen may sleep sooner, a page slides where it would curl (a third of the drawing), and the
 * Text view of a PDF counts only the sections next to the one being read. "Save battery" in Aa
 * turns all of that off. [changed] hears when [on] has another value.
 */
class Saver(private val context: Context, private val settings: Settings, private val changed: () -> Unit) {
    private val power = context.getSystemService(PowerManager::class.java)

    var on = now()
        private set

    private fun now() = settings.saveBattery && power?.isPowerSaveMode == true

    val awakeMinutes get() = if (on) KEEP_AWAKE_MINUTES_SAVING else KEEP_AWAKE_MINUTES

    /** The page turn to use where [chosen] is the reader's choice. */
    fun turn(chosen: Int) = if (on && chosen == ReaderView.TURN_CURL) ReaderView.TURN_SLIDE else chosen

    fun look() {
        val v = now()
        if (v == on) return
        on = v
        changed()
    }

    private val heard = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = look()
    }

    fun start() {
        context.registerReceiver(heard, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        look()
    }

    fun stop() = context.unregisterReceiver(heard)
}

/** Long work that is done a piece at a time goes on only while the screen it is for can be seen. */
class WhileSeen {
    private var seen = true
    private val waiting = ArrayList<() -> Unit>()

    /** Any thread. Does [work] now, or when the screen is back. */
    fun run(work: () -> Unit) {
        synchronized(this) { if (!seen) { waiting += work; return } }
        work()
    }

    fun start() {
        val now = synchronized(this) { seen = true; waiting.toList().also { waiting.clear() } }
        now.forEach { it() }
    }

    fun stop() = synchronized(this) { seen = false }
}
