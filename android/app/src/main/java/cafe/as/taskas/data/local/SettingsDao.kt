package cafe.`as`.taskas.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/** SQL-доступ к `settings` (плоская key/value) и `sync_state`. */
internal class SettingsDao(private val db: SQLiteDatabase) {

    fun loadAll(): Map<String, String> {
        val result = HashMap<String, String>()
        db.rawQuery("SELECT key, value FROM settings", null).use { cursor ->
            while (cursor.moveToNext()) {
                result[cursor.getString(0)] = cursor.getString(1) ?: ""
            }
        }
        return result
    }

    fun replaceAll(values: Map<String, String>) {
        db.delete("settings", null, null)
        for ((key, value) in values) {
            val content = ContentValues().apply {
                put("key", key)
                put("value", value)
            }
            db.insertOrThrow("settings", null, content)
        }
    }

    fun count(): Int = db.rawQuery("SELECT COUNT(*) FROM settings", null).use {
        if (it.moveToFirst()) it.getInt(0) else 0
    }
}

/** SQL-доступ к `sync_state` (base_rev и служебные флаги миграции). */
internal class SyncStateDao(private val db: SQLiteDatabase) {

    fun get(key: String): String {
        db.rawQuery("SELECT value FROM sync_state WHERE key = ?", arrayOf(key)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
        }
    }

    fun put(key: String, value: String) {
        val content = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        upsert(db, "sync_state", "key", key, content)
    }

    fun remove(key: String) {
        db.delete("sync_state", "key = ?", arrayOf(key))
    }
}
