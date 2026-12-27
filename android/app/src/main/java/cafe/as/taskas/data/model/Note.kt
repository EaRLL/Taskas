package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Заметка в локальной БД SQLite (таблицы `notes` + `note_texts`) и в обмене
 * с сервером Taskas.
 *
 * Метаданные и текст на сервере хранятся раздельно (`notes` и `note_texts`),
 * но Android-модель объединяет их ради существующего UI. [folderId] хранится
 * и синхронизируется, даже если Android-UI пока не показывает папки — иначе
 * правка заметки на телефоне сбрасывала бы папку на сервере.
 */
data class Note(
    @SerializedName("id") var id: String = "",
    @SerializedName("title") var title: String = "",
    @SerializedName("modified") var modified: String = "",
    @SerializedName("text") var text: String = "",
    /** Independent timestamp for the note_texts row. */
    @Transient var textModified: String = "",
    /** Есть ли локально строка note_texts (presence); пустой текст — валидное значение. */
    @Transient var hasText: Boolean = true,
    /** Папка заметки; пусто — корень. */
    @SerializedName("folder_id") var folderId: String = "",
    /** Ревизия строки на сервере (только локальная БД, в JSON не пишется). */
    @Transient var rev: Long = 0
)
