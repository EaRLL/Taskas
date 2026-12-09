package cafe.`as`.taskas.ui.common

import android.app.Activity
import android.content.Intent
import android.widget.TextView
import androidx.core.content.ContextCompat
import cafe.`as`.taskas.R
import cafe.`as`.taskas.ui.calendar.CalendarActivity
import cafe.`as`.taskas.ui.main.MainActivity
import cafe.`as`.taskas.ui.notes.NotesActivity
import cafe.`as`.taskas.ui.share.ShareActivity

/** Общая нижняя навигация для внутренних экранов. */
object BottomNav {
    enum class Tab { TASKS, NOTES, CALENDAR, SHARE }

    fun bind(activity: Activity, selected: Tab) {
        fun open(target: Class<*>) {
            activity.startActivity(
                Intent(activity, target).addFlags(
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            )
        }

        activity.findViewById<TextView>(R.id.navBottomTasks)?.setOnClickListener {
            open(MainActivity::class.java)
        }
        activity.findViewById<TextView>(R.id.navBottomNotes)?.setOnClickListener {
            open(NotesActivity::class.java)
        }
        activity.findViewById<TextView>(R.id.navBottomCalendar)?.setOnClickListener {
            open(CalendarActivity::class.java)
        }
        activity.findViewById<TextView>(R.id.navBottomShare)?.setOnClickListener {
            open(ShareActivity::class.java)
        }
        activity.findViewById<com.google.android.material.floatingactionbutton.FloatingActionButton>(R.id.fabVoice)
            ?.setOnClickListener { open(MainActivity::class.java) }

        val active = ContextCompat.getColor(activity, R.color.nav_active)
        val inactive = ContextCompat.getColor(activity, R.color.nav_inactive)
        val ids = when (selected) {
            Tab.TASKS -> listOf(R.id.navBottomTasks)
            Tab.NOTES -> listOf(R.id.navBottomNotes)
            Tab.CALENDAR -> listOf(R.id.navBottomCalendar)
            Tab.SHARE -> listOf(R.id.navBottomShare)
        }
        listOf(R.id.navBottomTasks, R.id.navBottomNotes, R.id.navBottomCalendar, R.id.navBottomShare)
            .forEach { id ->
                activity.findViewById<TextView>(id)?.let { tv ->
                    val selectedTab = id in ids
                    val color = if (selectedTab) active else inactive
                    if (id == R.id.navBottomTasks) {
                        val iconRes = if (selectedTab) R.drawable.ic_nav_tasks_filled else R.drawable.ic_nav_tasks
                        tv.setCompoundDrawablesRelativeWithIntrinsicBounds(0, iconRes, 0, 0)
                    }
                    tv.setTextColor(color)
                    tv.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(color)
                    if (selectedTab) {
                        tv.setBackgroundResource(R.drawable.bg_nav_active_pill)
                        tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
                    } else {
                        tv.background = null
                        tv.setTypeface(tv.typeface, android.graphics.Typeface.NORMAL)
                    }
                }
            }    }
}
