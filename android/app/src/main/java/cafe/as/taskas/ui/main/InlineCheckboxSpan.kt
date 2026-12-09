package cafe.`as`.taskas.ui.main

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.style.ReplacementSpan
import cafe.`as`.taskas.R

/**
 * Рисует инлайн-чекбокс вместо текстового префикса `[ ] ` / `[X] `.
 *
 * Оформление повторяет `.task-inline-checkbox` из десктопного CSS:
 * квадрат 18px со скруглением 4px, рамка 2px цветом `text_dim`, у отмеченного —
 * заливка accent и белая галочка.
 */
class InlineCheckboxSpan(context: Context, private val checked: Boolean) : ReplacementSpan() {

    private val density = context.resources.displayMetrics.density
    private val boxSize = 16f * density
    private val gap = 6f * density
    private val radius = 4f * density
    private val strokeWidth = 2f * density

    private val borderColor = context.getColor(R.color.text_secondary)
    private val accentColor = context.getColor(R.color.accent)

    private val rect = RectF()
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = android.graphics.Color.WHITE
    }
    private val checkPath = Path()

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?
    ): Int = (boxSize + gap).toInt()

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        baseline: Int,
        bottom: Int,
        paint: Paint
    ) {
        val boxTop = (top + bottom) / 2f - boxSize / 2f
        rect.set(x, boxTop, x + boxSize, boxTop + boxSize)

        if (checked) {
            boxPaint.style = Paint.Style.FILL
            boxPaint.color = accentColor
            canvas.drawRoundRect(rect, radius, radius, boxPaint)

            checkPath.reset()
            checkPath.moveTo(rect.left + boxSize * 0.24f, rect.top + boxSize * 0.52f)
            checkPath.lineTo(rect.left + boxSize * 0.44f, rect.top + boxSize * 0.72f)
            checkPath.lineTo(rect.left + boxSize * 0.78f, rect.top + boxSize * 0.30f)
            canvas.drawPath(checkPath, checkPaint)
        } else {
            boxPaint.style = Paint.Style.STROKE
            boxPaint.strokeWidth = strokeWidth
            boxPaint.color = borderColor
            canvas.drawRoundRect(rect, radius, radius, boxPaint)
        }
    }
}
