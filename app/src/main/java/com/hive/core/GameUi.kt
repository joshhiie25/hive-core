package com.hive.core

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Colours of the Comb/Hive identity (images/Guia.md): night blue, ivory, amber, mint. Drawn in code, nothing is bundled. */
object Theme {
    const val NIGHT = 0xFF101124.toInt()
    const val NIGHT_TOP = 0xFF201F40.toInt()
    const val PANEL = 0xFF1E203A.toInt()
    const val IVORY = 0xFFFFF8E8.toInt()
    const val MUTED = 0xFFB7BAD4.toInt()
    const val AMBER = 0xFFFFBF35.toInt()
    const val MINT = 0xFF51EAD1.toInt()
    const val DANGER = 0xFFFF7A7A.toInt()
}

fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density + .5f).toInt()

private fun pill(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (stroke > 0) setStroke(stroke, strokeColor)
}

/** A ring with an arc that turns: the "something is happening" mark of the loading screen. */
class Spinner(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val box = RectF()
    private var angle = 0f
    private var spinning = true
    private val animator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 1100
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { angle = it.animatedValue as Float; invalidate() }
    }

    fun stop() {
        spinning = false
        animator.cancel()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (spinning) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val w = context.dp(4f).toFloat()
        paint.strokeWidth = w
        box.set(w, w, width - w, height - w)
        paint.color = 0x26FFFFFF
        c.drawOval(box, paint)
        if (spinning) {
            paint.color = Theme.AMBER
            c.drawArc(box, angle - 90f, 95f, false, paint)
            paint.color = Theme.MINT
            c.drawArc(box, angle + 90f, 40f, false, paint)
        }
    }
}

/**
 * Shown the moment a game is opened and until its first picture: the game, the console, what is being done now. When something fails
 * it turns into the error (with a way out) instead of closing by itself, so the message can be read.
 */
class LoadingScreen(context: Context, title: String, subtitle: String, badge: String, cover: Bitmap?) : FrameLayout(context) {
    private val spinner = Spinner(context)
    private val status = TextView(context)
    private val column = LinearLayout(context)
    private var shownAt = System.currentTimeMillis()

    init {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Theme.NIGHT_TOP, Theme.NIGHT))
        isClickable = true // swallows touches so nothing reaches the controls underneath
        column.orientation = LinearLayout.VERTICAL
        column.gravity = Gravity.CENTER_HORIZONTAL
        val mark = FrameLayout(context)
        val d = context.dp(118f)
        mark.addView(spinner, FrameLayout.LayoutParams(d, d, Gravity.CENTER))
        if (cover != null) {
            val img = ImageView(context).apply {
                setImageBitmap(cover)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, context.dp(14f).toFloat())
                }
            }
            mark.addView(img, FrameLayout.LayoutParams(context.dp(76f), context.dp(76f), Gravity.CENTER))
        } else {
            mark.addView(TextView(context).apply {
                text = badge
                gravity = Gravity.CENTER
                setTextColor(Theme.IVORY)
                typeface = Typeface.DEFAULT_BOLD
                textSize = if (badge.length > 3) 13f else 17f
                background = pill(0x1AFFFFFF, context.dp(40f).toFloat())
            }, FrameLayout.LayoutParams(context.dp(80f), context.dp(80f), Gravity.CENTER))
        }
        column.addView(mark, LinearLayout.LayoutParams(d, d))
        column.addView(TextView(context).apply {
            text = title
            setTextColor(Theme.IVORY)
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 2
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(22f) })
        column.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Theme.MUTED)
            textSize = 14f
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(4f) })
        status.apply {
            setTextColor(Theme.MINT)
            textSize = 13f
            gravity = Gravity.CENTER
        }
        column.addView(status, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(20f) })
        addView(column, LayoutParams(-2, -2, Gravity.CENTER))
        addView(TextView(context).apply {
            text = "HIVE"
            setTextColor(0x66FFFFFF)
            textSize = 11f
            letterSpacing = .3f
        }, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = context.dp(18f) })
    }

    fun setStatus(text: String) {
        status.text = text
    }

    /** Fades out once it has been up long enough not to flicker, then removes itself. */
    fun dismiss() {
        val wait = (MIN_MS - (System.currentTimeMillis() - shownAt)).coerceAtLeast(0)
        postDelayed({
            animate().alpha(0f).setDuration(320).withEndAction { (parent as? ViewGroup)?.removeView(this) }.start()
        }, wait)
    }

    /** Replaces the spinner by the failure and offers the way back. */
    fun showError(message: String, onBack: () -> Unit) {
        spinner.stop()
        status.text = message
        status.setTextColor(Theme.DANGER)
        status.textSize = 15f
        column.addView(TextView(context).apply {
            text = "Volver"
            setTextColor(Theme.NIGHT)
            typeface = Typeface.DEFAULT_BOLD
            textSize = 15f
            gravity = Gravity.CENTER
            background = pill(Theme.AMBER, context.dp(14f).toFloat())
            setPadding(context.dp(34f), context.dp(12f), context.dp(34f), context.dp(12f))
            isFocusable = true
            setOnClickListener { onBack() }
            post { requestFocus() }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(22f) })
    }

    private companion object {
        const val MIN_MS = 900L
    }
}

/** A short message over the game (state saved, disc changed...): replaces the system toasts, which look foreign over a game. */
class Notice(context: Context) : TextView(context) {
    init {
        setTextColor(Theme.IVORY)
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        background = pill(0xE61E203A.toInt(), context.dp(20f).toFloat(), context.dp(1f), 0x33FFFFFF)
        setPadding(context.dp(18f), context.dp(9f), context.dp(18f), context.dp(9f))
        alpha = 0f
        visibility = GONE
    }

    fun show(text: String, bad: Boolean = false) {
        this.text = text
        setTextColor(if (bad) Theme.DANGER else Theme.IVORY)
        animate().cancel()
        visibility = VISIBLE
        animate().alpha(1f).setDuration(140).withEndAction {
            animate().alpha(0f).setStartDelay(2200).setDuration(260).withEndAction { visibility = GONE }.start()
        }.start()
    }
}

/** What a row of the pause menu does and how it looks. */
class MenuRow(val label: String, var detail: String? = null, val kind: Kind = Kind.NORMAL, val action: (MenuRow) -> Unit) {
    enum class Kind { PRIMARY, NORMAL, DANGER }

    internal var view: TextView? = null
    internal var detailView: TextView? = null

    fun update(text: String?) {
        detail = text
        detailView?.text = text
    }
}

/**
 * The menu over a paused game: dark panel, the game and its cell on top, rows that take the d-pad focus (A runs the row, B closes).
 * It is a view inside the activity, not a dialog, so it matches the rest and never leaves the game's immersive mode.
 */
class PauseMenu(context: Context, title: String, subtitle: String, rows: List<MenuRow>, private val onClose: () -> Unit) : FrameLayout(context) {
    private val list = LinearLayout(context)
    private val views = mutableListOf<View>()

    init {
        setBackgroundColor(0xB3080914.toInt()) // scrim
        isClickable = true
        setOnClickListener { onClose() }
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(Theme.PANEL, context.dp(22f).toFloat(), context.dp(1f), 0x22FFFFFF)
            setPadding(context.dp(18f), context.dp(18f), context.dp(18f), context.dp(14f))
            isClickable = true // a tap on the panel is not a tap on the scrim
        }
        panel.addView(TextView(context).apply {
            text = title
            setTextColor(Theme.IVORY)
            typeface = Typeface.DEFAULT_BOLD
            textSize = 19f
            maxLines = 2
        })
        panel.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Theme.MINT)
            textSize = 12.5f
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(2f); bottomMargin = context.dp(12f) })
        list.orientation = LinearLayout.VERTICAL
        // the primary and the danger row take the full width, the rest go two by two: the whole menu fits a landscape screen without scrolling
        val half = mutableListOf<MenuRow>()
        fun flush() {
            if (half.isEmpty()) return
            val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            half.forEachIndexed { i, r ->
                line.addView(row(r), LinearLayout.LayoutParams(0, -1, 1f).apply { if (i > 0) marginStart = context.dp(8f) })
            }
            if (half.size == 1) line.addView(View(context), LinearLayout.LayoutParams(0, -1, 1f)) // an odd one keeps its half width
            list.addView(line, LinearLayout.LayoutParams(-1, context.dp(48f)).apply { topMargin = context.dp(8f) })
            half.clear()
        }
        for (r in rows) {
            if (r.kind == MenuRow.Kind.NORMAL) { half += r; if (half.size == 2) flush(); continue }
            flush()
            list.addView(row(r), LinearLayout.LayoutParams(-1, context.dp(48f)).apply { topMargin = context.dp(8f) })
        }
        flush()
        panel.addView(ScrollView(context).apply { addView(list); isVerticalScrollBarEnabled = false }, LinearLayout.LayoutParams(-1, 0, 1f))
        panel.addView(TextView(context).apply {
            text = "A elegir  ·  B cerrar"
            setTextColor(0x88FFFFFF.toInt())
            textSize = 11f
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10f) })
        addView(panel, LayoutParams(context.dp(520f), -2, Gravity.CENTER).apply {
            topMargin = context.dp(12f); bottomMargin = context.dp(12f)
        })
        alpha = 0f
        animate().alpha(1f).setDuration(140).start()
    }

    private fun row(r: MenuRow): View {
        val accent = when (r.kind) { MenuRow.Kind.PRIMARY -> Theme.AMBER; MenuRow.Kind.DANGER -> Theme.DANGER; else -> Theme.IVORY }
        val radius = context.dp(14f).toFloat()
        val idle = pill(if (r.kind == MenuRow.Kind.PRIMARY) 0x26FFBF35 else 0x14FFFFFF, radius)
        val focused = pill(0x40FFBF35, radius, context.dp(2f), Theme.AMBER)
        val bg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), idle)
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(context.dp(16f), 0, context.dp(16f), 0)
            isFocusable = true
            setOnClickListener { r.action(r) }
        }
        row.addView(TextView(context).apply {
            text = r.label
            setTextColor(accent)
            textSize = 15f
            typeface = if (r.kind == MenuRow.Kind.PRIMARY) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val detail = TextView(context).apply {
            text = r.detail ?: ""
            setTextColor(Theme.MUTED)
            textSize = 13f
        }
        row.addView(detail)
        r.view = null
        r.detailView = detail
        views += row
        return row
    }

    fun focusFirst() {
        views.firstOrNull()?.requestFocus()
    }

    /** A row runs on A; B or Back closes. Everything else (the d-pad) is left to the normal focus search. */
    fun clickFocused() {
        findFocus()?.performClick()
    }
}
