package com.folio.reader

import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.pow

/*
 * Mouse and trackpad. A finger drags the page and holds a word to pick it; a mouse has a wheel for
 * the first, and drags or double-clicks for the second.
 */

/**
 * A press of the main button of a mouse or trackpad, asked when it goes down. Two fingers sliding on
 * a trackpad also arrive as a drag, but with no button pressed: that stays a scroll, as with a finger.
 */
fun MotionEvent.isMousePress(): Boolean = actionMasked == MotionEvent.ACTION_DOWN &&
    isFromSource(InputDevice.SOURCE_MOUSE) &&
    buttonState and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY) == 0 &&
    (getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE || buttonState and MotionEvent.BUTTON_PRIMARY != 0)

/** The wheel was turned over the view. With Ctrl it is not a scroll. */
fun MotionEvent.isWheel(): Boolean = actionMasked == MotionEvent.ACTION_SCROLL &&
    isFromSource(InputDevice.SOURCE_CLASS_POINTER) && metaState and KeyEvent.META_CTRL_ON == 0

/** The wheel was turned with Ctrl held down: larger or smaller, instead of up or down. */
fun MotionEvent.isZoomWheel(): Boolean = actionMasked == MotionEvent.ACTION_SCROLL &&
    isFromSource(InputDevice.SOURCE_CLASS_POINTER) && metaState and KeyEvent.META_CTRL_ON != 0

/** How many times larger a turn of the wheel with Ctrl makes things. */
fun MotionEvent.wheelZoom(): Float = ZOOM_STEP.pow(getAxisValue(MotionEvent.AXIS_VSCROLL).coerceIn(-3f, 3f))

/** One step of Ctrl with + or a notch of the wheel. */
const val ZOOM_STEP = 1.2f

/** The other button of a mouse or trackpad goes down. */
fun MotionEvent.isRightPress(): Boolean = actionMasked == MotionEvent.ACTION_DOWN &&
    isFromSource(InputDevice.SOURCE_MOUSE) && buttonState and MotionEvent.BUTTON_SECONDARY != 0

/** How far the wheel moves what is under it, in px: to the right, and down. Shift turns it sideways. */
fun MotionEvent.wheelBy(context: Context): Pair<Float, Float> {
    val vc = ViewConfiguration.get(context)
    val v = getAxisValue(MotionEvent.AXIS_VSCROLL)
    val h = getAxisValue(MotionEvent.AXIS_HSCROLL)
    if (metaState and KeyEvent.META_SHIFT_ON != 0 && h == 0f) return -v * vc.scaledHorizontalScrollFactor to 0f
    return h * vc.scaledHorizontalScrollFactor to -v * vc.scaledVerticalScrollFactor
}

/** Turns the wheel into whole steps, for pages: one a notch, and not faster than pages can turn. */
class WheelSteps {
    private var sum = 0f
    private var lastAt = 0L
    private var stepAt = 0L

    /** 1 for a step on, -1 for a step back, 0 for none yet. */
    fun add(ev: MotionEvent): Int {
        val v = -ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val now = ev.eventTime
        if (now - lastAt > 400 || sum * v < 0) sum = 0f
        lastAt = now
        // some wheels report small parts of a notch
        sum = (sum + v).coerceIn(-1f, 1f)
        if (abs(sum) < 0.99f || now - stepAt < 180) return 0
        val d = if (sum > 0) 1 else -1
        sum = 0f
        stepAt = now
        return d
    }
}
