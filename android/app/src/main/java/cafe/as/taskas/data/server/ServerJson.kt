package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TaskPriority
import cafe.`as`.taskas.data.model.TaskState
import cafe.`as`.taskas.data.model.Tombstone
import com.google.gson.annotations.SerializedName
import java.time.ZoneId

// =============================================================
// DTO синхронизации с сервером Taskas (Taskas Server):
// POST /api/sync.php. Имена полей — snake_case, как отдаёт сервер.
// =============================================================

/** Изменение задачи в запросе/ответе sync.php. */
data class ServerTaskChange(
    @SerializedName("id") var id: String = "",
    @SerializedName("text") var text: String = "",
    @SerializedName("state") var state: Int = 1,
    @SerializedName("was_red") var wasRed: Int = 0,
    @SerializedName("has_due") var hasDue: Int = 0,
    /** `null` или `"YYYY-MM-DD"`. */
    @SerializedName("due_date") var dueDate: String? = null,
    @SerializedName("priority") var priority: Int = -1,
    @SerializedName("extra1") var extra1: String = "",
    @SerializedName("extra2") var extra2: String = "",
    @SerializedName("extra3") var extra3: String = "",
    @SerializedName("extra4") var extra4: String = "",
    @SerializedName("extra5") var extra5: String = "",
    /** UTC `"YYYY-MM-DD HH:MM:SS.mmm"`. */
    @SerializedName("updated_at") var updatedAt: String = "",
    @SerializedName("deleted") var deleted: Int = 0,
    @SerializedName("rev") var rev: Long = 0
)

/** Изменение метаданных заметки. */
data class ServerNoteChange(
    @SerializedName("id") var id: String = "",
    @SerializedName("title") var title: String = "",
    /**
     * Папка заметки (сущность `note_folders`). Поле может отсутствовать в
     * ответах старых серверов — тогда оно не должно затирать локальную папку.
     */
    @SerializedName("folder_id") var folderId: String? = null,
    @SerializedName("updated_at") var updatedAt: String = "",
    @SerializedName("deleted") var deleted: Int = 0,
    @SerializedName("rev") var rev: Long = 0
)

/** Изменение папки заметок (сущность `note_folders`). */
data class ServerNoteFolderChange(
    @SerializedName("id") var id: String = "",
    @SerializedName("parent_id") var parentId: String = "",
    @SerializedName("name") var name: String = "",
    @SerializedName("color") var color: String = "4F8C75",
    @SerializedName("updated_at") var updatedAt: String = "",
    @SerializedName("deleted") var deleted: Int = 0,
    @SerializedName("rev") var rev: Long = 0
)

/** Изменение текста заметки (отдельная сущность note_texts). */
data class ServerNoteTextChange(
    @SerializedName("note_id") var noteId: String = "",
    @SerializedName("content") var content: String = "",
    @SerializedName("updated_at") var updatedAt: String = "",
    @SerializedName("rev") var rev: Long = 0
)

/** Метаданные файла в sync (Android их не пушит из «Обмена» — только читает). */
data class ServerFileChange(
    @SerializedName("id") var id: String = "",
    @SerializedName("name") var name: String = "",
    @SerializedName("mime") var mime: String = "",
    @SerializedName("size") var size: Long = 0,
    @SerializedName("sha256") var sha256: String = "",
    @SerializedName("updated_at") var updatedAt: String = "",
    @SerializedName("deleted") var deleted: Int = 0,
    @SerializedName("rev") var rev: Long = 0
)

/** Секция `changes` запроса/ответа sync.php. */
data class SyncChanges(
    @SerializedName("tasks") var tasks: List<ServerTaskChange> = emptyList(),
    @SerializedName("note_folders") var noteFolders: List<ServerNoteFolderChange> = emptyList(),
    @SerializedName("notes") var notes: List<ServerNoteChange> = emptyList(),
    @SerializedName("note_texts") var noteTexts: List<ServerNoteTextChange> = emptyList(),
    @SerializedName("files") var files: List<ServerFileChange> = emptyList()
) {
    fun isEmpty(): Boolean =
        tasks.isEmpty() && noteFolders.isEmpty() && notes.isEmpty() &&
            noteTexts.isEmpty() && files.isEmpty()
}

/**
 * Секции pull, которые Android реально применяет в ответе sync.php.
 *
 * `canvases` (холсты), `settings` и `files` Android не обрабатывает и не
 * запрашивает: сервер не тратит на них байтовый бюджет страницы и не присылает
 * лишние тяжёлые строки. Имена — из `sync_parse_pull_sections` сервера.
 */
val ANDROID_PULL_SECTIONS: List<String> = listOf("tasks", "note_folders", "notes", "note_texts")

/** Тело запроса sync.php. */
data class SyncRequest(
    @SerializedName("base_rev") var baseRev: Long = 0,
    @SerializedName("changes") var changes: SyncChanges = SyncChanges(),
    /** Секции pull, которые клиент хочет получить; по умолчанию — поддерживаемые Android. */
    @SerializedName("pull_sections") var pullSections: List<String> = ANDROID_PULL_SECTIONS
)

/** Конфликт из ответа sync.php. */
data class ServerConflict(
    @SerializedName("entity") var entity: String = "",
    @SerializedName("id") var id: String = "",
    @SerializedName("reason") var reason: String = "",
    @SerializedName("server_updated_at") var serverUpdatedAt: String = "",
    @SerializedName("server_rev") var serverRev: Long = 0,
    @SerializedName("client_updated_at") var clientUpdatedAt: String = ""
) {
    val isServerNewer: Boolean get() = reason == "server_newer"
}

/** Ответ sync.php. */
data class SyncResponse(
    @SerializedName("rev") var rev: Long = 0,
    @SerializedName("up_to_date") var upToDate: Boolean = false,
    @SerializedName("changes") var changes: SyncChanges = SyncChanges(),
    @SerializedName("conflicts") var conflicts: List<ServerConflict> = emptyList(),
    @SerializedName("has_more") var hasMore: Boolean = false,
    @SerializedName("reset_required") var resetRequired: Boolean = false,
    @SerializedName("server_time") var serverTime: String = ""
)

// =============================================================
// Маппинг клиент <-> сервер
// =============================================================

/**
 * Лимиты сервера Taskas (см. `cloud/api/sync.php`):
 * текст задачи 256 КиБ, extra1..5 — 255 байт, заметка 1 МиБ, заголовок 255 байт.
 * Превышение не отправляем вовсе: сервер ответил бы `field_too_long`, а
 * обрезать локальные данные нельзя.
 */
object ServerLimits {
    const val MAX_TASK_TEXT_BYTES = 256 * 1024
    const val MAX_NOTE_TEXT_BYTES = 1024 * 1024
    const val MAX_EXTRA_BYTES = 255
    const val MAX_NOTE_TITLE_BYTES = 255
}

/** Чистый маппинг сущностей Taskas <-> DTO сервера Taskas. */
object ServerMapper {

    private val ID_RE = Regex("""[A-Za-z0-9_-]{1,64}""")

    /** id, который сервер примет (как `IsValidEntityId` на десктопе). */
    fun isValidId(id: String): Boolean = id.isNotEmpty() && ID_RE.matches(id)

    fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    fun codePointLength(value: String): Int = value.codePointCount(0, value.length)

    /** Задача из ответа сервера; null — невалидный id. */
    fun taskFrom(change: ServerTaskChange, zone: ZoneId): Task? {
        if (!isValidId(change.id)) return null
        val task = Task(
            id = change.id,
            text = change.text,
            state = TaskState.fromInt(change.state),
            wasRed = change.wasRed != 0,
            priority = TaskPriority.fromInt(change.priority),
            extra1 = change.extra1,
            extra2 = change.extra2,
            extra3 = change.extra3,
            extra4 = change.extra4,
            extra5 = change.extra5,
            modified = ServerTime.serverToClient(change.updatedAt, zone) ?: "",
            rev = change.rev
        )
        val dueDateText = change.dueDate
        if (change.hasDue != 0 && dueDateText != null) {
            val due = ServerTime.serverDueToClient(dueDateText)
            if (due != null) {
                task.hasDue = true
                task.dueYear = due.first
                task.dueMonth = due.second
                task.dueDay = due.third
            }
        }
        return task
    }

    /** Надгробие задачи из ответа сервера; null — невалидный id. */
    fun taskTombstoneFrom(change: ServerTaskChange, zone: ZoneId): Tombstone? {
        if (!isValidId(change.id)) return null
        return Tombstone(
            id = change.id,
            modified = ServerTime.serverToClient(change.updatedAt, zone) ?: ""
        )
    }

    fun noteFrom(change: ServerNoteChange, zone: ZoneId): Note? {
        if (!isValidId(change.id)) return null
        return Note(
            id = change.id,
            title = change.title,
            modified = ServerTime.serverToClient(change.updatedAt, zone) ?: "",
            // null (поле отсутствует) — старый сервер без папок: не затираем.
            folderId = change.folderId ?: "",
            rev = change.rev
        )
    }

    fun noteFolderFrom(change: ServerNoteFolderChange, zone: ZoneId): NoteFolder? {
        if (!isValidId(change.id)) return null
        val parent = change.parentId.trim()
        return NoteFolder(
            id = change.id,
            parentId = if (parent.isEmpty() || isValidId(parent)) parent else "",
            name = change.name,
            color = normalizeFolderColor(change.color),
            modified = ServerTime.serverToClient(change.updatedAt, zone) ?: "",
            rev = change.rev
        )
    }

    fun noteFolderTombstoneFrom(change: ServerNoteFolderChange, zone: ZoneId): Tombstone? {
        if (!isValidId(change.id)) return null
        return Tombstone(
            id = change.id,
            modified = ServerTime.serverToClient(change.updatedAt, zone) ?: ""
        )
    }

    fun noteTombstoneFrom(change: ServerNoteChange, zone: ZoneId): Tombstone? {
        if (!isValidId(change.id)) return null
        return Tombstone(
            id = change.id,
            modified = ServerTime.serverToClient(change.updatedAt, zone) ?: ""
        )
    }

    /** Текст заметки из ответа; null — невалидный id. */
    fun noteTextFrom(change: ServerNoteTextChange, zone: ZoneId): NoteTextDelta? {
        if (!isValidId(change.noteId)) return null
        return NoteTextDelta(
            noteId = change.noteId,
            content = change.content,
            modified = ServerTime.serverToClient(change.updatedAt, zone) ?: ""
        )
    }

    // ---- push ----

    fun taskChange(task: Task, zone: ZoneId): ServerTaskChange {
        val due = if (task.hasDue) ServerTime.dueToServer(task.dueYear, task.dueMonth, task.dueDay) else null
        return ServerTaskChange(
            id = task.id,
            text = task.text,
            state = task.state.value,
            wasRed = if (task.wasRed) 1 else 0,
            hasDue = if (task.hasDue && due != null) 1 else 0,
            dueDate = due,
            priority = task.priority.value,
            extra1 = task.extra1,
            extra2 = task.extra2,
            extra3 = task.extra3,
            extra4 = task.extra4,
            extra5 = task.extra5,
            updatedAt = serverTimeFor(task.modified, zone),
            deleted = 0
        )
    }

    fun taskTombstoneChange(tombstone: Tombstone, zone: ZoneId): ServerTaskChange =
        ServerTaskChange(
            id = tombstone.id,
            updatedAt = serverTimeFor(tombstone.modified, zone),
            deleted = 1
        )

    /**
     * Изменение метаданных заметки для push.
     *
     * `folder_id` отправляется, только если он валиден и (при переданном
     * [liveFolderIds]) папка жива в локальном состоянии. Иначе сервер навсегда
     * отклонял бы заметку конфликтом `invalid_folder_id`: мёртвый/неизвестный
     * `folder_id` заменяется на корень `""`. [liveFolderIds] = null — проверка
     * живости не выполняется (только формат; для прямых вызовов маппера).
     */
    fun noteChange(note: Note, zone: ZoneId, liveFolderIds: Set<String>? = null): ServerNoteChange =
        ServerNoteChange(
            id = note.id,
            title = note.title,
            folderId = note.folderId.takeIf {
                it.isNotEmpty() && isValidId(it) && (liveFolderIds == null || it in liveFolderIds)
            } ?: "",
            updatedAt = serverTimeFor(note.modified, zone),
            deleted = 0
        )

    fun noteFolderChange(folder: NoteFolder, zone: ZoneId): ServerNoteFolderChange =
        ServerNoteFolderChange(
            id = folder.id,
            parentId = folder.parentId,
            name = folder.name,
            color = normalizeFolderColor(folder.color),
            updatedAt = serverTimeFor(folder.modified, zone),
            deleted = 0
        )

    fun noteFolderTombstoneChange(tombstone: Tombstone, zone: ZoneId): ServerNoteFolderChange =
        ServerNoteFolderChange(
            id = tombstone.id,
            updatedAt = serverTimeFor(tombstone.modified, zone),
            deleted = 1
        )

    /** Цвет папки на сервере — 6 hex-символов без `#`; мусор → дефолт. */
    fun normalizeFolderColor(raw: String): String {
        val value = raw.trim().removePrefix("#")
        return if (value.length == 6 && value.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            value.uppercase()
        } else {
            NoteFolder.DEFAULT_COLOR
        }
    }

    fun noteTextChange(note: Note, zone: ZoneId): ServerNoteTextChange = ServerNoteTextChange(
        noteId = note.id,
        content = note.text,
        updatedAt = serverTimeFor(note.textModified.ifEmpty { note.modified }, zone)
    )

    fun noteTombstoneChange(tombstone: Tombstone, zone: ZoneId): ServerNoteChange = ServerNoteChange(
        id = tombstone.id,
        updatedAt = serverTimeFor(tombstone.modified, zone),
        deleted = 1
    )

    /** Клиентское `modified` → UTC; пустое/битое — текущее время (как на десктопе). */
    fun serverTimeFor(clientModified: String, zone: ZoneId): String =
        ServerTime.clientToServer(clientModified, zone) ?: ServerTime.nowServerUtc(zone)
}
