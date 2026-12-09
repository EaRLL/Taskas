package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import java.time.ZoneId

/**
 * Один цикл синхронизации с сервером Taskas:
 * **pull → применить дельты → сохранить → push outbox → применить ответ → сохранить**.
 *
 * Соответствует десктопному `App_ServerSyncAsync`/`StartServerPush`.
 * Локальное состояние передаётся через [LocalStatePort], outbox — через
 * [Outbox.PendingOutbox]; поэтому цикл тестируется на JVM без Android.
 *
 * H4 (гонка с UI): outbox-метки имеют поколения, а сохранение выполняется под
 * локом порта ([LocalStatePort.withLocalWriteLock]) с проверкой
 * [LocalStatePort.localRevision]. Если за время сети/сборки push пользователь
 * успел сохранить правку, она вливается в результат (LWW) и не затирается;
 * если правка пришла уже после отправки push — выполняется один повторный
 * цикл синхронизации, чтобы она уехала на сервер.
 *
 * Полная сверка (`needsFullRepull`) выполняется не более одного раза за вызов.
 */
class ServerSyncSession(
    private val api: ServerApi,
    private val local: LocalStatePort,
    private val outbox: Outbox.PendingOutbox,
    private val zone: ZoneId = ZoneId.systemDefault()
) {

    /** Порт локального хранилища: в приложении — SQLite, в тестах — память. */
    interface LocalStatePort {
        fun loadTasks(): List<Task>
        fun loadTaskTombstones(): List<Tombstone>
        fun loadNotes(): List<Note>
        fun loadNoteTombstones(): List<Tombstone>
        fun saveTasks(tasks: List<Task>, deleted: List<Tombstone>): Boolean
        fun saveNotes(notes: List<Note>, deleted: List<Tombstone>): Boolean
        fun getLastRev(): String
        fun setLastRev(rev: Long)

        /** Папки заметок (Android-UI их не показывает, но данные важны). */
        fun loadNoteFolders(): List<NoteFolder> = emptyList()
        fun loadNoteFolderTombstones(): List<Tombstone> = emptyList()
        fun saveNoteFolders(folders: List<NoteFolder>, deleted: List<Tombstone>): Boolean = true

        /** Монотонная ревизия записей (растёт при каждом сохранении). */
        fun localRevision(): Long = 0L

        /** Сериализовать чтение/запись с пользовательскими сохранениями. */
        fun <T> withLocalWriteLock(block: () -> T): T = block()
    }

    data class Outcome(
        val ok: Boolean,
        val message: String,
        val rev: Long = 0,
        val conflicts: Int = 0,
        val receivedTasks: Int = 0,
        val receivedNotes: Int = 0,
        val receivedFolders: Int = 0,
        val pushedTasks: Int = 0,
        val pushedNotes: Int = 0,
        val pushedFolders: Int = 0,
        val skipped: Int = 0,
        val resetApplied: Boolean = false,
        /** Был ли повторный цикл из-за правки, пришедшей во время push. */
        val retriedConcurrentEdit: Boolean = false
    )

    private data class LocalSnapshot(
        val revision: Long,
        val tasks: List<Task>,
        val deletedTasks: List<Tombstone>,
        val notes: List<Note>,
        val deletedNotes: List<Tombstone>,
        val folders: List<NoteFolder>,
        val deletedFolders: List<Tombstone>
    )

    private data class SaveOutcome(
        val ok: Boolean,
        val concurrentMerged: Boolean,
        val revision: Long,
        val tasks: List<Task>,
        val deletedTasks: List<Tombstone>,
        val notes: List<Note>,
        val deletedNotes: List<Tombstone>,
        val folders: List<NoteFolder>,
        val deletedFolders: List<Tombstone>
    )

    suspend fun run(): Outcome {
        val protocol = ServerSyncProtocol(api, zone)
        val initial = loadSnapshot()
        var tasks = initial.tasks
        var deletedTasks = initial.deletedTasks
        var notes = initial.notes
        var deletedNotes = initial.deletedNotes
        var folders = initial.folders
        var deletedFolders = initial.deletedFolders
        var localRevision = initial.revision

        val storedRev = local.getLastRev()
        var baseRev = storedRev.trim().toLongOrNull() ?: 0L

        var receivedTasks = 0
        var receivedNotes = 0
        var receivedFolders = 0
        var conflicts = 0
        var skipped = 0
        var pushedTasks = 0
        var pushedNotes = 0
        var pushedFolders = 0
        var resetApplied = false
        var fullRepullDone = false
        var concurrentRetryDone = false
        var retriedConcurrentEdit = false

        try {
            while (true) {
                // ---------------- pull ----------------
                val pull = protocol.pull(baseRev)
                if (pull.resetApplied) resetApplied = true

                val taskApplied = ServerMerge.applyTaskDeltas(
                    tasks, deletedTasks, pull.tasks, pull.deletedTasks
                )
                val noteApplied = ServerMerge.applyNoteDeltas(
                    notes, deletedNotes, pull.noteDeltas, pull.deletedNotes
                )
                val folderApplied = ServerMerge.applyFolderDeltas(
                    folders, deletedFolders, pull.folders, pull.deletedFolders
                )
                tasks = taskApplied.tasks
                deletedTasks = taskApplied.deleted
                notes = noteApplied.notes
                deletedNotes = noteApplied.deleted
                folders = folderApplied.folders
                deletedFolders = folderApplied.deleted
                receivedTasks += pull.tasks.size + pull.deletedTasks.size
                receivedNotes += pull.noteDeltas.size + pull.deletedNotes.size
                receivedFolders += pull.folders.size + pull.deletedFolders.size

                baseRev = pull.rev
                val pullSave = saveMerged(
                    tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders, localRevision
                )
                if (!pullSave.ok) {
                    return Outcome(false, "Не удалось сохранить локальные данные после синхронизации")
                }
                // Снимаем метки только когда за время сети/сохранения не было
                // пользовательской правки. Иначе outbox-строка с новым
                // поколением должна остаться (H4).
                if (!pullSave.concurrentMerged) {
                    unmarkResolved(
                        pullSave.revision,
                        taskApplied.resolved,
                        noteApplied.resolved,
                        folderApplied.resolved
                    )
                }
                tasks = pullSave.tasks
                deletedTasks = pullSave.deletedTasks
                notes = pullSave.notes
                deletedNotes = pullSave.deletedNotes
                folders = pullSave.folders
                deletedFolders = pullSave.deletedFolders
                localRevision = pullSave.revision
                local.setLastRev(baseRev)

                // ---------------- push ----------------
                val snapshot = outbox.snapshot()
                if (snapshot.isEmpty()) {
                    return buildOutcome(
                        ok = true, baseRev = baseRev, conflicts = conflicts,
                        receivedTasks = receivedTasks, receivedNotes = receivedNotes,
                        receivedFolders = receivedFolders,
                        pushedTasks = pushedTasks, pushedNotes = pushedNotes,
                        pushedFolders = pushedFolders,
                        skipped = skipped, resetApplied = resetApplied, changed = false,
                        retriedConcurrentEdit = retriedConcurrentEdit
                    )
                }

                val built = ServerPushBuilder.build(
                    snapshot = snapshot,
                    tasks = tasks,
                    deletedTasks = deletedTasks,
                    notes = notes,
                    deletedNotes = deletedNotes,
                    folders = folders,
                    deletedFolders = deletedFolders,
                    zone = zone
                )
                skipped += built.skipped
                if (built.changes.isEmpty()) {
                    // Пропущенные лимитами id не снимаем — они остаются в outbox
                    // до следующей попытки (данные не теряются).
                    outbox.commit(snapshot.excluding(built.skippedKeys))
                    return buildOutcome(
                        ok = true, baseRev = baseRev, conflicts = conflicts,
                        receivedTasks = receivedTasks, receivedNotes = receivedNotes,
                        receivedFolders = receivedFolders,
                        pushedTasks = pushedTasks, pushedNotes = pushedNotes,
                        pushedFolders = pushedFolders,
                        skipped = skipped, resetApplied = resetApplied, changed = true,
                        retriedConcurrentEdit = retriedConcurrentEdit
                    )
                }

                val push = protocol.push(baseRev, built.changes)
                val pushedTaskApplied = ServerMerge.applyTaskDeltas(
                    tasks, deletedTasks, push.tasks, push.deletedTasks
                )
                val pushedNoteApplied = ServerMerge.applyNoteDeltas(
                    notes, deletedNotes, push.noteDeltas, push.deletedNotes
                )
                val pushedFolderApplied = ServerMerge.applyFolderDeltas(
                    folders, deletedFolders, push.folders, push.deletedFolders
                )
                tasks = pushedTaskApplied.tasks
                deletedTasks = pushedTaskApplied.deleted
                notes = pushedNoteApplied.notes
                deletedNotes = pushedNoteApplied.deleted
                folders = pushedFolderApplied.folders
                deletedFolders = pushedFolderApplied.deleted

                conflicts += push.conflicts.size
                receivedTasks += push.tasks.size + push.deletedTasks.size
                receivedNotes += push.noteDeltas.size + push.deletedNotes.size
                receivedFolders += push.folders.size + push.deletedFolders.size
                pushedTasks += built.sentTasks
                pushedNotes += built.sentNotes
                pushedFolders += built.sentFolders
                if (push.resetRequired) resetApplied = true

                baseRev = push.rev
                val pushSave = saveMerged(
                    tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders, localRevision
                )
                if (!pushSave.ok) {
                    return Outcome(false, "Не удалось сохранить локальные данные после отправки")
                }
                // Метки разрешённых конфликтов снимаем только без конкурентной
                // правки: иначе новое поколение outbox должно дожить до повтора.
                if (!pushSave.concurrentMerged) {
                    unmarkResolved(
                        pushSave.revision,
                        pushedTaskApplied.resolved,
                        pushedNoteApplied.resolved,
                        pushedFolderApplied.resolved
                    )
                }
                tasks = pushSave.tasks
                deletedTasks = pushSave.deletedTasks
                notes = pushSave.notes
                deletedNotes = pushSave.deletedNotes
                folders = pushSave.folders
                deletedFolders = pushSave.deletedFolders
                localRevision = pushSave.revision
                local.setLastRev(baseRev)

                // Отправленные id снимаем (кроме тех, что пометили заново во
                // время push — у них другое поколение, и кроме пропущенных
                // лимитами — они ещё не уехали).
                outbox.commit(snapshot.excluding(built.skippedKeys))

                // Правка пришла после формирования snapshot: push её не отправил.
                // Один повторный цикл — дочитываем/досылаем (H4).
                if (pushSave.concurrentMerged && !concurrentRetryDone) {
                    concurrentRetryDone = true
                    retriedConcurrentEdit = true
                    continue
                }

                if (push.needsFullRepull && !fullRepullDone) {
                    fullRepullDone = true
                    baseRev = 0
                    local.setLastRev(0)
                    continue
                }

                return buildOutcome(
                    ok = true, baseRev = baseRev, conflicts = conflicts,
                    receivedTasks = receivedTasks, receivedNotes = receivedNotes,
                    receivedFolders = receivedFolders,
                    pushedTasks = pushedTasks, pushedNotes = pushedNotes,
                    pushedFolders = pushedFolders,
                    skipped = skipped, resetApplied = resetApplied, changed = true,
                    retriedConcurrentEdit = retriedConcurrentEdit
                )
            }
        } catch (e: ServerException) {
            local.setLastRev(baseRev)
            return Outcome(false, e.message, rev = baseRev, conflicts = conflicts)
        }
    }

    /** Атомарно прочитать состояние и его ревизию (UI не пишет между ними). */
    private fun loadSnapshot(): LocalSnapshot = local.withLocalWriteLock {
        LocalSnapshot(
            revision = local.localRevision(),
            tasks = local.loadTasks(),
            deletedTasks = local.loadTaskTombstones(),
            notes = local.loadNotes(),
            deletedNotes = local.loadNoteTombstones(),
            folders = local.loadNoteFolders(),
            deletedFolders = local.loadNoteFolderTombstones()
        )
    }

    /**
     * Снять outbox-метки разрешённых сервером элементов, но только если после
     * сохранения не появилось новой пользовательской правки. Проверка и
     * снятие — под тем же локом, что и записи UI (H4).
     */
    private fun unmarkResolved(
        expectedRevision: Long,
        taskIds: Set<String>,
        noteIds: Set<String>,
        folderIds: Set<String>
    ) {
        local.withLocalWriteLock {
            if (local.localRevision() != expectedRevision) return@withLocalWriteLock
            taskIds.forEach { outbox.unmark(Outbox.ENTITY_TASKS, it) }
            noteIds.forEach { outbox.unmark(Outbox.ENTITY_NOTES, it) }
            folderIds.forEach { outbox.unmark(Outbox.ENTITY_NOTE_FOLDERS, it) }
        }
    }

    /**
     * Сохранить с учётом правок UI, сделанных после последнего чтения.
     * Под локом: между проверкой ревизии, слиянием и записью пользователь
     * сохранить не может. Если ревизия изменилась — вливаем диск в результат LWW.
     */
    private fun saveMerged(
        tasks: List<Task>,
        deletedTasks: List<Tombstone>,
        notes: List<Note>,
        deletedNotes: List<Tombstone>,
        folders: List<NoteFolder>,
        deletedFolders: List<Tombstone>,
        expectedRevision: Long
    ): SaveOutcome = local.withLocalWriteLock {
        var mergedTasks = tasks
        var mergedDeletedTasks = deletedTasks
        var mergedNotes = notes
        var mergedDeletedNotes = deletedNotes
        var mergedFolders = folders
        var mergedDeletedFolders = deletedFolders
        var concurrent = false

        if (local.localRevision() != expectedRevision) {
            val diskTasks = local.loadTasks()
            val diskDeletedTasks = local.loadTaskTombstones()
            val diskNotes = local.loadNotes()
            val diskDeletedNotes = local.loadNoteTombstones()
            val diskFolders = local.loadNoteFolders()
            val diskDeletedFolders = local.loadNoteFolderTombstones()

            // Диск — как «серверные» события: более новые правки UI побеждают,
            // более новые серверные данные остаются.
            val taskMerged = ServerMerge.applyTaskDeltas(
                mergedTasks, mergedDeletedTasks, diskTasks, diskDeletedTasks
            )
            val diskNoteDeltas = diskNotes.map { note ->
                ServerNoteDelta(
                    note = note,
                    hasText = note.text.isNotEmpty(),
                    textModified = note.modified,
                    hasFolderId = true
                )
            }
            val noteMerged = ServerMerge.applyNoteDeltas(
                mergedNotes, mergedDeletedNotes, diskNoteDeltas, diskDeletedNotes
            )
            val folderMerged = ServerMerge.applyFolderDeltas(
                mergedFolders, mergedDeletedFolders, diskFolders, diskDeletedFolders
            )
            mergedTasks = taskMerged.tasks
            mergedDeletedTasks = taskMerged.deleted
            mergedNotes = noteMerged.notes
            mergedDeletedNotes = noteMerged.deleted
            mergedFolders = folderMerged.folders
            mergedDeletedFolders = folderMerged.deleted
            concurrent = true
        }

        if (!local.saveTasks(mergedTasks, mergedDeletedTasks)) {
            return@withLocalWriteLock SaveOutcome(
                false, concurrent, expectedRevision,
                tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders
            )
        }
        if (!local.saveNotes(mergedNotes, mergedDeletedNotes)) {
            return@withLocalWriteLock SaveOutcome(
                false, concurrent, expectedRevision,
                tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders
            )
        }
        if (!local.saveNoteFolders(mergedFolders, mergedDeletedFolders)) {
            return@withLocalWriteLock SaveOutcome(
                false, concurrent, expectedRevision,
                tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders
            )
        }
        SaveOutcome(
            ok = true,
            concurrentMerged = concurrent,
            revision = local.localRevision(),
            tasks = mergedTasks,
            deletedTasks = mergedDeletedTasks,
            notes = mergedNotes,
            deletedNotes = mergedDeletedNotes,
            folders = mergedFolders,
            deletedFolders = mergedDeletedFolders
        )
    }

    private fun buildOutcome(
        ok: Boolean,
        baseRev: Long,
        conflicts: Int,
        receivedTasks: Int,
        receivedNotes: Int,
        receivedFolders: Int,
        pushedTasks: Int,
        pushedNotes: Int,
        pushedFolders: Int,
        skipped: Int,
        resetApplied: Boolean,
        changed: Boolean,
        retriedConcurrentEdit: Boolean
    ): Outcome {
        val parts = ArrayList<String>()
        if (receivedTasks > 0 || receivedNotes > 0 || receivedFolders > 0) {
            parts += "получено: задач $receivedTasks, заметок $receivedNotes" +
                (if (receivedFolders > 0) ", папок $receivedFolders" else "")
        }
        if (pushedTasks > 0 || pushedNotes > 0 || pushedFolders > 0) {
            parts += "отправлено: задач $pushedTasks, заметок $pushedNotes" +
                (if (pushedFolders > 0) ", папок $pushedFolders" else "")
        }
        if (conflicts > 0) {
            parts += "конфликтов: $conflicts (применена серверная версия)"
        }
        if (skipped > 0) {
            parts += "не отправлено из-за лимитов: $skipped (данные остались локально)"
        }
        if (resetApplied) {
            parts += "выполнена полная сверка"
        }
        if (retriedConcurrentEdit) {
            parts += "повторный цикл после локальной правки во время синка"
        }
        val message = if (parts.isEmpty()) {
            if (changed) "Синхронизировано (без изменений)" else "Всё актуально"
        } else {
            parts.joinToString(". ")
        }
        return Outcome(
            ok = ok,
            message = message,
            rev = baseRev,
            conflicts = conflicts,
            receivedTasks = receivedTasks,
            receivedNotes = receivedNotes,
            receivedFolders = receivedFolders,
            pushedTasks = pushedTasks,
            pushedNotes = pushedNotes,
            pushedFolders = pushedFolders,
            skipped = skipped,
            resetApplied = resetApplied,
            retriedConcurrentEdit = retriedConcurrentEdit
        )
    }
}
