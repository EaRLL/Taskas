package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import java.time.ZoneId

/**
 * Служебное значение `base_rev`, означающее «нужен полный снимок, recovery не
 * завершён». Хранится в обычном base_rev (без новой таблицы), чтобы пережить
 * process death после reset/ошибки pull. Реальные серверные ревизии не бывают
 * Long.MAX_VALUE; при следующем старте сессия распознаёт маркер и делает pull
 * от 0 с заменой подтверждённого снимка.
 */
private const val RECOVERY_PENDING_REV = Long.MAX_VALUE

/**
 * Один цикл синхронизации с сервером Taskas:
 * **pull → применить дельты → сохранить → push outbox → применить ответ → сохранить**.
 *
 * Соответствует десктопному `App_ServerSyncAsync`/`StartServerPush`.
 * Локальное состояние передаётся через [LocalStatePort], outbox — через
 * [Outbox.PendingOutbox]; поэтому цикл тестируется на JVM без Android.
 *
 * Гонка с UI: outbox-метки имеют поколения, а сохранение выполняется под
 * локом порта ([LocalStatePort.withLocalWriteLock]) с проверкой
 * [LocalStatePort.localRevision]. Если за время сети/сборки push пользователь
 * успел сохранить правку, она вливается в результат (LWW) и не затирается;
 * если правка пришла уже после отправки push — выполняется один повторный
 * цикл синхронизации, чтобы она уехала на сервер.
 *
 * Полная сверка (`needsFullRepull`) выполняется не более одного раза за вызов.
 *
 * `reset_required` в ответе push означает, что сервер push НЕ применил:
 * курсор сбрасывается в 0, outbox не подтверждается, выполняется полный pull
 * (подтверждённые строки заменяются снимком сервера, dirty/outbox сохраняются)
 * и один повторный push. Повторный reset завершает синхронизацию ошибкой,
 * оставляя dirty для следующей попытки.
 */
class ServerSyncSession(
    private val api: ServerApi,
    private val local: LocalStatePort,
    private val outbox: Outbox.PendingOutbox,
    private val zone: ZoneId = ZoneId.systemDefault()
) {

    private companion object {
        const val MAX_BATCH_ROUNDS = 1000
    }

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
        val retriedConcurrentEdit: Boolean = false,
        /** Был ли повторный push после reset_required (сервер отклонил первый). */
        val retriedReset: Boolean = false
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

    /** Результат полной сверки, применённой и сохранённой под одним локом. */
    private data class FullSnapshotSave(
        val ok: Boolean,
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

        val storedRev = local.getLastRev().trim()
        val recoveryPending = storedRev == RECOVERY_PENDING_REV.toString()
        var baseRev = if (recoveryPending) 0L else storedRev.toLongOrNull() ?: 0L

        var receivedTasks = 0
        var receivedNotes = 0
        var receivedFolders = 0
        var conflicts = 0
        var skipped = 0
        /** id, уже учтённые как skipped (повторно в следующих пакетах не считаются). */
        val skippedKeysAll = LinkedHashSet<Pair<String, String>>()
        var pushedTasks = 0
        var pushedNotes = 0
        var pushedFolders = 0
        var resetApplied = recoveryPending
        var fullRepullDone = false
        var concurrentRetryDone = false
        var retriedConcurrentEdit = false
        var resetRetryUsed = false
        var retriedReset = false
        var fullSnapshotPull = recoveryPending
        var batchRounds = 0
        var fullRepullExcludeKeys: Set<Pair<String, String>> = emptySet()

        try {
            while (true) {
                // ---------------- pull ----------------
                val pull = protocol.pull(baseRev)
                if (pull.resetApplied) {
                    resetApplied = true
                    fullSnapshotPull = true
                    // Даже если process death случится до сохранения полного
                    // снимка, следующая сессия не должна принять pull от 0 за
                    // обычную дельту.
                    local.setLastRev(RECOVERY_PENDING_REV)
                }

                var savedByFullSnapshot = false
                if (fullSnapshotPull) {
                    val excludeKeys = fullRepullExcludeKeys
                    fullRepullExcludeKeys = emptySet()
                    val fullSave = saveFullSnapshot(pull, excludeKeys)
                    if (!fullSave.ok) {
                        return Outcome(false, "Не удалось сохранить локальные данные после синхронизации")
                    }
                    tasks = fullSave.tasks
                    deletedTasks = fullSave.deletedTasks
                    notes = fullSave.notes
                    deletedNotes = fullSave.deletedNotes
                    folders = fullSave.folders
                    deletedFolders = fullSave.deletedFolders
                    localRevision = fullSave.revision
                    savedByFullSnapshot = true
                } else {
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
                }

                receivedTasks += pull.tasks.size + pull.deletedTasks.size
                receivedNotes += pull.noteDeltas.size + pull.deletedNotes.size
                receivedFolders += pull.folders.size + pull.deletedFolders.size

                baseRev = pull.rev
                if (!savedByFullSnapshot) {
                    val pullSave = saveMerged(
                        tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders, localRevision
                    )
                    if (!pullSave.ok) {
                        return Outcome(false, "Не удалось сохранить локальные данные после синхронизации")
                    }
                    tasks = pullSave.tasks
                    deletedTasks = pullSave.deletedTasks
                    notes = pullSave.notes
                    deletedNotes = pullSave.deletedNotes
                    folders = pullSave.folders
                    deletedFolders = pullSave.deletedFolders
                    localRevision = pullSave.revision
                }
                local.setLastRev(baseRev)
                // Полный снимок применён и сохранён — маркер recovery снят.
                fullSnapshotPull = false

                val freshAndDirty = local.withLocalWriteLock {
                    loadSnapshot() to outbox.snapshot()
                }
                val fresh = freshAndDirty.first
                tasks = fresh.tasks
                deletedTasks = fresh.deletedTasks
                notes = fresh.notes
                deletedNotes = fresh.deletedNotes
                folders = fresh.folders
                deletedFolders = fresh.deletedFolders
                localRevision = fresh.revision
                val allDirty = freshAndDirty.second
                if (allDirty.isEmpty()) {
                    return buildOutcome(
                        ok = true, baseRev = baseRev, conflicts = conflicts,
                        receivedTasks = receivedTasks, receivedNotes = receivedNotes,
                        receivedFolders = receivedFolders,
                        pushedTasks = pushedTasks, pushedNotes = pushedNotes,
                        pushedFolders = pushedFolders,
                        skipped = skipped, resetApplied = resetApplied, changed = false,
                        retriedConcurrentEdit = retriedConcurrentEdit,
                        retriedReset = retriedReset
                    )
                }
                // Очередной пакет: ≤5000 элементов на секцию и бюджет UTF-8 JSON.
                val snapshot = ServerPushBuilder.selectBatch(
                    snapshot = allDirty,
                    tasks = tasks,
                    deletedTasks = deletedTasks,
                    notes = notes,
                    deletedNotes = deletedNotes,
                    folders = folders,
                    deletedFolders = deletedFolders,
                    zone = zone
                )
                if (snapshot.isEmpty()) {
                    // Очередь не пуста, но ни один элемент не помещается в пакет
                    // (патологические данные больше бюджета поодиночке). Это не
                    // «всё актуально»: сообщаем честно, outbox остаётся на месте.
                    return Outcome(
                        ok = false,
                        message = "Не удалось сформировать пакет отправки: элементы очереди " +
                            "превышают допустимый размер пакета. Данные остались локально; " +
                            "синхронизация не завершена.",
                        rev = baseRev,
                        conflicts = conflicts,
                        skipped = skipped,
                        resetApplied = resetApplied,
                        retriedConcurrentEdit = retriedConcurrentEdit,
                        retriedReset = retriedReset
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
                // Пропущенные id остаются в outbox и попадают в каждый следующий
                // пакет; в счётчике учитываем их по одному разу.
                val newlySkipped = built.skippedKeys - skippedKeysAll
                skippedKeysAll += newlySkipped
                skipped += newlySkipped.size
                // Пропущенные/несериализованные id не снимаем: отправлять было
                // нечего, подтверждения от сервера по ним нет.
                if (built.changes.isEmpty()) {
                    // Запроса нет, но часть пометок подтверждается без него
                    // (note_texts удалённой/отсутствующей заметки): снимаем их,
                    // чтобы outbox не остался навсегда «грязным». Skipped и
                    // несериализованные id остаются до следующего запуска.
                    val autoAccepted = built.sentKeys - built.skippedKeys
                    if (autoAccepted.isNotEmpty()) {
                        outbox.commit(snapshot.accepting(autoAccepted))
                    }
                    return buildOutcome(
                        ok = true, baseRev = baseRev, conflicts = conflicts,
                        receivedTasks = receivedTasks, receivedNotes = receivedNotes,
                        receivedFolders = receivedFolders,
                        pushedTasks = pushedTasks, pushedNotes = pushedNotes,
                        pushedFolders = pushedFolders,
                        skipped = skipped, resetApplied = resetApplied, changed = true,
                        retriedConcurrentEdit = retriedConcurrentEdit,
                        retriedReset = retriedReset
                    )
                }

                val push = protocol.push(baseRev, built.changes)
                if (push.resetRequired) {
                    // t44: сервер отклонил push и НЕ применил его. Ответ нельзя
                    // сливать как дельту и нельзя подтверждать outbox. Курсор
                    // сбрасываем в 0, данные добираем полным pull, затем один
                    // повторный push. При повторном reset останавливаемся с
                    // ошибкой, сохраняя dirty/outbox.
                    resetApplied = true
                    baseRev = 0
                    // Сначала фиксируем незавершённую recovery: если pull/retry
                    // упадёт или процесс умрёт, следующая сессия не потеряет
                    // признак обязательного полного снимка.
                    local.setLastRev(RECOVERY_PENDING_REV)
                    if (resetRetryUsed) {
                        return Outcome(
                            ok = false,
                            message = "Сервер повторно потребовал полную сверку " +
                                "(reset_required). Локальные изменения сохранены в outbox; " +
                                "повторите синхронизацию.",
                            rev = 0,
                            conflicts = conflicts,
                            resetApplied = true,
                            retriedReset = true
                        )
                    }
                    resetRetryUsed = true
                    retriedReset = true
                    fullSnapshotPull = true
                    continue
                }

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

                baseRev = push.rev
                val pushSave = saveMerged(
                    tasks, deletedTasks, notes, deletedNotes, folders, deletedFolders, localRevision
                )
                if (!pushSave.ok) {
                    return Outcome(false, "Не удалось сохранить локальные данные после отправки")
                }
                // Подтверждаем только реально принятые сервером id/поколения:
                // skipped, конфликты и несериализованные id остаются в outbox.
                // Более новая локальная правка не снимается: commit проверяет
                // поколение строки.
                val accepted = acceptedKeys(built, push.conflicts, push.resetRequired)
                outbox.commit(snapshot.accepting(accepted))
                tasks = pushSave.tasks
                deletedTasks = pushSave.deletedTasks
                notes = pushSave.notes
                deletedNotes = pushSave.deletedNotes
                folders = pushSave.folders
                deletedFolders = pushSave.deletedFolders
                localRevision = pushSave.revision
                local.setLastRev(baseRev)

                // Правка пришла после формирования snapshot: push её не отправил.
                // Один повторный цикл — дочитываем/досылаем.
                if (pushSave.concurrentMerged && !concurrentRetryDone) {
                    concurrentRetryDone = true
                    retriedConcurrentEdit = true
                    continue
                }

                if (push.needsFullRepull && !fullRepullDone) {
                    fullRepullDone = true
                    fullSnapshotPull = true
                    // Конфликтные server_newer id не перекрываем локальной dirty-
                    // версией в полном снимке: серверная версия становится
                    // локальной, повторный push подтверждает её как неизменную.
                    fullRepullExcludeKeys = push.conflicts
                        .filter { it.isServerNewer }
                        .map { it.entity to it.id }
                        .toSet()
                    baseRev = 0
                    local.setLastRev(RECOVERY_PENDING_REV)
                    continue
                }

                if (outbox.hasDirty() && push.conflicts.isEmpty()) {
                    if (++batchRounds > MAX_BATCH_ROUNDS) {
                        return Outcome(false, "Слишком много пакетов отправки — синхронизация прервана")
                    }
                    continue
                }

                return buildOutcome(
                    ok = true, baseRev = baseRev, conflicts = conflicts,
                    receivedTasks = receivedTasks, receivedNotes = receivedNotes,
                    receivedFolders = receivedFolders,
                    pushedTasks = pushedTasks, pushedNotes = pushedNotes,
                    pushedFolders = pushedFolders,
                    skipped = skipped, resetApplied = resetApplied, changed = true,
                    retriedConcurrentEdit = retriedConcurrentEdit,
                    retriedReset = retriedReset
                )
            }
        } catch (e: ServerException) {
            if (fullSnapshotPull) {
                // Recovery не завершена: оставляем маркер, а не ложный 0/старый
                // курсор, чтобы следующая сессия начала с полного снимка.
                local.setLastRev(RECOVERY_PENDING_REV)
                return Outcome(false, e.message, rev = 0, conflicts = conflicts, resetApplied = true)
            }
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

    private fun saveFullSnapshot(
        pull: ServerSyncProtocol.PullBatch,
        excludeKeys: Set<Pair<String, String>>
    ): FullSnapshotSave = local.withLocalWriteLock {
        // Лок — реентерабельный (LocalWriteTracker/ReentrantLock), поэтому
        // loadSnapshot() и outbox.snapshot() выполняются в той же критической
        // секции, что и запись ниже.
        val localSnap = loadSnapshot()
        val dirty = outbox.snapshot()
        val dirtyOverlay = if (excludeKeys.isEmpty()) dirty else dirty.excluding(excludeKeys)
        val state = ServerMerge.applyFullSnapshot(
            localTasks = localSnap.tasks,
            localDeletedTasks = localSnap.deletedTasks,
            localNotes = localSnap.notes,
            localDeletedNotes = localSnap.deletedNotes,
            localFolders = localSnap.folders,
            localDeletedFolders = localSnap.deletedFolders,
            serverTasks = pull.tasks,
            serverDeletedTasks = pull.deletedTasks,
            serverNoteDeltas = pull.noteDeltas,
            serverDeletedNotes = pull.deletedNotes,
            serverFolders = pull.folders,
            serverDeletedFolders = pull.deletedFolders,
            dirty = dirtyOverlay
        )
        if (!local.saveTasks(state.tasks, state.deletedTasks) ||
            !local.saveNotes(state.notes, state.deletedNotes) ||
            !local.saveNoteFolders(state.folders, state.deletedFolders)
        ) {
            return@withLocalWriteLock FullSnapshotSave(
                ok = false,
                revision = local.localRevision(),
                tasks = state.tasks,
                deletedTasks = state.deletedTasks,
                notes = state.notes,
                deletedNotes = state.deletedNotes,
                folders = state.folders,
                deletedFolders = state.deletedFolders
            )
        }
        FullSnapshotSave(
            ok = true,
            revision = local.localRevision(),
            tasks = state.tasks,
            deletedTasks = state.deletedTasks,
            notes = state.notes,
            deletedNotes = state.deletedNotes,
            folders = state.folders,
            deletedFolders = state.deletedFolders
        )
    }

    /**
     * Какие отправленные id можно подтвердить после push.
     *
     * Консервативное правило: отправленное минус skipped минус все серверные
     * конфликты. Метки `notes` и `note_texts` подтверждаются независимо: для
     * живой заметки заголовок и текст — самостоятельные сущности со своими
     * timestamp/dirty, поэтому конфликт по одной части оставляет в outbox только
     * её, а принятая часть снимается. При `reset_required` сервер push не
     * применял — не подтверждаем ничего. Пустой id в конфликте не позволяет
     * однозначно сопоставить элемент — также ничего не подтверждаем.
     */
    private fun acceptedKeys(
        built: ServerPushBuilder.Built,
        conflicts: List<ServerConflict>,
        resetRequired: Boolean
    ): Set<Pair<String, String>> {
        if (resetRequired || conflicts.any { it.id.isEmpty() }) return emptySet()

        val conflictKeys = conflicts.asSequence()
            .map { it.entity to it.id }
            .toSet()
        val accepted = LinkedHashSet<Pair<String, String>>()
        for (key in built.sentKeys) {
            if (key in built.skippedKeys || key in conflictKeys) continue
            accepted += key
        }
        return accepted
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
                    hasText = note.hasText,
                    textModified = note.textModified.ifEmpty { note.modified },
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
        retriedConcurrentEdit: Boolean,
        retriedReset: Boolean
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
        if (retriedReset) {
            parts += "повторный push после полного сброса"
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
            retriedConcurrentEdit = retriedConcurrentEdit,
            retriedReset = retriedReset
        )
    }
}
