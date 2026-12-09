package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Снимок задач в памяти и DTO legacy-схемы v3 (`tasks_local.json`).
 *
 * После перехода на SQLite это не файл локального хранилища: модель осталась
 * ради `TaskMerge`/UI и одноразового чтения старого JSON при миграции
 * (`LegacyJson`). Запись идёт в таблицу `tasks` (`filesDir/taskas.db`).
 *
 * ```json
 * {"version":3,"lastModified":"...","tasks":[{...}],"deleted":[{"id","modified"}]}
 * ```
 */
data class TasksFile(
    @SerializedName("version") var version: Int = CURRENT_VERSION,
    @SerializedName("lastModified") var lastModified: String = "",
    @SerializedName("tasks") var tasks: List<Task> = emptyList(),
    @SerializedName("deleted") var deleted: List<Tombstone> = emptyList()
) {
    companion object {
        /** Версия legacy-формата, которую читает миграция. */
        const val CURRENT_VERSION = 3
    }
}
