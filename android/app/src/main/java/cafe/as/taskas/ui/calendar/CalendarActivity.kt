package cafe.`as`.taskas.ui.calendar

import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.local.TasksStore
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TaskState
import cafe.`as`.taskas.ui.common.BottomNav
import cafe.`as`.taskas.ui.main.Session
import java.util.Calendar

/**
 * Календарь Taskas.
 *
 * Текущая версия показывает компактную карточку трёх недель и повестку
 * выбранного дня. Полноценные режимы DAY/MONTH/YEAR и pager-адаптеры были
 * недостижимы (render() всегда вызывал simple-версию), поэтому удалены.
 */
class CalendarActivity : AppCompatActivity() {

    companion object {
        /** Открыть календарь сразу на нужной дате (из голосового помощника). */
        const val EXTRA_DATE_MILLIS = "calendar_extra_date_millis"

        private const val KEY_SELECTED = "calendar_selected"
    }

    private lateinit var tvTitle: TextView
    private lateinit var contentContainer: FrameLayout

    private var selectedDate: Calendar = Calendar.getInstance()

    /** Задачи, прочитанные один раз, а не в onBindViewHolder. */
    private var cachedTasks: List<Task> = emptyList()

    private val monthNamesFull = arrayOf(
        "Январь", "Февраль", "Март", "Апрель", "Май", "Июнь",
        "Июль", "Август", "Сентябрь", "Октябрь", "Ноябрь", "Декабрь"
    )
    private val monthNamesGenitive = arrayOf(
        "января", "февраля", "марта", "апреля", "мая", "июня",
        "июля", "августа", "сентября", "октября", "ноября", "декабря"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calendar)
        BottomNav.bind(this, BottomNav.Tab.CALENDAR)

        findViewById<ImageButton>(R.id.btnCalendarSearch)?.setOnClickListener {
            android.widget.Toast.makeText(
                this, "Поиск по календарю скоро", android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        findViewById<ImageButton>(R.id.btnCalendarMenu)?.setOnClickListener { anchor ->
            val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
            popup.menu.add(0, 1, 0, "Задачи")
            popup.menu.add(0, 2, 1, "Заметки")
            popup.menu.add(0, 3, 2, "Обмен")
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { startActivity(android.content.Intent(this, cafe.`as`.taskas.ui.main.MainActivity::class.java)); true }
                    2 -> { startActivity(android.content.Intent(this, cafe.`as`.taskas.ui.notes.NotesActivity::class.java)); true }
                    3 -> { startActivity(android.content.Intent(this, cafe.`as`.taskas.ui.share.ShareActivity::class.java)); true }
                    else -> false
                }
            }
            popup.show()
        }

        tvTitle = findViewById(R.id.tvCalendarTitle)
        contentContainer = findViewById(R.id.contentContainer)

        val restoredMillis = savedInstanceState?.getLong(KEY_SELECTED, 0L) ?: 0L
        val requestedMillis = intent?.getLongExtra(EXTRA_DATE_MILLIS, 0L) ?: 0L
        selectedDate = Calendar.getInstance().apply {
            val millis = if (restoredMillis > 0L) restoredMillis else requestedMillis
            if (millis > 0L) timeInMillis = millis
        }

        reloadTasks()
        renderSimpleCalendar()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_SELECTED, selectedDate.timeInMillis)
    }

    override fun onResume() {
        super.onResume()
        reloadTasks()
        renderSimpleCalendar()
    }

    override fun onStart() {
        super.onStart()
        Session.ensureUnlocked(this)
    }

    override fun onStop() {
        super.onStop()
        Session.onBackground()
    }

    private fun allTasks(): List<Task> = cachedTasks

    private fun reloadTasks() {
        cachedTasks = TasksStore.load(this).tasks
    }

    private fun renderSimpleCalendar() {
        tvTitle.text = "Календарь"
        contentContainer.removeAllViews()
        val d = resources.displayMetrics.density
        val scroll = android.widget.ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * d).toInt(), (4 * d).toInt(), (16 * d).toInt(), (24 * d).toInt())
        }
        scroll.addView(root)

        val y = selectedDate.get(Calendar.YEAR)
        val m = selectedDate.get(Calendar.MONTH)
        val selectedDay = selectedDate.get(Calendar.DAY_OF_MONTH)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_card)
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (14 * d).toInt())
        }
        card.addView(TextView(this).apply {
            text = "${monthNamesFull[m]} $y"
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron_down, 0)
            compoundDrawablePadding = (8 * d).toInt()
        })

        val daysRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 7f
            setPadding(0, (8 * d).toInt(), 0, 0)
        }
        listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс").forEach { label ->
            daysRow.addView(TextView(this).apply {
                text = label
                gravity = android.view.Gravity.CENTER
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
        card.addView(daysRow)

        val start = (selectedDate.clone() as Calendar).apply {
            val idx = (get(Calendar.DAY_OF_WEEK) + 5) % 7
            add(Calendar.DAY_OF_MONTH, -idx - 7)
        }
        for (week in 0..2) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 7f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (42 * d).toInt()
                )
            }
            for (i in 0..6) {
                val day = (start.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_MONTH, week * 7 + i)
                }
                val dayNum = day.get(Calendar.DAY_OF_MONTH)
                val inMonth = day.get(Calendar.MONTH) == m
                val isSelected = day.get(Calendar.YEAR) == y &&
                    day.get(Calendar.MONTH) == m && dayNum == selectedDay
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    setOnClickListener {
                        selectedDate = day.clone() as Calendar
                        renderSimpleCalendar()
                    }
                }
                cell.addView(TextView(this).apply {
                    text = dayNum.toString()
                    gravity = android.view.Gravity.CENTER
                    textSize = 15f
                    if (isSelected) {
                        setBackgroundResource(R.drawable.bg_calendar_day_today)
                        setTextColor(ContextCompat.getColor(context, R.color.calendar_today_text))
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    } else {
                        setTextColor(
                            ContextCompat.getColor(
                                context,
                                if (inMonth) R.color.text_primary else R.color.text_secondary
                            )
                        )
                        alpha = if (inMonth) 1f else 0.55f
                    }
                    layoutParams = LinearLayout.LayoutParams((30 * d).toInt(), (30 * d).toInt())
                })
                val tasksOnDay = allTasks().filter {
                    it.hasDue && it.dueYear == day.get(Calendar.YEAR) &&
                        it.dueMonth == day.get(Calendar.MONTH) + 1 && it.dueDay == dayNum
                }
                if (tasksOnDay.isNotEmpty()) {
                    cell.addView(View(this).apply {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(ContextCompat.getColor(context, R.color.calendar_dot_red))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            (4 * d).toInt(), (4 * d).toInt()
                        ).apply { topMargin = (2 * d).toInt() }
                    })
                }
                row.addView(cell)
            }
            card.addView(row)
        }
        root.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = (18 * d).toInt() })

        val weekday = when (selectedDate.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "понедельник"; Calendar.TUESDAY -> "вторник"
            Calendar.WEDNESDAY -> "среда"; Calendar.THURSDAY -> "четверг"
            Calendar.FRIDAY -> "пятница"; Calendar.SATURDAY -> "суббота"
            else -> "воскресенье"
        }
        root.addView(TextView(this).apply {
            text = "$selectedDay ${monthNamesGenitive[m]}, $weekday"
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, (10 * d).toInt())
        })

        val agenda = allTasks().filter {
            it.hasDue && it.dueYear == y && it.dueMonth == m + 1 && it.dueDay == selectedDay
        }
        if (agenda.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "На этот день задач нет"
                setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                textSize = 14f
                setPadding(0, (14 * d).toInt(), 0, (14 * d).toInt())
            })
        } else {
            agenda.forEach { task ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    background = ContextCompat.getDrawable(context, R.drawable.bg_card)
                    setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * d).toInt() }
                }
                row.addView(android.widget.ImageView(this).apply {
                    setImageResource(
                        if (task.state == TaskState.DONE) R.drawable.ic_checked else R.drawable.ic_unchecked
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        (24 * d).toInt(), (24 * d).toInt()
                    ).apply { marginEnd = (10 * d).toInt() }
                })
                row.addView(TextView(this).apply {
                    text = task.text
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    textSize = 15f
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                })
                root.addView(row)
            }
        }
        contentContainer.addView(scroll)
    }
}
