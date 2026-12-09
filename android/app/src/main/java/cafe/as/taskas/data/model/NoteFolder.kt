package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Папка заметок (таблица `note_folders`, сущность `note_folders` сервера).
 *
 * Иерархия — через [parentId] (пусто = корень), удаление — надгробием
 * ([deleted] в БД). Android-UI пока не показывает папки, но модель и таблица
 * нужны, чтобы данные не терялись при синхронизации.
 */
data class NoteFolder(
    @SerializedName("id") var id: String = "",
    @SerializedName("parent_id") var parentId: String = "",
    @SerializedName("name") var name: String = "",
    /** Цвет RRGGBB без `#`; по умолчанию — как на сервере/десктопе. */
    @SerializedName("color") var color: String = DEFAULT_COLOR,
    @SerializedName("modified") var modified: String = "",
    /** Ревизия строки на сервере (только локальная БД). */
    @Transient var rev: Long = 0
) {
    companion object {
        /** Цвет папки по умолчанию (как в `cloud/schema.sql`). */
        const val DEFAULT_COLOR = "4F8C75"
    }
}
