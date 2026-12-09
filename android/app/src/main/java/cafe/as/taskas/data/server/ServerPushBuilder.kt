package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import java.time.ZoneId

/**
 * Сборка `changes` для push из снимка outbox и локального состояния.
 *
 * Правила:
 * - живая сущность отправляется полным объектом, удалённая — надгробием
 *   (`deleted: 1`);
 * - для живой заметки дополнительно уходит `note_texts` (текст отдельной
 *   сущностью, как на сервере); `folder_id` отправляется всегда, чтобы
 *   правка заметки на Android не сбрасывала папку на сервере;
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
        /** id, которые не отправлены (лимиты/невалидный id) — их рано снимать. */
        val skippedKeys: Set<Pair<String, String>> = emptySet()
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

        val taskChanges = ArrayList<ServerTaskChange>()
        val noteChanges = ArrayList<ServerNoteChange>()
        val noteTextChanges = ArrayList<ServerNoteTextChange>()
        val folderChanges = ArrayList<ServerNoteFolderChange>()
        val skippedKeys = HashSet<Pair<String, String>>()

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
                continue
            }
            val deleted = deletedTaskById[id] ?: continue
            taskChanges += ServerMapper.taskTombstoneChange(deleted, zone)
        }

        for (id in snapshot.noteIds) {
            if (!ServerMapper.isValidId(id)) {
                skippedKeys += Outbox.ENTITY_NOTES to id
                continue
            }
            val live = noteById[id]
            if (live != null) {
                if (!noteFitsLimits(live)) {
                    skippedKeys += Outbox.ENTITY_NOTES to id
                    continue
                }
                noteChanges += ServerMapper.noteChange(live, zone)
                noteTextChanges += ServerMapper.noteTextChange(live, zone)
                continue
            }
            val deleted = deletedNoteById[id] ?: continue
            noteChanges += ServerMapper.noteTombstoneChange(deleted, zone)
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
                continue
            }
            val deleted = deletedFolderById[id] ?: continue
            folderChanges += ServerMapper.noteFolderTombstoneChange(deleted, zone)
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
            skippedKeys = skippedKeys
        )
    }

    fun taskFitsLimits(task: Task): Boolean {
        if (ServerMapper.utf8Length(task.text) > ServerLimits.MAX_TASK_TEXT_BYTES) return false
        val extras = listOf(task.extra1, task.extra2, task.extra3, task.extra4, task.extra5)
        return extras.all { ServerMapper.utf8Length(it) <= ServerLimits.MAX_EXTRA_BYTES }
    }

    fun noteFitsLimits(note: Note): Boolean {
        if (ServerMapper.utf8Length(note.title) > ServerLimits.MAX_NOTE_TITLE_BYTES) return false
        return ServerMapper.utf8Length(note.text) <= ServerLimits.MAX_NOTE_TEXT_BYTES
    }

    fun folderFitsLimits(folder: NoteFolder): Boolean {
        if (!ServerMapper.isValidId(folder.id)) return false
        if (folder.parentId.isNotEmpty() && !ServerMapper.isValidId(folder.parentId)) return false
        if (folder.parentId == folder.id) return false
        if (ServerMapper.utf8Length(folder.name) > ServerLimits.MAX_NOTE_TITLE_BYTES) return false
        return true
    }
}
