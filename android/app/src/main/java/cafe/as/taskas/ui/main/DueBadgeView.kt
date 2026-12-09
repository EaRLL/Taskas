package cafe.`as`.taskas.ui.main

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView
import cafe.`as`.taskas.R

/** Компактный бейдж срока: красная таблетка как в референсе. */
class DueBadgeView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.overdue_badge_bg)
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val radius = 10f * context.resources.displayMetrics.density

    init {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        gravity = android.view.Gravity.CENTER
        val d = context.resources.displayMetrics.density
        setPadding((8 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
        textSize = 11f
        setTextColor(context.getColor(R.color.overdue_badge_text))

        val icon = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.ic_nav_calendar)
        icon?.setTint(context.getColor(R.color.overdue_badge_text))
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
        compoundDrawablePadding = (3 * d).toInt()
    }

    override fun onDraw(canvas: Canvas) {
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        super.onDraw(canvas)
    }
}
