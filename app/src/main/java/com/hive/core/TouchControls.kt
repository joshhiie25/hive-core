package com.hive.core

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * On-screen controls drawn over the game: a d-pad (an analog stick on N64), the buttons of the system, and a menu button
 * that is always there. Positions are fractions of the view, radii fractions of its height. Several fingers at once.
 * shortcut: fixed layouts per system (no editing, no resizing, no haptics); upgrade when users ask to move buttons.
 */
class TouchControls(
    context: Context,
    system: String,
    private val onMenu: () -> Unit,
    /** buttons (Pad bits), stick x and y (-32768..32767, y down) */
    private val onChange: (Int, Int, Int) -> Unit,
) : View(context) {
    private class El(val bit: Int, val label: String, val x: Float, val y: Float, val r: Float)

    private val analog = system == "n64" || system == "psp" || system == "dreamcast"
    private val stickX = 0.14f
    private val stickY = 0.66f
    private val stickR = 0.17f
    private val els = layout(system)
    private var pressed = 0
    private var knobX = 0f
    private var knobY = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = android.graphics.Path()

    /** DS: a touch on the picture (not on a control) is a finger on the bottom screen. [videoRect] is where the picture sits in this view. */
    var onPointer: ((down: Boolean, x: Int, y: Int) -> Unit)? = null
    var videoRect: (() -> RectF)? = null

    /** The d-pad and buttons are hidden when a physical pad is in use; the menu button stays. */
    var shown = true
        set(v) {
            field = v
            if (!v) { pressed = 0; knobX = 0f; knobY = 0f; onChange(0, 0, 0) }
            invalidate()
        }

    private fun layout(system: String): List<El> {
        fun b(bit: Int, label: String, x: Float, y: Float, r: Float = 0.085f) = El(bit, label, x, y, r)
        val small = 0.05f
        val startSelect = listOf(b(Pad.SELECT, "SEL", 0.42f, 0.92f, small), b(Pad.START, "START", 0.58f, 0.92f, small))
        val shoulders = listOf(b(Pad.L, "L", 0.08f, 0.13f, 0.07f), b(Pad.R, "R", 0.92f, 0.13f, 0.07f))
        return when (system) {
            "gba" -> listOf(b(Pad.A, "A", 0.92f, 0.62f), b(Pad.B, "B", 0.81f, 0.74f)) + startSelect + shoulders
            "nds" -> listOf(
                b(Pad.A, "A", 0.93f, 0.58f, 0.07f), b(Pad.B, "B", 0.85f, 0.72f, 0.07f),
                b(Pad.X, "X", 0.85f, 0.44f, 0.07f), b(Pad.Y, "Y", 0.77f, 0.58f, 0.07f),
            ) + startSelect + shoulders
            "snes" -> listOf(
                b(Pad.A, "A", 0.93f, 0.62f, 0.075f), b(Pad.B, "B", 0.84f, 0.76f, 0.075f),
                b(Pad.X, "X", 0.84f, 0.48f, 0.075f), b(Pad.Y, "Y", 0.75f, 0.62f, 0.075f),
            ) + startSelect + shoulders
            // PlayStation: Hive B/A/Y/X = cross/circle/square/triangle (the cell maps them); L2/R2 under the shoulders. shortcut: digital only, no analog sticks on screen.
            "psx" -> listOf(
                b(Pad.B, "✕", 0.84f, 0.76f, 0.075f), b(Pad.A, "○", 0.93f, 0.62f, 0.075f),
                b(Pad.X, "△", 0.84f, 0.48f, 0.075f), b(Pad.Y, "□", 0.75f, 0.62f, 0.075f),
                b(Pad.ZL, "L2", 0.08f, 0.30f, 0.06f), b(Pad.ZR, "R2", 0.92f, 0.30f, 0.06f),
            ) + startSelect + shoulders
            // PSP: Hive B/A/Y/X = cross/circle/square/triangle (the cell maps them); the left analog stick is the on-screen stick.
            "psp" -> listOf(
                b(Pad.B, "✕", 0.84f, 0.76f, 0.075f), b(Pad.A, "○", 0.93f, 0.62f, 0.075f),
                b(Pad.X, "△", 0.84f, 0.48f, 0.075f), b(Pad.Y, "□", 0.75f, 0.62f, 0.075f),
            ) + startSelect + shoulders
            // Dreamcast: A is the bottom button (Hive B), B on the right (Hive A), X left (Hive Y), Y on top (Hive X); L and R are the analog triggers.
            "dreamcast" -> listOf(
                b(Pad.B, "A", 0.84f, 0.76f, 0.075f), b(Pad.A, "B", 0.93f, 0.62f, 0.075f),
                b(Pad.Y, "X", 0.75f, 0.62f, 0.075f), b(Pad.X, "Y", 0.84f, 0.48f, 0.075f),
                b(Pad.START, "START", 0.50f, 0.92f, small),
            ) + shoulders
            // ScummVM: a touch on the picture is the mouse (the cell gets the pointer); A is the left click, B the right click, X is Esc
            "scummvm" -> listOf(b(Pad.A, "L", 0.92f, 0.62f), b(Pad.B, "R", 0.81f, 0.74f), b(Pad.X, "ESC", 0.92f, 0.40f, small), b(Pad.START, "MENU", 0.50f, 0.92f, small))
            // RPG Maker: A confirms, B cancels, Y runs (hold). Start opens the Player settings. shortcut: no Select, it is a soft reset to the title there.
            "easyrpg" -> listOf(b(Pad.A, "A", 0.92f, 0.62f), b(Pad.B, "B", 0.81f, 0.74f), b(Pad.Y, "Y", 0.81f, 0.50f), b(Pad.START, "START", 0.50f, 0.92f, small))
            "n64" -> listOf(
                b(Pad.A, "A", 0.93f, 0.74f, 0.075f), b(Pad.B, "B", 0.84f, 0.84f, 0.075f),
                b(Pad.X, "C↑", 0.80f, 0.26f, 0.055f), b(Pad.Y, "C←", 0.73f, 0.40f, 0.055f),
                b(Pad.SELECT, "C↓", 0.80f, 0.54f, 0.055f), b(Pad.L3, "C→", 0.87f, 0.40f, 0.055f),
                b(Pad.ZL, "Z", 0.20f, 0.13f, 0.07f), b(Pad.START, "START", 0.50f, 0.92f, small),
            ) + shoulders
            // Arcade (FBNeo): buttons 1-4 on the right, 5 and 6 on the shoulders; Select inserts a coin. The cell maps Hive B/A/Y/X/L/R to 1-6.
            "neogeo", "arcade" -> listOf(
                b(Pad.B, "1", 0.72f, 0.76f, 0.07f), b(Pad.A, "2", 0.82f, 0.68f, 0.07f),
                b(Pad.Y, "3", 0.82f, 0.50f, 0.07f), b(Pad.X, "4", 0.92f, 0.60f, 0.07f),
                b(Pad.SELECT, "COIN", 0.42f, 0.92f, small), b(Pad.START, "START", 0.58f, 0.92f, small),
            ) + shoulders
            // Genesis: the cell maps Hive Y/B/A to the console's A/B/C. shortcut: no X/Y/Z of the 6-button pad on screen, add them when a game needs it.
            "genesis" -> listOf(b(Pad.Y, "A", 0.70f, 0.76f, 0.08f), b(Pad.B, "B", 0.82f, 0.68f, 0.08f), b(Pad.A, "C", 0.94f, 0.60f, 0.08f)) + startSelect
            // Master System and Game Gear: buttons 1 and 2 (Hive B and A); Start is Pause on the Master System. No Select.
            "mastersystem", "gamegear" -> listOf(b(Pad.B, "1", 0.81f, 0.74f), b(Pad.A, "2", 0.92f, 0.62f), b(Pad.START, "START", 0.50f, 0.92f, small))
            else -> listOf(b(Pad.A, "A", 0.92f, 0.62f), b(Pad.B, "B", 0.81f, 0.74f)) + startSelect // gb, gbc, nes
        }
    }

    private fun cx(f: Float) = f * width
    private fun cy(f: Float) = f * height
    private fun menuHit(x: Float, y: Float) = hypot(x - cx(0.5f), y - cy(0.07f)) <= 0.07f * height

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val ending = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        val starting = if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) e.actionIndex else -1
        var bits = 0
        var lx = 0
        var ly = 0
        var ptr = false
        var px = 0
        var py = 0
        val rect = if (onPointer != null) videoRect?.invoke() else null
        knobX = 0f
        knobY = 0f
        for (i in 0 until e.pointerCount) {
            if (ending || i == skip) continue
            val x = e.getX(i)
            val y = e.getY(i)
            if (menuHit(x, y)) {
                if (i == starting) onMenu()
                continue
            }
            var onControl = false
            if (shown) {
            val dx = x - cx(stickX)
            val dy = y - cy(stickY)
            val sr = stickR * height
            if (hypot(dx, dy) <= sr * 1.4f) {
                knobX = (dx / sr).coerceIn(-1f, 1f)
                knobY = (dy / sr).coerceIn(-1f, 1f)
                if (analog) {
                    lx = (knobX * 32767).toInt()
                    ly = (knobY * 32767).toInt()
                } else {
                    if (knobX < -0.35f) bits = bits or Pad.LEFT
                    if (knobX > 0.35f) bits = bits or Pad.RIGHT
                    if (knobY < -0.35f) bits = bits or Pad.UP
                    if (knobY > 0.35f) bits = bits or Pad.DOWN
                }
            }
            if (hypot(dx, dy) <= sr * 1.4f) onControl = true
            for (el in els) if (hypot(x - cx(el.x), y - cy(el.y)) <= el.r * height * 1.25f) { bits = bits or el.bit; onControl = true }
            }
            if (!onControl && !ptr && rect != null && rect.contains(x, y)) {
                ptr = true
                px = ((x - rect.left) / rect.width() * 32767).toInt().coerceIn(0, 32767)
                py = ((y - rect.top) / rect.height() * 32767).toInt().coerceIn(0, 32767)
            }
        }
        onPointer?.invoke(ptr, px, py)
        if (bits and pressed.inv() != 0) performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY) // a tick when a button goes down
        pressed = bits
        invalidate()
        onChange(bits, lx, ly)
        return true
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        // menu button: a small pill with three bars, always visible
        val mw = 0.055f * h
        val mh = 0.034f * h
        paint.style = Paint.Style.FILL
        paint.color = 0x33000000
        c.drawRoundRect(cx(0.5f) - mw, cy(0.07f) - mh, cx(0.5f) + mw, cy(0.07f) + mh, mh, mh, paint)
        paint.color = 0x99FFFFFF.toInt()
        for (k in -1..1) c.drawRoundRect(cx(0.5f) - 0.03f * h, cy(0.07f) + k * 0.016f * h - 0.0035f * h, cx(0.5f) + 0.03f * h, cy(0.07f) + k * 0.016f * h + 0.0035f * h, 4f, 4f, paint)
        if (!shown) return
        // d-pad / stick: a ring with four arrows; the pressed direction lights up, the knob follows the thumb
        val sr = stickR * h
        val x0 = cx(stickX)
        val y0 = cy(stickY)
        paint.style = Paint.Style.FILL
        paint.color = 0x22000000
        c.drawCircle(x0, y0, sr, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = 0x55FFFFFF
        c.drawCircle(x0, y0, sr, paint)
        val dirs = arrayOf(floatArrayOf(0f, -1f, (if (knobY < -0.35f) 1f else 0f)), floatArrayOf(0f, 1f, (if (knobY > 0.35f) 1f else 0f)),
            floatArrayOf(-1f, 0f, (if (knobX < -0.35f) 1f else 0f)), floatArrayOf(1f, 0f, (if (knobX > 0.35f) 1f else 0f)))
        paint.style = Paint.Style.FILL
        for (d in dirs) {
            paint.color = if (d[2] > 0f && !analog) 0xFFFFBF35.toInt() else 0x66FFFFFF
            val ax = x0 + d[0] * sr * 0.74f
            val ay = y0 + d[1] * sr * 0.74f
            val s = sr * 0.13f
            path.reset()
            // a small triangle pointing outwards
            path.moveTo(ax + d[0] * s, ay + d[1] * s)
            path.lineTo(ax - d[0] * s + d[1] * s, ay - d[1] * s + d[0] * s)
            path.lineTo(ax - d[0] * s - d[1] * s, ay - d[1] * s - d[0] * s)
            path.close()
            c.drawPath(path, paint)
        }
        val moving = knobX != 0f || knobY != 0f
        paint.color = if (moving) 0xCCFFFFFF.toInt() else 0x44FFFFFF
        c.drawCircle(x0 + knobX * sr * 0.6f, y0 + knobY * sr * 0.6f, sr * 0.36f, paint)
        for (el in els) {
            val on = pressed and el.bit != 0
            val r = el.r * h * (if (on) 1.06f else 1f)
            paint.style = Paint.Style.FILL
            paint.color = if (on) 0xDDFFBF35.toInt() else 0x33FFFFFF
            c.drawCircle(cx(el.x), cy(el.y), r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = if (on) 0xFFFFE08A.toInt() else 0x77FFFFFF
            c.drawCircle(cx(el.x), cy(el.y), r, paint)
            paint.style = Paint.Style.FILL
            paint.color = if (on) 0xFF101124.toInt() else 0xEEFFFFFF.toInt()
            paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = min(r * (if (el.label.length > 2) 0.5f else 0.9f), r)
            c.drawText(el.label, cx(el.x), cy(el.y) + paint.textSize * 0.35f, paint)
        }
    }
}