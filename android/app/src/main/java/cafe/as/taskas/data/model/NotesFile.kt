package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Снимок заметок в памяти: живые заметки и надгробия.
 *
 * Это не формат файла — хранилище работает с таблицами `notes` + `note_texts`
 * (`filesDir/taskas.db`). Модель осталась ради UI.
 */
data class NotesFile(
    @SerializedName("notes") var notes: List<Note> = emptyList(),
    @SerializedName("deleted") var deleted: List<Tombstone> = emptyList()
)
