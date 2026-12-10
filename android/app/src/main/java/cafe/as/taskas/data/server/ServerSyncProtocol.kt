package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone
import java.time.ZoneId

/**
 * Протокол sync.php сервера Taskas: дочитывание по `has_more`, обработка
 * `reset_required`, разбор дельт и конфликтов.
 *
 * Работает поверх [ServerApi], поэтому проверяется на фейковом сервере без
 * сети. Локальное состояние здесь не трогается — это задача вызывающего
 * ([ServerSyncSession]).
 */
class ServerSyncProtocol(
    private val api: ServerApi,
    private val zone: ZoneId = ZoneId.systemDefault()
) {

    private companion object {
        const val MAX_PAGES = 1000
    }

    data class PullBatch(
        val tasks: List<Task>,
        val deletedTasks: List<Tombstone>,
        val noteDeltas: List<ServerNoteDelta>,
        val deletedNotes: List<Tombstone>,
        val folders: List<NoteFolder> = emptyList(),
        val deletedFolders: List<Tombstone> = emptyList(),
        val rev: Long,
        /** Сервер потребовал полной сверки, и она уже выполнена (base_rev=0). */
        val resetApplied: Boolean = false
    )

    data class PushBatch(
        val tasks: List<Task>,
        val deletedTasks: List<Tombstone>,
        val noteDeltas: List<ServerNoteDelta>,
        val deletedNotes: List<Tombstone>,
        val folders: List<NoteFolder> = emptyList(),
        val deletedFolders: List<Tombstone> = emptyList(),
        val rev: Long,
        val conflicts: List<ServerConflict>,
        /**
         * Сервер ответил `server_newer`, но не прислал версию элемента в
         * `changes` (она вне окна ревизий или старше base_rev) — нужна полная
         * сверка `base_rev = 0`.
         */
        val needsFullRepull: Boolean,
        /** Сервер отклонил push через `reset_required`; [rev] = 0. */
        val resetRequired: Boolean
    )

    /** Скачать все дельты начиная с [baseRev], дочитывая `has_more`. */
    suspend fun pull(baseRev: Long): PullBatch {
        var base = baseRev.coerceAtLeast(0)
        var restarted = false
        var pages = 0
        val acc = Accumulator(zone)

        while (true) {
            val response = api.sync(base, SyncChanges())
            if (response.resetRequired && !restarted) {
                // Наша ревизия впереди серверной (БД восстановили) — полная сверка.
                restarted = true
                acc.clear()
                base = 0
                continue
            }
            acc.add(response)

            if (response.hasMore) {
                if (response.rev <= base) {
                    throw ServerException(
                        ServerErrorKind.PROTOCOL,
                        "Сервер вернул некорректное окно ревизий"
                    )
                }
                base = response.rev
                if (++pages > MAX_PAGES) {
                    throw ServerException(
                        ServerErrorKind.PROTOCOL,
                        "Слишком много страниц синхронизации — прервано"
                    )
                }
                continue
            }
            base = response.rev
            break
        }
        return acc.toPullBatch(base, resetApplied = restarted)
    }

    /** Отправить изменения и дочитать ответ (включая `has_more`). */
    suspend fun push(baseRev: Long, firstChanges: SyncChanges): PushBatch {
        var base = baseRev.coerceAtLeast(0)
        var first = true
        var pages = 0
        var resetSeen = false
        val acc = Accumulator(zone)
        val conflicts = ArrayList<ServerConflict>()

        while (true) {
            val response = api.sync(base, if (first) firstChanges else SyncChanges())
            first = false
            acc.add(response)
            conflicts += response.conflicts

            if (response.resetRequired) {
                // t44: при reset_required сервер отклоняет push и не применяет
                // его. Нельзя считать изменения применёнными и нельзя двигать
                // base на response.rev — курсор обнуляется, данные добираются
                // полным pull, outbox остаётся для повторного push.
                resetSeen = true
                acc.clear()
                base = 0
                break
            }
            if (response.hasMore) {
                if (response.rev <= base) {
                    throw ServerException(
                        ServerErrorKind.PROTOCOL,
                        "Сервер вернул некорректное окно ревизий"
                    )
                }
                base = response.rev
                if (++pages > MAX_PAGES) {
                    throw ServerException(
                        ServerErrorKind.PROTOCOL,
                        "Слишком много страниц синхронизации — прервано"
                    )
                }
                continue
            }
            base = response.rev
            break
        }

        var needsFullRepull = resetSeen
        for (conflict in conflicts) {
            if (!conflict.isServerNewer) continue
            if (!acc.has(conflict.entity, conflict.id)) {
                // Версия конфликтного элемента не пришла в этом ответе.
                needsFullRepull = true
            }
        }

        val batch = acc.toPullBatch(base)
        return PushBatch(
            tasks = batch.tasks,
            deletedTasks = batch.deletedTasks,
            noteDeltas = batch.noteDeltas,
            deletedNotes = batch.deletedNotes,
            folders = batch.folders,
            deletedFolders = batch.deletedFolders,
            rev = base,
            conflicts = conflicts,
            needsFullRepull = needsFullRepull,
            resetRequired = resetSeen
        )
    }

    // ------------------------------------------------------------------
    // Накопитель дельт
    // ------------------------------------------------------------------

    private class Accumulator(private val zone: ZoneId) {
        private data class NoteMeta(val note: Note, val hasFolderId: Boolean)

        private val tasks = LinkedHashMap<String, Task>()
        private val deletedTasks = LinkedHashMap<String, Tombstone>()
        private val noteMeta = LinkedHashMap<String, NoteMeta>()
        private val noteTexts = LinkedHashMap<String, NoteTextDelta>()
        private val deletedNotes = LinkedHashMap<String, Tombstone>()
        private val folders = LinkedHashMap<String, NoteFolder>()
        private val deletedFolders = LinkedHashMap<String, Tombstone>()

        fun clear() {
            tasks.clear()
            deletedTasks.clear()
            noteMeta.clear()
            noteTexts.clear()
            deletedNotes.clear()
            folders.clear()
            deletedFolders.clear()
        }

        fun add(response: SyncResponse) {
            for (item in response.changes.tasks) {
                if (!ServerMapper.isValidId(item.id)) continue
                if (item.deleted != 0) {
                    tasks.remove(item.id)
                    ServerMapper.taskTombstoneFrom(item, zone)?.let { deletedTasks[item.id] = it }
                } else {
                    val task = ServerMapper.taskFrom(item, zone) ?: continue
                    deletedTasks.remove(item.id)
                    tasks[item.id] = task
                }
            }
            for (item in response.changes.noteFolders) {
                if (!ServerMapper.isValidId(item.id)) continue
                if (item.deleted != 0) {
                    folders.remove(item.id)
                    ServerMapper.noteFolderTombstoneFrom(item, zone)?.let {
                        deletedFolders[item.id] = it
                    }
                } else {
                    val folder = ServerMapper.noteFolderFrom(item, zone) ?: continue
                    deletedFolders.remove(item.id)
                    folders[item.id] = folder
                }
            }
            for (item in response.changes.notes) {
                if (!ServerMapper.isValidId(item.id)) continue
                if (item.deleted != 0) {
                    noteMeta.remove(item.id)
                    ServerMapper.noteTombstoneFrom(item, zone)?.let { deletedNotes[item.id] = it }
                } else {
                    val note = ServerMapper.noteFrom(item, zone) ?: continue
                    deletedNotes.remove(item.id)
                    noteMeta[item.id] = NoteMeta(note, hasFolderId = item.folderId != null)
                }
            }
            for (item in response.changes.noteTexts) {
                val delta = ServerMapper.noteTextFrom(item, zone) ?: continue
                noteTexts[delta.noteId] = delta
            }
        }

        /** Есть ли в накопленном ответе версия конфликтного элемента. */
        fun has(entity: String, id: String): Boolean = when (entity) {
            "tasks" -> tasks.containsKey(id) || deletedTasks.containsKey(id)
            "notes" -> noteMeta.containsKey(id) || deletedNotes.containsKey(id)
            "note_folders" -> folders.containsKey(id) || deletedFolders.containsKey(id)
            "note_texts" -> noteTexts.containsKey(id)
            else -> true
        }

        fun toPullBatch(rev: Long, resetApplied: Boolean = false): PullBatch {
            val noteIds = sortedSetOf<String>()
            noteIds += noteMeta.keys
            noteIds += noteTexts.keys

            val deltas = ArrayList<ServerNoteDelta>(noteIds.size)
            for (id in noteIds) {
                if (deletedNotes.containsKey(id)) continue
                val meta = noteMeta[id]
                val text = noteTexts[id]
                val note = Note(
                    id = id,
                    title = meta?.note?.title.orEmpty(),
                    modified = meta?.note?.modified.orEmpty(),
                    text = text?.content.orEmpty(),
                    folderId = meta?.note?.folderId.orEmpty(),
                    rev = meta?.note?.rev ?: 0L
                )
                var textModified = ""
                var hasText = false
                if (text != null) {
                    hasText = true
                    textModified = text.modified
                    if (textModified > note.modified) note.modified = textModified
                }
                deltas += ServerNoteDelta(
                    note = note,
                    hasText = hasText,
                    textModified = textModified,
                    hasFolderId = meta?.hasFolderId ?: false
                )
            }

            return PullBatch(
                tasks = tasks.values.toList(),
                deletedTasks = deletedTasks.values.toList(),
                noteDeltas = deltas,
                deletedNotes = deletedNotes.values.toList(),
                folders = folders.values.toList(),
                deletedFolders = deletedFolders.values.toList(),
                rev = rev,
                resetApplied = resetApplied
            )
        }
    }
}
