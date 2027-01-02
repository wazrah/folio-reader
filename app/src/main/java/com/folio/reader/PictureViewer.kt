package com.folio.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.max
import kotlin.math.min

/**
 * A picture from a PDF's text, on the whole dark screen: pinch or double tap to look closer, drag
 * to move, × or Back to close, and a button to the printed page it is on.
 */
class PictureViewer(private val act: Activity, pageLabel: String, seePage: () -> Unit) {

    private val image = ZoomView(act)
    private val dialog = Dialog(act).apply { requestWindowFeature(Window.FEATURE_NO_TITLE) }

    init {
        val root = FrameLayout(act)
        root.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val close = round(LineIcon.Kind.CLOSE) { dialog.dismiss() }.apply { contentDescription = act.getString(R.string.close) }
        root.addView(close, FrameLayout.LayoutParams(act.dp(48), act.dp(48), Gravity.TOP or Gravity.END))
        val see = act.calmText(pageLabel, 15f, Color.WHITE, CalmType.medium).apply {
            gravity = Gravity.CENTER
            background = pill(act.dpf(100f))
            minimumHeight = act.dp(48)
            setPaddingRelative(act.dp(22), act.dp(13), act.dp(22), act.dp(13))
            pressable(CalmColors(dark = true), act.dpf(100f))
            setOnClickListener { dialog.dismiss(); seePage() }
        }
        root.addView(see, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            (close.layoutParams as FrameLayout.LayoutParams).setMargins(b.left + act.dp(16), b.top + act.dp(12), b.right + act.dp(16), 0)
            (see.layoutParams as FrameLayout.LayoutParams).setMargins(b.left, 0, b.right, b.bottom + act.dp(24))
            image.bars = max(b.top, b.bottom)
            root.requestLayout()
            insets
        }
        dialog.setContentView(root)
        // Esc closes it, as any dialog
        dialog.setOnKeyListener { _, key, e -> e.action == KeyEvent.ACTION_DOWN && e.isCtrlPressed && image.zoomKey(key) }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(0xFF141715.toInt()))
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setDecorFitsSystemWindows(false)
            attributes = attributes.apply {
                fitInsetsTypes = 0
                fitInsetsSides = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            insetsController?.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        }
    }

    fun show() = dialog.show()
    fun dismiss() = dialog.dismiss()
    fun setPicture(b: Bitmap) = image.set(b)

    private fun pill(r: Float) = GradientDrawable().apply { cornerRadius = r; setColor(0x33FFFFFF) }

    private fun round(kind: LineIcon.Kind, onClick: () -> Unit) = FrameLayout(act).apply {
        background = pill(act.dpf(24f))
        addView(icon(kind, Color.WHITE, 20), FrameLayout.LayoutParams(act.dp(20), act.dp(20), Gravity.CENTER))
        pressable(CalmColors(dark = true), act.dpf(24f))
        setOnClickListener { onClick() }
    }

    private fun icon(kind: LineIcon.Kind, color: Int, size: Int) = act.icon(kind, color, size)

    /** Shows a bitmap fitted to the view, and zooms and moves it with the fingers. */
    private class ZoomView(c: Context) : View(c) {
        /** Height of the system bars, kept clear of the picture until it is zoomed. */
        var bars = 0
            set(v) { field = v; settle() }

        private var bmp: Bitmap? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val m = Matrix()
        private val at = RectF()
        private var zoom = 1f
        private var dx = 0f
        private var dy = 0f

        fun set(b: Bitmap) { bmp = b; zoom = 1f; dx = 0f; dy = 0f; invalidate() }

        private fun fit(b: Bitmap) = min(width / b.width.toFloat(), max(1, height - 2 * bars) / b.height.toFloat()) * 0.96f

        /** Keeps the picture from leaving the screen: centred while it fits, edge to edge when it doesn't. */
        private fun settle() {
            val b = bmp ?: return
            val s = fit(b) * zoom
            val x = max(0f, (b.width * s - width) / 2)
            val y = max(0f, (b.height * s - height) / 2)
            dx = dx.coerceIn(-x, x)
            dy = dy.coerceIn(-y, y)
            invalidate()
        }

        private fun zoomTo(z: Float, px: Float, py: Float) {
            val n = z.coerceIn(1f, 8f)
            val k = n / zoom
            dx = (dx + width / 2f - px) * k - width / 2f + px
            dy = (dy + height / 2f - py) * k - height / 2f + py
            zoom = n
            settle()
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = settle()

        override fun onDraw(c: Canvas) {
            val b = bmp ?: return
            val s = fit(b) * zoom
            at.set(0f, 0f, b.width * s, b.height * s)
            at.offset((width - at.width()) / 2 + dx, (height - at.height()) / 2 + dy)
            m.setScale(s, s)
            m.postTranslate(at.left, at.top)
            c.drawBitmap(b, m, paint)
        }

        private val pinch = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY); return true }
        })
        private val drag = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, x: Float, y: Float): Boolean { dx -= x; dy -= y; settle(); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { zoomTo(if (zoom > 1.2f) 1f else 2.5f, e.x, e.y); return true }
        })

        /** Ctrl with +, - or 0. */
        fun zoomKey(key: Int): Boolean {
            val to = when (key) {
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> zoom * ZOOM_STEP
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> zoom / ZOOM_STEP
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> 1f
                else -> return false
            }
            zoomTo(to, width / 2f, height / 2f)
            return true
        }

        /** The wheel moves a picture that is larger than the screen; with Ctrl it makes it larger or smaller. */
        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            if (e.isZoomWheel()) { zoomTo(zoom * e.wheelZoom(), e.x, e.y); return true }
            if (!e.isWheel()) return super.onGenericMotionEvent(e)
            val (x, y) = e.wheelBy(context)
            dx -= x; dy -= y
            settle()
            return true
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            pinch.onTouchEvent(e)
            if (!pinch.isInProgress) drag.onTouchEvent(e)
            return true
        }
    }
}
