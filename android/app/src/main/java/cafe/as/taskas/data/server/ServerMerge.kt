package cafe.`as`.taskas.data.server

import cafe.`as`.taskas.data.local.Outbox
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NoteFolder
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.Tombstone

/** Один текст заметки, пришедший с сервера (note_texts). */
data class NoteTextDelta(
    val noteId: String,
    val content: String,
    /** Время изменения текста в клиентском формате (или пусто). */
    val modified: String
)

/**
 * Дельта заметки: метаданные и текст приходят раздельно и имеют разные
 * `updated_at`, поэтому их нужно сравнивать тоже раздельно.
 * [hasFolderId] = false, если сервер вообще не прислал `folder_id` (старая
 * версия) — тогда локальная папка не затирается.
 */
data class ServerNoteDelta(
    val note: Note,
    val hasText: Boolean,
    val textModified: String,
    val hasFolderId: Boolean = true,
    val hasMetadata: Boolean = true
)

/**
 * Применение дельт Taskas Server к локальному состоянию — порт
 * `ApplyServerTaskDeltas` / `ApplyServerNoteDeltas` из десктопного `AppSync.cpp`.
 *
 * Здесь та же LWW-семантика: побеждает более новое событие, но дельты — это
 * не полный снимок, а отдельные события: применяем только то, что пришло, и
 * не трогаем отсутствующие элементы. Равенство времени трактуется как
 * «серверная версия верна» (эхо собственного push).
 *
 * Возвращаемые `resolved` — id, которые уже совпадают с сервером: их dirty-метки
 * нужно снять, чтобы не отправлять повторно.
 */
object ServerMerge {

    data class TaskApply(
        val tasks: List<Task>,
        val deleted: List<Tombstone>,
        val resolved: Set<String>,
        val changed: Boolean
    )

    data class NoteApply(
        val notes: List<Note>,
        val deleted: List<Tombstone>,
        val resolved: Set<String>,
        val resolvedText: Set<String> = emptySet(),
        val changed: Boolean
    )

    data class SnapshotState(
        val tasks: List<Task>,
        val deletedTasks: List<Tombstone>,
        val notes: List<Note>,
        val deletedNotes: List<Tombstone>,
        val folders: List<NoteFolder>,
        val deletedFolders: List<Tombstone>
    )

    data class FolderApply(
        val folders: List<NoteFolder>,
        val deleted: List<Tombstone>,
        val resolved: Set<String>,
        val changed: Boolean
    )

    // ------------------------------------------------------------------
    // Задачи
    // ------------------------------------------------------------------

    fun applyTaskDeltas(
        localTasks: List<Task>,
        localDeleted: List<Tombstone>,
        serverTasks: List<Task>,
        serverDeleted: List<Tombstone>
    ): TaskApply {
        val tasks = ArrayList(localTasks)
        val deleted = ArrayList(localDeleted)
        val resolved = LinkedHashSet<String>()

        for (st in serverTasks) {
            val idx = tasks.indexOfFirst { it.id == st.id }
            if (idx >= 0) {
                // Сервер новее или равен — серверная версия; иначе локальная
                // правка новее и останется dirty для следующего push.
                if (st.modified >= tasks[idx].modified) {
                    tasks[idx] = st
                    resolved += st.id
                }
                continue
            }
            val tombIdx = deleted.indexOfFirst { it.id == st.id }
            if (tombIdx >= 0) {
                if (deleted[tombIdx].modified > st.modified) continue
                deleted.removeAt(tombIdx)
            }
            tasks += st
            resolved += st.id
        }

        for (dt in serverDeleted) {
            val idx = tasks.indexOfFirst { it.id == dt.id }
            if (idx >= 0) {
                if (tasks[idx].modified > dt.modified) continue
                tasks.removeAt(idx)
                upsertTombstone(deleted, dt.id, dt.modified)
                resolved += dt.id
                continue
            }
            val tombIdx = deleted.indexOfFirst { it.id == dt.id }
            if (tombIdx < 0) {
                upsertTombstone(deleted, dt.id, dt.modified)
            } else if (dt.modified > deleted[tombIdx].modified) {
                deleted[tombIdx] = Tombstone(dt.id, dt.modified)
            }
            resolved += dt.id
        }

        return TaskApply(
            tasks = tasks,
            deleted = deleted,
            resolved = resolved,
            changed = tasks != localTasks || deleted != localDeleted
        )
    }

    // ------------------------------------------------------------------
    // Заметки
    // ------------------------------------------------------------------

    fun applyNoteDeltas(
        localNotes: List<Note>,
        localDeleted: List<Tombstone>,
        deltas: List<ServerNoteDelta>,
        serverDeleted: List<Tombstone>
    ): NoteApply {
        val notes = ArrayList(localNotes)
        val deleted = ArrayList(localDeleted)
        val resolved = LinkedHashSet<String>()
        val resolvedText = LinkedHashSet<String>()

        for (delta in deltas) {
            val idx = notes.indexOfFirst { it.id == delta.note.id }
            if (idx >= 0) {
                var current = notes[idx]
                // Метаданные и текст — независимые части со своими timestamp.
                if (delta.hasMetadata && delta.note.modified.isNotEmpty() &&
                    delta.note.modified >= current.modified
                ) {
                    current = current.copy(
                        title = delta.note.title,   // пустой title — валидное значение
                        folderId = if (delta.hasFolderId) delta.note.folderId else current.folderId,
                        modified = delta.note.modified,
                        rev = delta.note.rev
                    )
                    resolved += delta.note.id
                }
                if (delta.hasText) {
                    val textTs = delta.textModified.ifEmpty { delta.note.modified }
                    val localTextTs = current.textModified.ifEmpty { current.modified }
                    val localHasText = current.hasText && (current.textModified.isNotEmpty() || current.text.isNotEmpty())
                    // Пустой текст — сохранённое значение (presence), а не отсутствие.
                    if (!localHasText || (textTs.isNotEmpty() && textTs >= localTextTs)) {
                        current = current.copy(
                            text = delta.note.text,
                            textModified = textTs,
                            hasText = true
                        )
                        resolvedText += delta.note.id
                    }
                }
                notes[idx] = current
                continue
            }

            // Текст без метаданных не создаёт заметку.
            if (!delta.hasMetadata && delta.hasText) continue
            if (!delta.hasMetadata) continue

            val tombIdx = deleted.indexOfFirst { it.id == delta.note.id }
            if (tombIdx >= 0) {
                if (deleted[tombIdx].modified > delta.note.modified) continue
                deleted.removeAt(tombIdx)
            }
            var note = delta.note.copy(
                text = "",
                textModified = "",
                hasText = false
            )
            if (delta.hasText) {
                val textTs = delta.textModified.ifEmpty { delta.note.modified }
                note = note.copy(
                    text = delta.note.text,
                    textModified = textTs,
                    hasText = true
                )
                resolvedText += note.id
            }
            notes += note
            resolved += note.id
        }

        for (dt in serverDeleted) {
            val idx = notes.indexOfFirst { it.id == dt.id }
            if (idx >= 0) {
                if (notes[idx].modified > dt.modified) continue
                notes.removeAt(idx)
                upsertTombstone(deleted, dt.id, dt.modified)
                resolved += dt.id
                resolvedText += dt.id
                continue
            }
            val tombIdx = deleted.indexOfFirst { it.id == dt.id }
            if (tombIdx < 0) {
                upsertTombstone(deleted, dt.id, dt.modified)
            } else if (dt.modified > deleted[tombIdx].modified) {
                deleted[tombIdx] = Tombstone(dt.id, dt.modified)
            }
            resolved += dt.id
            resolvedText += dt.id
        }

        return NoteApply(
            notes = notes,
            deleted = deleted,
            resolved = resolved,
            resolvedText = resolvedText,
            changed = notes != localNotes || deleted != localDeleted
        )
    }

    /** Как `UpsertTombstoneLocal`: не откатывает время существующего надгробия. */
    fun upsertTombstone(list: MutableList<Tombstone>, id: String, whenTs: String) {
        if (id.isEmpty()) return
        val whenValue = whenTs.ifEmpty { ServerTime.nowClient() }
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) {
            list += Tombstone(id, whenValue)
        } else if (whenValue > list[idx].modified) {
            list[idx] = Tombstone(id, whenValue)
        }
    }

    // ------------------------------------------------------------------
    // Папки заметок
    // ------------------------------------------------------------------

    /**
     * Применить дельты `note_folders` с той же LWW-семантикой, что у задач и
     * заметок. Папки Android-UI не показывает, но без этого они терялись бы.
     */
    fun applyFolderDeltas(
        localFolders: List<NoteFolder>,
        localDeleted: List<Tombstone>,
        serverFolders: List<NoteFolder>,
        serverDeleted: List<Tombstone>
    ): FolderApply {
        val folders = ArrayList(localFolders)
        val deleted = ArrayList(localDeleted)
        val resolved = LinkedHashSet<String>()

        for (folder in serverFolders) {
            val idx = folders.indexOfFirst { it.id == folder.id }
            if (idx >= 0) {
                if (folder.modified >= folders[idx].modified) {
                    folders[idx] = folder
                    resolved += folder.id
                }
                continue
            }
            val tombIdx = deleted.indexOfFirst { it.id == folder.id }
            if (tombIdx >= 0) {
                if (deleted[tombIdx].modified > folder.modified) continue
                deleted.removeAt(tombIdx)
            }
            folders += folder
            resolved += folder.id
        }

        for (tomb in serverDeleted) {
            val idx = folders.indexOfFirst { it.id == tomb.id }
            if (idx >= 0) {
                if (folders[idx].modified > tomb.modified) continue
                folders.removeAt(idx)
                upsertTombstone(deleted, tomb.id, tomb.modified)
                resolved += tomb.id
                continue
            }
            val tombIdx = deleted.indexOfFirst { it.id == tomb.id }
            if (tombIdx < 0) {
                upsertTombstone(deleted, tomb.id, tomb.modified)
            } else if (tomb.modified > deleted[tombIdx].modified) {
                deleted[tombIdx] = Tombstone(tomb.id, tomb.modified)
            }
            resolved += tomb.id
        }

        return FolderApply(
            folders = folders,
            deleted = deleted,
            resolved = resolved,
            changed = folders != localFolders || deleted != localDeleted
        )
    }

    fun applyFullSnapshot(
        localTasks: List<Task>,
        localDeletedTasks: List<Tombstone>,
        localNotes: List<Note>,
        localDeletedNotes: List<Tombstone>,
        localFolders: List<NoteFolder>,
        localDeletedFolders: List<Tombstone>,
        serverTasks: List<Task>,
        serverDeletedTasks: List<Tombstone>,
        serverNoteDeltas: List<ServerNoteDelta>,
        serverDeletedNotes: List<Tombstone>,
        serverFolders: List<NoteFolder>,
        serverDeletedFolders: List<Tombstone>,
        dirty: Outbox.Snapshot
    ): SnapshotState {
        // ---- Задачи ----
        val taskLive = LinkedHashMap<String, Task>()
        val taskTomb = LinkedHashMap<String, Tombstone>()
        for (t in serverTasks) taskLive[t.id] = t
        for (t in serverDeletedTasks) taskTomb[t.id] = t
        val dirtyTasks = dirty.taskIds
        for (t in localTasks) {
            if (t.id in dirtyTasks) {
                taskTomb.remove(t.id)
                taskLive[t.id] = t
            }
        }
        for (t in localDeletedTasks) {
            if (t.id in dirtyTasks) {
                taskLive.remove(t.id)
                taskTomb[t.id] = t
            }
        }

        // ---- Заметки: независимые части notes / note_texts ----
        val serverMeta = LinkedHashMap<String, Note>()
        val serverTexts = LinkedHashMap<String, Pair<String, String>>() // id -> (text, textModified)
        for (d in serverNoteDeltas) {
            if (d.hasMetadata) {
                serverMeta[d.note.id] = d.note.copy(text = "", textModified = "", hasText = false)
            }
            if (d.hasText) {
                serverTexts[d.note.id] = d.note.text to d.textModified.ifEmpty { d.note.modified }
            }
        }
        val noteLive = LinkedHashMap<String, Note>()
        for ((id, meta) in serverMeta) {
            val text = serverTexts[id]
            noteLive[id] = if (text != null) meta.copy(text = text.first, textModified = text.second, hasText = true) else meta
        }
        val noteTomb = LinkedHashMap<String, Tombstone>()
        for (t in serverDeletedNotes) noteTomb[t.id] = t
        val dirtyMeta = dirty.noteIds
        val dirtyText = dirty.noteTextIds
        for (local in localNotes) {
            val id = local.id
            val metaDirty = id in dirtyMeta
            val textDirty = id in dirtyText
            val base = noteLive[id]
            if (metaDirty) {
                noteTomb.remove(id)
                var merged = local.copy(
                    // если текст не dirty, берём серверную часть текста (или отсутствие)
                    text = if (textDirty) local.text else base?.text.orEmpty(),
                    textModified = if (textDirty) local.textModified else base?.textModified.orEmpty(),
                    hasText = if (textDirty) local.hasText else base?.hasText == true
                )
                if (!textDirty && !local.hasText && base == null) {
                    merged = merged.copy(hasText = false, text = "", textModified = "")
                }
                noteLive[id] = merged
            } else if (textDirty && base != null) {
                noteLive[id] = base.copy(
                    text = local.text,
                    textModified = local.textModified.ifEmpty { local.modified },
                    hasText = local.hasText
                )
            }
            // clean-заметка: остаётся серверная версия (или отсутствует)
        }
        for (t in localDeletedNotes) {
            if (t.id in dirtyMeta) {
                noteLive.remove(t.id)
                noteTomb[t.id] = t
            }
        }

        // ---- Папки ----
        val folderLive = LinkedHashMap<String, NoteFolder>()
        val folderTomb = LinkedHashMap<String, Tombstone>()
        for (f in serverFolders) folderLive[f.id] = f
        for (t in serverDeletedFolders) folderTomb[t.id] = t
        val dirtyFolders = dirty.folderIds
        for (f in localFolders) {
            if (f.id in dirtyFolders) {
                folderTomb.remove(f.id)
                folderLive[f.id] = f
            }
        }
        for (t in localDeletedFolders) {
            if (t.id in dirtyFolders) {
                folderLive.remove(t.id)
                folderTomb[t.id] = t
            }
        }

        return SnapshotState(
            tasks = taskLive.values.toList(),
            deletedTasks = taskTomb.values.toList(),
            notes = noteLive.values.toList(),
            deletedNotes = noteTomb.values.toList(),
            folders = folderLive.values.toList(),
            deletedFolders = folderTomb.values.toList()
        )
    }
}
