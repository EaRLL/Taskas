package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import com.google.gson.Gson
import java.time.ZoneId

/**
 * Сборка `changes` для push из снимка outbox и локального состояния.
 *
 * Правила:
 * - живая сущность отправляется полным объектом, удалённая — надгробием
 *   (`deleted: 1`);
 * - для живой заметки дополнительно уходит `note_texts` (текст отдельной
 *   сущностью, как на сервере); `folder_id` отправляется, если папка жива в
 *   локальном состоянии (иначе `""` — корень), чтобы правка заметки на Android
 *   не сбрасывала живую папку и не застревала навсегда в `invalid_folder_id`;
 * - папки заметок (`note_folders`) отправляются как отдельная сущность;
 * - невалидные id и значения сверх лимитов сервера **не отправляются** (не
 *   обрезаются, чтобы не потерять данные локально) и считаются в [Built.skipped];
 * - `files` всегда пустой список (файлы «Обмена» идут через files_*).
 */
object ServerPushBuilder {

    data class Built(
        val changes: SyncChanges,
        val sentTasks: Int,
        val sentNotes: Int,
        val sentFolders: Int,
        /** id, которые не отправлены (лимиты/невалидный id/нет данных) — их рано снимать. */
        val skippedKeys: Set<Pair<String, String>> = emptySet(),
        /** id, для которых реально сформировано изменение (сущность к id). */
        val sentKeys: Set<Pair<String, String>> = emptySet(),
        /** id живых заметок, для которых отправлен и note_texts. */
        val sentNoteTextIds: Set<String> = emptySet()
    ) {
        /** Сколько id пропущено из-за лимитов/невалидного id. */
        val skipped: Int get() = skippedKeys.size
    }

    fun build(
        snapshot: Outbox.Snapshot,
        tasks: List<Task>,
        deletedTasks: List<Tombstone>,
        notes: List<Note>,
        deletedNotes: List<Tombstone>,
        folders: List<NoteFolder> = emptyList(),
        deletedFolders: List<Tombstone> = emptyList(),
        zone: ZoneId = ZoneId.systemDefault()
    ): Built {
        val taskById = LinkedHashMap<String, Task>(tasks.size)
        for (task in tasks) if (task.id !in taskById) taskById[task.id] = task
        val deletedTaskById = LinkedHashMap<String, Tombstone>(deletedTasks.size)
        for (tomb in deletedTasks) if (tomb.id !in deletedTaskById) deletedTaskById[tomb.id] = tomb
        val noteById = LinkedHashMap<String, Note>(notes.size)
        for (note in notes) if (note.id !in noteById) noteById[note.id] = note
        val deletedNoteById = LinkedHashMap<String, Tombstone>(deletedNotes.size)
        for (tomb in deletedNotes) if (tomb.id !in deletedNoteById) deletedNoteById[tomb.id] = tomb
        val folderById = LinkedHashMap<String, NoteFolder>(folders.size)
        for (folder in folders) if (folder.id !in folderById) folderById[folder.id] = folder
        val deletedFolderById = LinkedHashMap<String, Tombstone>(deletedFolders.size)
        for (tomb in deletedFolders) {
            if (tomb.id !in deletedFolderById) deletedFolderById[tomb.id] = tomb
        }
        // Живые папки локального состояния: заметка с неживым folder_id уходит
        // в корень (""), иначе сервер навсегда отклонял бы её invalid_folder_id.
        val liveFolderIds: Set<String> = folderById.keys

        val taskChanges = ArrayList<ServerTaskChange>()
        val noteChanges = ArrayList<ServerNoteChange>()
        val noteTextChanges = ArrayList<ServerNoteTextChange>()
        val folderChanges = ArrayList<ServerNoteFolderChange>()
        val skippedKeys = HashSet<Pair<String, String>>()
        val sentKeys = HashSet<Pair<String, String>>()
        val sentNoteTextIds = HashSet<String>()

        for (id in snapshot.taskIds) {
            if (!ServerMapper.isValidId(id)) {
                skippedKeys += Outbox.ENTITY_TASKS to id
                continue
            }
            val live = taskById[id]
            if (live != null) {
                if (!taskFitsLimits(live)) {
                    skippedKeys += Outbox.ENTITY_TASKS to id
                    continue
                }
                taskChanges += ServerMapper.taskChange(live, zone)
                sentKeys += Outbox.ENTITY_TASKS to id
                continue
            }
            val deleted = deletedTaskById[id]
            if (deleted == null) {
                // Локальная строка исчезла между снимком и сборкой: отправить
                // нечего, подтверждать нельзя — оставляем метку до повтора.
                skippedKeys += Outbox.ENTITY_TASKS to id
                continue
            }
            taskChanges += ServerMapper.taskTombstoneChange(deleted, zone)
            sentKeys += Outbox.ENTITY_TASKS to id
        }

        for (id in snapshot.noteIds) {
            if (!ServerMapper.isValidId(id)) {
                skippedKeys += Outbox.ENTITY_NOTES to id
                continue
            }
            val live = noteById[id]
            if (live != null) {
                if (!noteMetaFitsLimits(live)) {
                    skippedKeys += Outbox.ENTITY_NOTES to id
                    continue
                }
                noteChanges += ServerMapper.noteChange(live, zone, liveFolderIds)
                sentKeys += Outbox.ENTITY_NOTES to id
                continue
            }
            val deleted = deletedNoteById[id]
            if (deleted == null) {
                skippedKeys += Outbox.ENTITY_NOTES to id
                continue
            }
            noteChanges += ServerMapper.noteTombstoneChange(deleted, zone)
            sentKeys += Outbox.ENTITY_NOTES to id
        }
        for (id in snapshot.noteTextIds) {
            if (!ServerMapper.isValidId(id)) {
                skippedKeys += Outbox.ENTITY_NOTE_TEXTS to id
                continue
            }
            val live = noteById[id]
            if (live == null || !live.hasText) {
                // У удалённой/отсутствующей заметки нет отдельной строки текста —
                // подтверждаем пометку без запроса.
                sentKeys += Outbox.ENTITY_NOTE_TEXTS to id
                continue
            }
            if (!noteTextFitsLimits(live)) {
                skippedKeys += Outbox.ENTITY_NOTE_TEXTS to id
                continue
            }
            noteTextChanges += ServerMapper.noteTextChange(live, zone)
            sentKeys += Outbox.ENTITY_NOTE_TEXTS to id
            sentNoteTextIds += id
        }

        for (id in snapshot.folderIds) {
            if (!ServerMapper.isValidId(id)) {
                skippedKeys += Outbox.ENTITY_NOTE_FOLDERS to id
                continue
            }
            val live = folderById[id]
            if (live != null) {
                if (!folderFitsLimits(live)) {
                    skippedKeys += Outbox.ENTITY_NOTE_FOLDERS to id
                    continue
                }
                folderChanges += ServerMapper.noteFolderChange(live, zone)
                sentKeys += Outbox.ENTITY_NOTE_FOLDERS to id
                continue
            }
            val deleted = deletedFolderById[id]
            if (deleted == null) {
                skippedKeys += Outbox.ENTITY_NOTE_FOLDERS to id
                continue
            }
            folderChanges += ServerMapper.noteFolderTombstoneChange(deleted, zone)
            sentKeys += Outbox.ENTITY_NOTE_FOLDERS to id
        }

        return Built(
            changes = SyncChanges(
                tasks = taskChanges,
                noteFolders = folderChanges,
                notes = noteChanges,
                noteTexts = noteTextChanges,
                files = emptyList()
            ),
            sentTasks = taskChanges.size,
            sentNotes = noteChanges.size,
            sentFolders = folderChanges.size,
            skippedKeys = skippedKeys,
            sentKeys = sentKeys,
            sentNoteTextIds = sentNoteTextIds
        )
    }

    fun taskFitsLimits(task: Task): Boolean {
        if (ServerMapper.codePointLength(task.text) > ServerLimits.MAX_TASK_TEXT_BYTES) return false
        val extras = listOf(task.extra1, task.extra2, task.extra3, task.extra4, task.extra5)
        return extras.all { ServerMapper.codePointLength(it) <= ServerLimits.MAX_EXTRA_BYTES }
    }

    fun noteFitsLimits(note: Note): Boolean {
        if (ServerMapper.codePointLength(note.title) > ServerLimits.MAX_NOTE_TITLE_BYTES) return false
        return ServerMapper.codePointLength(note.text) <= ServerLimits.MAX_NOTE_TEXT_BYTES
    }

    /** Метаданные notes: только заголовок; текст проверяется отдельно. */
    fun noteMetaFitsLimits(note: Note): Boolean =
        ServerMapper.codePointLength(note.title) <= ServerLimits.MAX_NOTE_TITLE_BYTES

    fun noteTextFitsLimits(note: Note): Boolean =
        ServerMapper.codePointLength(note.text) <= ServerLimits.MAX_NOTE_TEXT_BYTES

    /**
     * Выбрать из снимка outbox очередной пакет: не более [maxItemsPerSection]
     * элементов на секцию и фактический UTF-8 размер JSON в пределах [maxBytes].
     * Пара notes+note_texts одного id не разрывается; пустые/пропускаемые
     * элементы (размер 0) включаются всегда, чтобы сессия получила skipped.
     */
    fun selectBatch(
        snapshot: Outbox.Snapshot,
        tasks: List<Task>,
        deletedTasks: List<Tombstone>,
        notes: List<Note>,
        deletedNotes: List<Tombstone>,
        folders: List<NoteFolder> = emptyList(),
        deletedFolders: List<Tombstone> = emptyList(),
        zone: ZoneId = ZoneId.systemDefault(),
        maxItemsPerSection: Int = 5000,
        maxBytes: Int = 24 * 1024 * 1024
    ): Outbox.Snapshot {
        if (snapshot.entries.isEmpty()) return snapshot
        val taskById = tasks.associateBy { it.id }
        val deletedTaskById = deletedTasks.associateBy { it.id }
        val noteById = notes.associateBy { it.id }
        val deletedNoteById = deletedNotes.associateBy { it.id }
        val folderById = folders.associateBy { it.id }
        val deletedFolderById = deletedFolders.associateBy { it.id }
        // Тот же выбор folder_id, что и в build(): оценка размера должна
        // соответствовать фактически отправляемому noteChange.
        val liveFolderIds: Set<String> = folderById.keys
        val gson = Gson()
        fun sizeOf(value: Any?): Int =
            if (value == null) 0 else gson.toJson(value).toByteArray(Charsets.UTF_8).size + 1

        fun entrySize(entry: Outbox.Entry): Int = when (entry.entity) {
            Outbox.ENTITY_TASKS -> {
                if (!ServerMapper.isValidId(entry.id)) 0
                else {
                    val live = taskById[entry.id]
                    if (live != null) {
                        if (taskFitsLimits(live)) sizeOf(ServerMapper.taskChange(live, zone)) else 0
                    } else {
                        val tomb = deletedTaskById[entry.id]
                        if (tomb != null) sizeOf(ServerMapper.taskTombstoneChange(tomb, zone)) else 0
                    }
                }
            }
            Outbox.ENTITY_NOTES -> {
                if (!ServerMapper.isValidId(entry.id)) 0
                else {
                    val live = noteById[entry.id]
                    if (live != null) {
                        if (noteMetaFitsLimits(live)) {
                            sizeOf(ServerMapper.noteChange(live, zone, liveFolderIds))
                        } else 0
                    } else {
                        val tomb = deletedNoteById[entry.id]
                        if (tomb != null) sizeOf(ServerMapper.noteTombstoneChange(tomb, zone)) else 0
                    }
                }
            }
            Outbox.ENTITY_NOTE_TEXTS -> {
                if (!ServerMapper.isValidId(entry.id)) 0
                else {
                    val live = noteById[entry.id]
                    if (live != null && live.hasText && noteTextFitsLimits(live))
                        sizeOf(ServerMapper.noteTextChange(live, zone)) else 0
                }
            }
            Outbox.ENTITY_NOTE_FOLDERS -> {
                if (!ServerMapper.isValidId(entry.id)) 0
                else {
                    val live = folderById[entry.id]
                    if (live != null) {
                        if (folderFitsLimits(live)) sizeOf(ServerMapper.noteFolderChange(live, zone)) else 0
                    } else {
                        val tomb = deletedFolderById[entry.id]
                        if (tomb != null) sizeOf(ServerMapper.noteFolderTombstoneChange(tomb, zone)) else 0
                    }
                }
            }
            else -> 0
        }

        val textEntryById = HashMap<String, Outbox.Entry>()
        for (e in snapshot.entries) if (e.entity == Outbox.ENTITY_NOTE_TEXTS) textEntryById[e.id] = e
        val metaEntryIds = snapshot.noteIds
        val selected = ArrayList<Outbox.Entry>(snapshot.entries.size)
        val counts = HashMap<String, Int>()
        var bytes = 0
        for (entry in snapshot.entries) {
            // Пару notes+note_texts одного id обрабатываем в группе notes.
            if (entry.entity == Outbox.ENTITY_NOTE_TEXTS && entry.id in metaEntryIds) continue
            val group = if (entry.entity == Outbox.ENTITY_NOTES) {
                listOfNotNull(entry, textEntryById[entry.id])
            } else listOf(entry)
            val sizes = group.map { entrySize(it) }
            val total = sizes.sum()
            if (total == 0) {
                selected += group
                continue
            }
            var countOk = true
            for (e in group) {
                if ((counts[e.entity] ?: 0) + 1 > maxItemsPerSection) countOk = false
            }
            if (countOk && bytes + total <= maxBytes) {
                selected += group
                bytes += total
                for (e in group) counts[e.entity] = (counts[e.entity] ?: 0) + 1
            }
        }
        return Outbox.Snapshot(selected)
    }

    fun folderFitsLimits(folder: NoteFolder): Boolean {
        if (!ServerMapper.isValidId(folder.id)) return false
        if (folder.parentId.isNotEmpty() && !ServerMapper.isValidId(folder.parentId)) return false
        if (folder.parentId == folder.id) return false
        if (ServerMapper.codePointLength(folder.name) > ServerLimits.MAX_NOTE_TITLE_BYTES) return false
        return true
    }
}
