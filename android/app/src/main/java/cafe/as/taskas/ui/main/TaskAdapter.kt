package cafe.`as`.taskas.ui.main

import android.graphics.Paint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TaskPriority
import cafe.`as`.taskas.data.model.TaskState
import cafe.`as`.taskas.util.DateUtils
import cafe.`as`.taskas.util.TextUtils
import com.google.android.material.card.MaterialCardView

class TaskAdapter(
    private var items: List<Task> = emptyList(),
    private val onTaskDoubleTap: (Task, View) -> Unit,
    private val onCheckboxClick: (Task) -> Unit,
    private val onShowCompletedClick: () -> Unit,
    /** Клик по инлайн-чекбоксу `[ ]`/`[X]` в начале строки: (задача, новый текст). */
    private val onToggleInlineCheckbox: (Task, String) -> Unit = { _, _ -> }
) : RecyclerView.Adapter<TaskAdapter.TaskViewHolder>() {

    companion object {
        private const val TYPE_TASK = 0
        private const val TYPE_HIDDEN_MARKER = 1
        private const val MARKER_ID = "HIDDEN_MARKER"
    }

    fun submitList(newItems: List<Task>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int {
        return if (items[position].id == MARKER_ID) TYPE_HIDDEN_MARKER else TYPE_TASK
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TaskViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_task, parent, false)
        return TaskViewHolder(view)
    }

    override fun onBindViewHolder(holder: TaskViewHolder, position: Int) {
        val task = items[position]
        if (task.id == MARKER_ID) holder.bindMarker(task.text)
        else holder.bind(task)
    }

    override fun getItemCount(): Int = items.size

    inner class TaskViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardContainer: MaterialCardView = itemView.findViewById(R.id.rowContainer)
        private val ivCheck: ImageView = itemView.findViewById(R.id.ivCheck)
        private val ivPriority: ImageView = itemView.findViewById(R.id.ivPriority)
        private val tvText: TextView = itemView.findViewById(R.id.tvText)
        private val tvLabels: TextView = itemView.findViewById(R.id.tvLabels)
        private val tvDue: DueBadgeView = itemView.findViewById(R.id.tvDue)
        private val contentLayout: LinearLayout = itemView.findViewById(R.id.contentLayout)

        private val basePaddingTop = contentLayout.paddingTop
        private val basePaddingBottom = contentLayout.paddingBottom
        private val basePaddingLeft = contentLayout.paddingLeft
        private val basePaddingRight = contentLayout.paddingRight

        fun bindMarker(text: String) {
            val context = itemView.context
            cardContainer.setCardBackgroundColor(context.getColor(R.color.panel_main))
            ivCheck.visibility = View.GONE
            ivPriority.visibility = View.GONE
            tvDue.visibility = View.GONE
            tvLabels.visibility = View.GONE
            tvText.text = text
            tvText.gravity = android.view.Gravity.CENTER
            tvText.setTextColor(context.getColor(R.color.text_secondary))
            tvText.paintFlags = 0
            tvText.setPadding(0, 16, 0, 16)
            contentLayout.setPadding(basePaddingLeft, basePaddingTop, basePaddingRight, basePaddingBottom)
            itemView.setOnClickListener { onShowCompletedClick() }
            itemView.setOnLongClickListener(null)
        }

        fun bind(task: Task) {
            val context = itemView.context

            // Сброс видимости и стилей
            ivCheck.visibility = View.VISIBLE
            ivPriority.visibility = View.VISIBLE
            tvText.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            tvText.setPadding(0, 0, 0, 0)

            val bgColor = when (task.state) {
                TaskState.RED -> context.getColor(R.color.row_red)
                else -> context.getColor(R.color.row_normal)
            }
            cardContainer.setCardBackgroundColor(bgColor)

            // Текст задачи + стилизация хештегов
            val spannable = android.text.SpannableString(task.text)
            val hashtags = TextUtils.findHashtags(task.text)
            val hashtagColor = context.getColor(R.color.accent)
            val hashtagBg = context.getColor(R.color.hashtag_bg)

            for (span in hashtags) {
                val tag = task.text.substring(span.start, span.end)

                spannable.setSpan(
                    android.text.style.BackgroundColorSpan(hashtagBg),
                    span.start, span.end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(
                    android.text.style.ForegroundColorSpan(hashtagColor),
                    span.start, span.end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(
                    object : android.text.style.ClickableSpan() {
                        override fun onClick(widget: View) {
                            (context as? MainActivity)?.onHashtagClicked(tag)
                        }
                        override fun updateDrawState(ds: android.text.TextPaint) {
                            super.updateDrawState(ds)
                            ds.color = hashtagColor
                            ds.isUnderlineText = false
                        }
                    },
                    span.start, span.end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            // Инлайн-чекбоксы: префикс "[ ] " / "[X] " в начале строки заменяется
            // квадратом, клик переключает только символ внутри скобок (состояние
            // задачи при этом не меняется — как на десктопе).
            for (lineStart in TextUtils.lineStarts(task.text)) {
                val checked = TextUtils.parseInlineCheckboxAt(task.text, lineStart) ?: continue
                val spanEnd = lineStart + 4
                spannable.setSpan(
                    InlineCheckboxSpan(context, checked),
                    lineStart, spanEnd,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(
                    object : android.text.style.ClickableSpan() {
                        override fun onClick(widget: View) {
                            val updated = TextUtils.toggleInlineCheckbox(task.text, lineStart)
                            if (updated != task.text) onToggleInlineCheckbox(task, updated)
                        }

                        override fun updateDrawState(ds: android.text.TextPaint) {
                            super.updateDrawState(ds)
                            ds.isUnderlineText = false
                            ds.bgColor = android.graphics.Color.TRANSPARENT
                        }
                    },
                    lineStart, spanEnd,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }

            val firstLineEnd = spannable.indexOf('\n').let { if (it > 0) it else spannable.length }
            if (firstLineEnd > 0) {
                spannable.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    0, firstLineEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            tvText.text = spannable
            tvText.movementMethod = android.text.method.LinkMovementMethod.getInstance()
            tvText.highlightColor = android.graphics.Color.TRANSPARENT

            if (task.state == TaskState.DONE) {
                tvText.paintFlags = tvText.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                tvText.setTextColor(context.getColor(R.color.text_secondary))
                ivPriority.alpha = 0.5f
                ivCheck.alpha = 0.7f
            } else {
                tvText.paintFlags = tvText.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                tvText.setTextColor(context.getColor(R.color.text_primary))
                ivPriority.alpha = 1.0f
                ivCheck.alpha = 1.0f
            }

            // Чекбокс
            ivCheck.setImageResource(
                if (task.state == TaskState.DONE) R.drawable.ic_checked else R.drawable.ic_unchecked
            )
            ivCheck.setOnClickListener { onCheckboxClick(task) }

            // Приоритет
            val priorityRes = when (task.priority) {
                TaskPriority.INFO -> R.drawable.ic_priority_info
                TaskPriority.URGENT -> R.drawable.ic_priority_urgent
                TaskPriority.HIGH -> R.drawable.ic_priority_high
                TaskPriority.MEDIUM -> R.drawable.ic_priority_medium
                TaskPriority.LOW -> R.drawable.ic_priority_low
                TaskPriority.NONE -> null
            }
            if (priorityRes != null) {
                ivPriority.setImageResource(priorityRes)
                ivPriority.alpha = if (task.state == TaskState.DONE) 0.5f else 1.0f
            } else {
                ivPriority.visibility = View.INVISIBLE
            }

            // Метки
            val labels = TextUtils.splitLabels(task.extra1)
            if (labels.isNotEmpty()) {
                tvLabels.visibility = View.VISIBLE
                tvLabels.textSize = 13f
                val sb = android.text.SpannableStringBuilder()
                val labelColor = context.getColor(R.color.hashtag_text)
                val labelBg = context.getColor(R.color.hashtag_bg)
                val padH = (6 * context.resources.displayMetrics.density)
                val radius = (6 * context.resources.displayMetrics.density)

                for ((index, label) in labels.withIndex()) {
                    if (index > 0) sb.append("  ")
                    val start = sb.length
                    sb.append(label)
                    val labelForClick = label
                    sb.setSpan(
                        object : android.text.style.ReplacementSpan() {
                            override fun getSize(
                                paint: Paint,
                                text: CharSequence,
                                start: Int,
                                end: Int,
                                fm: Paint.FontMetricsInt?
                            ): Int {
                                if (fm != null) {
                                    val pfm = paint.fontMetricsInt
                                    fm.ascent = pfm.ascent
                                    fm.descent = pfm.descent
                                    fm.top = pfm.top
                                    fm.bottom = pfm.bottom
                                }
                                return Math.round(paint.measureText(text, start, end) + padH * 2)
                            }

                            override fun draw(
                                canvas: android.graphics.Canvas,
                                text: CharSequence,
                                start: Int,
                                end: Int,
                                x: Float,
                                top: Int,
                                y: Int,
                                bottom: Int,
                                paint: Paint
                            ) {
                                val textWidth = paint.measureText(text, start, end)
                                val fm = paint.fontMetrics
                                val rectTop = y + fm.ascent - 2f
                                val rectBottom = y + fm.descent + 2f
                                val rect = android.graphics.RectF(x, rectTop, x + textWidth + padH * 2, rectBottom)
                                val savedColor = paint.color
                                paint.color = labelBg
                                canvas.drawRoundRect(rect, radius, radius, paint)
                                paint.color = labelColor
                                canvas.drawText(text, start, end, x + padH, y.toFloat(), paint)
                                paint.color = savedColor
                            }
                        },
                        start, sb.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    sb.setSpan(
                        object : android.text.style.ClickableSpan() {
                            override fun onClick(widget: View) {
                                (context as? MainActivity)?.onLabelClicked(labelForClick)
                            }

                            override fun updateDrawState(ds: android.text.TextPaint) {
                                super.updateDrawState(ds)
                                ds.color = labelColor
                                ds.isUnderlineText = false
                            }
                        },
                        start, sb.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                tvLabels.text = sb
                tvLabels.setTextColor(labelColor)
                tvLabels.movementMethod = android.text.method.LinkMovementMethod.getInstance()
                tvLabels.highlightColor = android.graphics.Color.TRANSPARENT
            } else {
                tvLabels.visibility = View.GONE
                tvLabels.movementMethod = null
            }

            // Срок
            if (task.hasDue) {
                tvDue.visibility = View.VISIBLE
                tvDue.text = DateUtils.formatDueWithRelative(
                    task.dueYear, task.dueMonth, task.dueDay,
                    task.state == TaskState.DONE
                ).replace(Regex("\\s+\\d{2}\\.\\d{2}\\.\\d{4}$"), "")
                if (task.state == TaskState.DONE) {
                    tvDue.setTextColor(context.getColor(R.color.text_secondary))
                } else {
                    val daysLeft = DateUtils.daysBetweenToday(task.dueYear, task.dueMonth, task.dueDay)
                    tvDue.setTextColor(context.getColor(
                        if (daysLeft <= 1) R.color.due_red else R.color.text_secondary
                    ))
                }
                contentLayout.setPadding(
                    basePaddingLeft,
                    (24 * context.resources.displayMetrics.density).toInt(),
                    basePaddingRight,
                    basePaddingBottom
                )
            } else {
                tvDue.visibility = View.GONE
                contentLayout.setPadding(basePaddingLeft, basePaddingTop, basePaddingRight, basePaddingBottom)
            }

            // Одинарный клик — ничего. Двойной клик — PopupMenu.
            val gestureDetector = android.view.GestureDetector(
                context,
                object : android.view.GestureDetector.SimpleOnGestureListener() {
                    override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                        onTaskDoubleTap(task, itemView)
                        return true
                    }
                }
            )
            itemView.setOnTouchListener { _, event ->
                gestureDetector.onTouchEvent(event)
                false
            }
            itemView.setOnClickListener(null)
            itemView.setOnLongClickListener(null)

// Пробрасываем touch-события с tvText и tvLabels в gestureDetector,
// чтобы двойной тап работал даже по тексту (LinkMovementMethod перехватывает их).
            val childTouchListener = View.OnTouchListener { _, event ->
                gestureDetector.onTouchEvent(event)
                false // false = событие также доходит до ClickableSpan (клик по хештегу работает)
            }
            tvText.setOnTouchListener(childTouchListener)
            tvLabels.setOnTouchListener(childTouchListener)
        }
    }
}