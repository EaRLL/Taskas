package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

enum class TaskState(val value: Int) {
    @SerializedName("0") RED(0),
    @SerializedName("1") NORMAL(1),
    @SerializedName("2") DONE(2);

    companion object {
        fun fromInt(value: Int): TaskState = entries.find { it.value == value } ?: NORMAL
    }
}

enum class TaskPriority(val value: Int) {
    @SerializedName("-1") NONE(-1),
    @SerializedName("0") INFO(0),
    @SerializedName("1") URGENT(1),
    @SerializedName("2") HIGH(2),
    @SerializedName("3") MEDIUM(3),
    @SerializedName("4") LOW(4);

    companion object {
        fun fromInt(value: Int): TaskPriority = entries.find { it.value == value } ?: NONE
    }
}

data class Task(
    @SerializedName("id") var id: String = "",
    @SerializedName("text") var text: String = "",
    @SerializedName("state") var state: TaskState = TaskState.NORMAL,
    @SerializedName("wasRed") var wasRed: Boolean = false,
    @SerializedName("hasDue") var hasDue: Boolean = false,
    @SerializedName("due_year") var dueYear: Int = 0,
    @SerializedName("due_month") var dueMonth: Int = 0,
    @SerializedName("due_day") var dueDay: Int = 0,
    @SerializedName("priority") var priority: TaskPriority = TaskPriority.NONE,
    @SerializedName("extra1") var extra1: String = "",
    @SerializedName("extra2") var extra2: String = "",
    @SerializedName("extra3") var extra3: String = "",
    @SerializedName("extra4") var extra4: String = "",
    @SerializedName("extra5") var extra5: String = "",
    /**
     * Время последнего изменения самой задачи: "YYYY_MM_DD_HH_MM_SS[_mmm]".
     * Ставится приложением при каждой правке задачи (не файла) и обязательно
     * для per-item слияния с десктопной версией (TaskMerge.cpp).
     * Пустое значение допустимо только для задач, ещё ни разу не изменённых
     * этой версией приложения.
     */
    @SerializedName("modified") var modified: String = "",
    /**
     * Ревизия строки на сервере Taskas. Поле есть только в локальной БД
     * (`tasks.rev`); в JSON и в протокол sync.php не пишется. Протокол
     * работает по `base_rev`, поэтому значение носит справочный характер.
     */
    @Transient var rev: Long = 0
) {
    /** Удобный хелпер для получения даты срока (если есть). */
    fun getDueDateOrNull(): Triple<Int, Int, Int>? =
        if (hasDue && dueYear > 0) Triple(dueYear, dueMonth, dueDay) else null
}