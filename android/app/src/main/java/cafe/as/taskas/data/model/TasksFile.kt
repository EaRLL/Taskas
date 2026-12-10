package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Снимок задач в памяти: живые задачи и надгробия.
 *
 * Это не формат файла — хранилище работает с таблицей `tasks`
 * (`filesDir/taskas.db`). Модель осталась ради `TasksStore` и UI.
 */
data class TasksFile(
    @SerializedName("tasks") var tasks: List<Task> = emptyList(),
    @SerializedName("deleted") var deleted: List<Tombstone> = emptyList()
)
