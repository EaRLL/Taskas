package cafe.`as`.taskas.ui.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat
import cafe.`as`.taskas.R
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Анимированный «орб» голосового помощника.
 *
 * - режим [Mode.LISTENING]: кольцо пульсирующих полос, реагирующих на громкость
 *   микрофона (визуальный «тембр» голоса);
 * - при переходе в [Mode.PROCESSING] полосы плавно гаснут, а вместо них
 *   раскручивается градиентная дуга (обработка);
 * - рисование идёт по кадрам через `postInvalidateOnAnimation`, без таймеров,
 *   поэтому анимация сама останавливается, когда view не виден.
 */
class VoiceOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    enum class Mode { LISTENING, PROCESSING }

    private var mode = Mode.LISTENING
    private var level = 0f
    private var transition = 0f
    private var startedAt = SystemClockNow()

    private val transitionAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 420L
        interpolator = DecelerateInterpolator()
        addUpdateListener {
            transition = it.animatedValue as Float
            invalidate()
        }
    }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val accentWarm = ContextCompat.getColor(context, R.color.quick_fab)
    private val border = ContextCompat.getColor(context, R.color.border)

    init {
        isClickable = false
        isFocusable = false
    }

    fun setMode(newMode: Mode) {
        if (mode == newMode) return
        mode = newMode
        startedAt = SystemClockNow()
        if (newMode == Mode.PROCESSING) transitionAnimator.start() else transitionAnimator.reverse()
        invalidate()
    }

    /** Уровень громкости 0..1 из SpeechRecognizer.onRmsChanged. */
    fun setLevel(newLevel: Float) {
        // Плавное сглаживание, чтобы полосы не дёргались от каждого RMS-сэмпла.
        level = level * 0.65f + newLevel.coerceIn(0f, 1f) * 0.35f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        transitionAnimator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClockNow()
        val seconds = (now - startedAt) / 1000f
        val cx = w / 2f
        val cy = h / 2f
        val maxR = min(w, h) / 2f
        val baseR = maxR * 0.58f

        val listeningAlpha = 1f - transition
        val processingAlpha = transition

        // Пульсирующие кольца: чем громче голос, тем шире и ярче.
        ringPaint.color = accent
        for (i in 0..2) {
            val pulse = 0.5f + 0.5f * sin(seconds * 2.2f - i * 0.9f)
            val radius = baseR * (0.78f + 0.22f * pulse) + maxR * 0.10f * level
            ringPaint.strokeWidth = maxR * 0.018f
            ringPaint.alpha = ((26 + 60 * pulse) * listeningAlpha).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, radius, ringPaint)
        }

        // Полосы «тембра» вокруг центра.
        val bars = 44
        barPaint.strokeWidth = maxR * 0.045f
        for (i in 0 until bars) {
            val angle = (i.toFloat() / bars) * (Math.PI * 2.0).toFloat() + seconds * 0.30f
            val wobble = abs(sin(seconds * 3.1f + i * 0.42f))
            val amplitude = (0.18f + 0.82f * wobble) * (0.35f + level * 1.15f)
            val inner = baseR + maxR * 0.05f
            val outer = inner + maxR * (0.06f + 0.26f * amplitude)
            val x1 = cx + cos(angle) * inner
            val y1 = cy + sin(angle) * inner
            val x2 = cx + cos(angle) * outer
            val y2 = cy + sin(angle) * outer
            // Цвет плавно уходит от акцента к тёплому в зависимости от амплитуды.
            barPaint.color = blend(accent, accentWarm, (amplitude * 0.65f).coerceIn(0f, 1f))
            barPaint.alpha = ((70 + 185 * amplitude) * listeningAlpha).toInt().coerceIn(0, 255)
            canvas.drawLine(x1, y1, x2, y2, barPaint)
        }

        // Крутящаяся градиентная дуга «обработки».
        if (processingAlpha > 0.01f) {
            val rect = RectF(cx - baseR, cy - baseR, cx + baseR, cy + baseR)
            arcPaint.strokeWidth = maxR * 0.055f
            arcPaint.shader = SweepGradient(
                cx, cy,
                intArrayOf(android.graphics.Color.TRANSPARENT, accent, accentWarm),
                floatArrayOf(0f, 0.55f, 1f)
            )
            arcPaint.alpha = (255 * processingAlpha).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.rotate(seconds * 260f, cx, cy)
            canvas.drawArc(rect, -90f, 235f, false, arcPaint)
            canvas.restore()
            arcPaint.shader = null

            // Мягкое «дыхание» внутри дуги.
            ringPaint.color = border
            ringPaint.strokeWidth = maxR * 0.012f
            ringPaint.alpha = (90 * processingAlpha).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, baseR * 0.62f, ringPaint)
        }

        if (isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        val tt = t.coerceIn(0f, 1f)
        val a = ((from ushr 24 and 0xFF) * (1 - tt) + (to ushr 24 and 0xFF) * tt).toInt()
        val r = ((from shr 16 and 0xFF) * (1 - tt) + (to shr 16 and 0xFF) * tt).toInt()
        val g = ((from shr 8 and 0xFF) * (1 - tt) + (to shr 8 and 0xFF) * tt).toInt()
        val b = ((from and 0xFF) * (1 - tt) + (to and 0xFF) * tt).toInt()
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private companion object {
        fun SystemClockNow(): Long = android.os.SystemClock.uptimeMillis()
    }
}
