package cafe.`as`.taskas.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TaskPriority
import cafe.`as`.taskas.data.model.TaskState
import cafe.`as`.taskas.data.model.TasksFile
import cafe.`as`.taskas.data.model.Tombstone
import cafe.`as`.taskas.util.DateUtils
import java.util.Locale

/**
 * SQL-доступ к таблице `tasks`. Живые записи и надгробия (`deleted = 1`)
 * лежат в одной таблице — так удаление переживает синхронизацию.
 */
internal class TaskDao(private val db: SQLiteDatabase) {

    private data class Row(
        val id: String,
        val text: String,
        val state: Int,
        val wasRed: Int,
        val hasDue: Int,
        val dueDate: String?,
        val priority: Int,
        val extra1: String,
        val extra2: String,
        val extra3: String,
        val extra4: String,
        val extra5: String,
        val updatedAt: String,
        val deleted: Int,
        val rev: Long
    ) {
        fun toTask(): Task {
            val due = TaskDao.parseDue(dueDate)
            return Task(
                id = id,
                text = text,
                state = TaskState.fromInt(state),
                wasRed = wasRed != 0,
                hasDue = hasDue != 0,
                dueYear = due?.first ?: 0,
                dueMonth = due?.second ?: 0,
                dueDay = due?.third ?: 0,
                priority = TaskPriority.fromInt(priority),
                extra1 = extra1,
                extra2 = extra2,
                extra3 = extra3,
                extra4 = extra4,
                extra5 = extra5,
                modified = updatedAt,
                rev = rev
            )
        }
    }

    fun loadSnapshot(): TasksFile {
        val rows = loadRows()
        return TasksFile(
            tasks = rows.filter { it.deleted == 0 }.map { it.toTask() },
            deleted = rows.filter { it.deleted != 0 }
                .map { Tombstone(id = it.id, modified = it.updatedAt) }
        )
    }

    fun loadTasks(): List<Task> = loadRows().filter { it.deleted == 0 }.map { it.toTask() }

    fun loadTombstones(): List<Tombstone> = loadRows().filter { it.deleted != 0 }
        .map { Tombstone(id = it.id, modified = it.updatedAt) }

    /**
     * Синхронизировать таблицу с полным снимком.
     *
     * @param enqueue писать ли outbox-пометки (UI — да, сохранение результата
     * синхронизации — нет: серверные данные не должны считаться локальной
     * правкой).
     * @param replaceAll `true` — снимок подтверждён как полный (UI после
     * успешного чтения или `saveFromSync`): строки, которых нет в снимке,
     * получают надгробие. `false` — неполный снимок не имеет права удалять
     * отсутствующие строки; после ошибки чтения надгробия не создаются.
     *
     * Вызывающий обязан открыть транзакцию.
     */
    fun save(
        tasks: List<Task>,
        tombstones: List<Tombstone>,
        enqueue: Boolean,
        replaceAll: Boolean
    ): Boolean {
        val current = loadRows().associateBy { it.id }
        val aliveIds = HashSet<String>(tasks.size)
        val tombIds = HashSet<String>(tombstones.size)

        for (task in tasks) {
            if (task.id.isBlank()) continue
            aliveIds += task.id
            val row = current[task.id]
            if (row != null && row.deleted == 0 && row.toTask() == task) continue
            writeTask(row, task)
            if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_TASKS, task.id, Outbox.OP_UPSERT)
        }

        for (tomb in tombstones) {
            if (tomb.id.isBlank()) continue
            tombIds += tomb.id
            val row = current[tomb.id]
            if (row != null && row.deleted != 0 && row.updatedAt == tomb.modified) continue
            writeTombstone(row, tomb)
            if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_TASKS, tomb.id, Outbox.OP_DELETE)
        }

        // Строки, которых нет ни среди живых, ни среди надгробий.
        // Только подтверждённый полный снимок может их удалить/пометить.
        if (replaceAll) {
            for ((id, row) in current) {
                if (id in aliveIds || id in tombIds) continue
                if (row.deleted != 0) {
                    // Надгробие больше не нужно (например, сервер выполнил полную
                    // сверку) — удаляем строку совсем.
                    db.delete("tasks", "id = ?", arrayOf(id))
                } else {
                    // Защита от «потерянной» записи: без надгробия она воскресла бы
                    // из серверной копии. Фиксируем удаление.
                    writeTombstone(row, Tombstone(id, DateUtils.nowModified()))
                    if (enqueue) OutboxSql.enqueue(db, Outbox.ENTITY_TASKS, id, Outbox.OP_DELETE)
                }
            }
        }
        return true
    }

    // ------------------------------------------------------------------
    // Запись
    // ------------------------------------------------------------------

    private fun writeTask(row: Row?, task: Task) {
        val values = ContentValues().apply {
            put("id", task.id)
            put("text", task.text)
            put("state", task.state.value)
            put("was_red", if (task.wasRed) 1 else 0)
            put("has_due", if (task.hasDue) 1 else 0)
            val due = dueDateOf(task)
            if (due == null) putNull("due_date") else put("due_date", due)
            put("priority", task.priority.value)
            put("extra1", task.extra1)
            put("extra2", task.extra2)
            put("extra3", task.extra3)
            put("extra4", task.extra4)
            put("extra5", task.extra5)
            put("updated_at", task.modified)
            put("deleted", 0)
            put("rev", task.rev)
        }
        upsert(db, "tasks", "id", task.id, values)
    }

    private fun writeTombstone(row: Row?, tomb: Tombstone) {
        val values = ContentValues().apply {
            put("id", tomb.id)
            put("text", "")
            put("state", TaskState.NORMAL.value)
            put("was_red", 0)
            put("has_due", 0)
            putNull("due_date")
            put("priority", TaskPriority.NONE.value)
            put("extra1", "")
            put("extra2", "")
            put("extra3", "")
            put("extra4", "")
            put("extra5", "")
            put("updated_at", tomb.modified)
            put("deleted", 1)
            put("rev", row?.rev ?: 0L)
        }
        upsert(db, "tasks", "id", tomb.id, values)
    }

    // ------------------------------------------------------------------
    // Чтение
    // ------------------------------------------------------------------

    private fun loadRows(): List<Row> {
        val rows = ArrayList<Row>()
        db.rawQuery(
            "SELECT id, text, state, was_red, has_due, due_date, priority, " +
                "extra1, extra2, extra3, extra4, extra5, updated_at, deleted, rev " +
                "FROM tasks ORDER BY rowid ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows += Row(
                    id = cursor.getString(0),
                    text = cursor.getString(1) ?: "",
                    state = cursor.getInt(2),
                    wasRed = cursor.getInt(3),
                    hasDue = cursor.getInt(4),
                    dueDate = if (cursor.isNull(5)) null else cursor.getString(5),
                    priority = cursor.getInt(6),
                    extra1 = cursor.getString(7) ?: "",
                    extra2 = cursor.getString(8) ?: "",
                    extra3 = cursor.getString(9) ?: "",
                    extra4 = cursor.getString(10) ?: "",
                    extra5 = cursor.getString(11) ?: "",
                    updatedAt = cursor.getString(12) ?: "",
                    deleted = cursor.getInt(13),
                    rev = cursor.getLong(14)
                )
            }
        }
        return rows
    }

    companion object {
        /** `due_date` в локальной БД — ISO `YYYY-MM-DD` (как на сервере). */
        fun dueDateOf(task: Task): String? {
            if (!task.hasDue) return null
            if (task.dueYear <= 0 || task.dueMonth !in 1..12 || task.dueDay !in 1..31) return null
            return String.format(Locale.ROOT, "%04d-%02d-%02d", task.dueYear, task.dueMonth, task.dueDay)
        }

        fun parseDue(raw: String?): Triple<Int, Int, Int>? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split("-")
            if (parts.size != 3) return null
            val year = parts[0].toIntOrNull() ?: return null
            val month = parts[1].toIntOrNull() ?: return null
            val day = parts[2].toIntOrNull() ?: return null
            if (year <= 0 || month !in 1..12 || day !in 1..31) return null
            return Triple(year, month, day)
        }
    }
}

/** UPDATE-or-INSERT по уникальному ключу, сохраняя rowid существующей строки. */
internal fun upsert(db: SQLiteDatabase, table: String, keyColumn: String, key: String, values: ContentValues) {
    val updated = db.update(table, values, "$keyColumn = ?", arrayOf(key))
    if (updated == 0) db.insertOrThrow(table, null, values)
}
