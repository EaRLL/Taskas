package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Снимок заметок в памяти и DTO legacy-схемы v3 (`notes_local.json`).
 *
 * После перехода на SQLite это не файл локального хранилища: модель осталась
 * ради UI и одноразового чтения старого JSON при миграции (`LegacyJson`).
 * Запись идёт в таблицы `notes` + `note_texts` (`filesDir/taskas.db`).
 *
 * ```json
 * {"version":3,"lastModified":"...","notes":[{"id","title","modified","text"}],
 *  "deleted":[{"id","modified"}]}
 * ```
 */
data class NotesFile(
    @SerializedName("version") var version: Int = CURRENT_VERSION,
    @SerializedName("lastModified") var lastModified: String = "",
    @SerializedName("notes") var notes: List<Note> = emptyList(),
    @SerializedName("deleted") var deleted: List<Tombstone> = emptyList()
) {
    companion object {
        /** Версия legacy-формата, которую читает миграция. */
        const val CURRENT_VERSION = 3
    }
}
