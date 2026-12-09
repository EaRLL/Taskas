package cafe.`as`.taskas.data.server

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
 * `updated_at`, поэтому их нужно сравнивать тоже раздельно (N9 на десктопе).
 * [hasFolderId] = false, если сервер вообще не прислал `folder_id` (старая
 * версия) — тогда локальная папка не затирается.
 */
data class ServerNoteDelta(
    val note: Note,
    val hasText: Boolean,
    val textModified: String,
    val hasFolderId: Boolean = true
)

/**
 * Применение дельт Taskas Server к локальному состоянию — порт
 * `ApplyServerTaskDeltas` / `ApplyServerNoteDeltas` из десктопного `AppSync.cpp`.
 *
 * Здесь та же LWW-семантика, что и у v3-слияния
 * (`TaskMerge.mergeWithTombstones`), но дельты — это не полный снимок, а
 * отдельные события: применяем только то, что пришло, и не трогаем
 * отсутствующие элементы. Равенство времени трактуется как «серверная версия
 * верна» (эхо собственного push).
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
        val changed: Boolean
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

        for (delta in deltas) {
            val idx = notes.indexOfFirst { it.id == delta.note.id }
            if (idx >= 0) {
                var current = notes[idx]
                // У метаданных и текста РАЗНЫЕ updated_at на сервере.
                val metaNewer = delta.note.modified >= current.modified
                if (metaNewer && delta.note.title.isNotEmpty()) {
                    current = current.copy(title = delta.note.title)
                }
                // folder_id: обновляем только если сервер прислал это поле.
                // Иначе старая версия сервера/ответа сбросила бы папку.
                if (metaNewer && delta.hasFolderId) {
                    current = current.copy(folderId = delta.note.folderId)
                }
                if (delta.hasText) {
                    val textTs = delta.textModified.ifEmpty { delta.note.modified }
                    // Не затираем более новый локальный текст старым серверным.
                    if (textTs >= current.modified || current.text.isEmpty()) {
                        current = current.copy(text = delta.note.text)
                    }
                }
                if (metaNewer) {
                    current = current.copy(modified = delta.note.modified, rev = delta.note.rev)
                    resolved += delta.note.id
                }
                notes[idx] = current
                continue
            }

            // Дельта только по тексту, а метаданных заметки локально нет:
            // ждём дельту метаданных, иначе создали бы «мусорную» заметку.
            if (delta.note.title.isEmpty() && delta.hasText) continue

            val tombIdx = deleted.indexOfFirst { it.id == delta.note.id }
            if (tombIdx >= 0) {
                if (deleted[tombIdx].modified > delta.note.modified) continue
                deleted.removeAt(tombIdx)
            }
            var note = delta.note.copy()
            if (note.title.isEmpty()) note = note.copy(title = note.id)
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

        return NoteApply(
            notes = notes,
            deleted = deleted,
            resolved = resolved,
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
}
