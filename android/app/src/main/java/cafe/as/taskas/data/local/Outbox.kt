package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone

/**
 * Постоянный набор локальных изменений для отправки на сервер Taskas.
 *
 * В приложении снимок/коммит читает таблицу `outbox` (`SqliteOutbox`).
 * [MemoryOutbox] используется в JVM-тестах (и как эталон семантики поколений):
 * пока идёт push, пользователь может снова изменить сущность; `commit(snapshot)`
 * снимает метку только если поколение не изменилось, поэтому правка,
 * сделанная во время отправки, останется в outbox до следующего цикла.
 *
 * Запись outbox-строки выполняется в той же SQLite-транзакции, что и запись
 * самой сущности (см. `OutboxSql`/`TaskDao`/`NoteDao`).
 */
object Outbox {

    const val ENTITY_TASKS = "tasks"
    const val ENTITY_NOTES = "notes"
    const val ENTITY_NOTE_FOLDERS = "note_folders"

    /** Сущность серверного протокола `note_texts` (отдельно от метаданных заметки). */
    const val ENTITY_NOTE_TEXTS = "note_texts"

    const val OP_UPSERT = "upsert"
    const val OP_DELETE = "delete"

    /** Одна строка таблицы `outbox`. */
    data class Entry(
        val entity: String,
        val id: String,
        val generation: Long,
        val operation: String = OP_UPSERT
    )

    /** Снимок outbox на момент начала push. */
    data class Snapshot(val entries: List<Entry>) {

        fun ids(entity: String): Set<String> =
            entries.asSequence().filter { it.entity == entity }.mapTo(LinkedHashSet()) { it.id }

        val taskIds: Set<String> get() = ids(ENTITY_TASKS)
        val noteIds: Set<String> get() = ids(ENTITY_NOTES)
        val noteTextIds: Set<String> get() = ids(ENTITY_NOTE_TEXTS)
        val folderIds: Set<String> get() = ids(ENTITY_NOTE_FOLDERS)

        fun isEmpty(): Boolean = entries.isEmpty()

        /** Снимок без указанных (entity, id): например, для пропущенных лимитами. */
        fun excluding(keys: Set<Pair<String, String>>): Snapshot {
            if (keys.isEmpty()) return this
            return Snapshot(entries.filterNot { (it.entity to it.id) in keys })
        }

        /**
         * Снимок только с подтверждёнными (entity, id). Подтверждение
         * поколения всё равно проверяет [PendingOutbox.commit]: более новая
         * локальная правка с тем же id не будет снята.
         */
        fun accepting(keys: Set<Pair<String, String>>): Snapshot {
            if (keys.isEmpty()) return Snapshot(emptyList())
            return Snapshot(entries.filter { (it.entity to it.id) in keys })
        }
    }

    /** Порт outbox: в приложении — SQLite, в тестах — [MemoryOutbox]. */
    interface PendingOutbox {
        fun snapshot(): Outbox.Snapshot
        fun commit(snapshot: Outbox.Snapshot)
        fun unmark(entity: String, id: String)
        fun hasDirty(): Boolean
    }

    /** Общий список сущностей для markAll (смена режима/первый push). */
    data class Seed(val entity: String, val id: String, val operation: String)

    /**
     * Развернуть снимки локального состояния в список seed-строк.
     * Живые сущности — `upsert`, надгробия — `delete`.
     */
    fun seedsOf(
        tasks: List<Task>,
        deletedTasks: List<Tombstone>,
        notes: List<Note>,
        deletedNotes: List<Tombstone>,
        folders: List<NoteFolder> = emptyList(),
        deletedFolders: List<Tombstone> = emptyList()
    ): List<Seed> {
        val result = ArrayList<Seed>()
        for (task in tasks) if (task.id.isNotEmpty()) result += Seed(ENTITY_TASKS, task.id, OP_UPSERT)
        for (tomb in deletedTasks) if (tomb.id.isNotEmpty()) result += Seed(ENTITY_TASKS, tomb.id, OP_DELETE)
        for (note in notes) {
            if (note.id.isEmpty()) continue
            result += Seed(ENTITY_NOTES, note.id, OP_UPSERT)
            if (note.hasText) result += Seed(ENTITY_NOTE_TEXTS, note.id, OP_UPSERT)
        }
        for (tomb in deletedNotes) if (tomb.id.isNotEmpty()) result += Seed(ENTITY_NOTES, tomb.id, OP_DELETE)
        for (folder in folders) {
            if (folder.id.isNotEmpty()) result += Seed(ENTITY_NOTE_FOLDERS, folder.id, OP_UPSERT)
        }
        for (tomb in deletedFolders) {
            if (tomb.id.isNotEmpty()) result += Seed(ENTITY_NOTE_FOLDERS, tomb.id, OP_DELETE)
        }
        return result
    }
}

/**
 * In-memory реализация outbox с той же семантикой поколений, что и SQLite.
 * Покрыта JVM-тестами; используется также тестами `ServerSyncSession`.
 */
class MemoryOutbox : Outbox.PendingOutbox {

    private data class Key(val entity: String, val id: String)

    private val entries = LinkedHashMap<Key, Long>()
    private val operations = LinkedHashMap<Key, String>()
    private var generation = 0L

    @Synchronized
    fun mark(entity: String, id: String, operation: String = Outbox.OP_UPSERT) {
        if (id.isEmpty()) return
        val key = Key(entity, id)
        entries[key] = ++generation
        operations[key] = operation
    }

    fun markTask(id: String) = mark(Outbox.ENTITY_TASKS, id)
    fun markNoteMeta(id: String) = mark(Outbox.ENTITY_NOTES, id)
    fun markNoteText(id: String) = mark(Outbox.ENTITY_NOTE_TEXTS, id)
    /** Удобная пометка обеих частей заметки (тесты/полный markAll). */
    fun markNote(id: String) {
        markNoteMeta(id)
        markNoteText(id)
    }
    fun markFolder(id: String) = mark(Outbox.ENTITY_NOTE_FOLDERS, id)

    fun markDeleted(entity: String, id: String) = mark(entity, id, Outbox.OP_DELETE)

    /** Пометить всё локальное (смена режима/первый push). */
    fun markAll(
        tasks: List<Task>,
        deletedTasks: List<Tombstone>,
        notes: List<Note>,
        deletedNotes: List<Tombstone>,
        folders: List<NoteFolder> = emptyList(),
        deletedFolders: List<Tombstone> = emptyList()
    ) {
        for (seed in Outbox.seedsOf(tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders)) {
            mark(seed.entity, seed.id, seed.operation)
        }
    }

    @Synchronized
    override fun snapshot(): Outbox.Snapshot = Outbox.Snapshot(
        entries.map { (key, gen) ->
            Outbox.Entry(key.entity, key.id, gen, operations[key] ?: Outbox.OP_UPSERT)
        }
    )

    @Synchronized
    override fun commit(snapshot: Outbox.Snapshot) {
        for (entry in snapshot.entries) {
            val key = Key(entry.entity, entry.id)
            if (entries[key] == entry.generation) {
                entries.remove(key)
                operations.remove(key)
            }
        }
    }

    @Synchronized
    override fun unmark(entity: String, id: String) {
        val key = Key(entity, id)
        entries.remove(key)
        operations.remove(key)
    }

    @Synchronized
    override fun hasDirty(): Boolean = entries.isNotEmpty()

    @Synchronized
    fun clear() {
        entries.clear()
        operations.clear()
    }
}
