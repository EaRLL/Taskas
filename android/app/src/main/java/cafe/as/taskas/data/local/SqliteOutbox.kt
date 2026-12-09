package cafe.`as`.taskas.data.local

import android.database.sqlite.SQLiteDatabase

/**
 * SQL-операции над таблицей `outbox` и реализация [Outbox.PendingOutbox]
 * поверх SQLite.
 *
 * `generation` — монотонно растущий номер пометки. При успешном push
 * `commit(snapshot)` удаляет строку только если поколение не изменилось:
 * правка, сделанная во время сети, остаётся в outbox и уедет следующим циклом.
 */
internal object OutboxSql {

    private const val GENERATION_KEY = "outbox.generation"

    fun snapshot(db: SQLiteDatabase): Outbox.Snapshot {
        val entries = ArrayList<Outbox.Entry>()
        db.rawQuery(
            "SELECT entity, id, generation, operation FROM outbox ORDER BY entity, id",
            null
        ).use { cursor ->
            val entityIdx = cursor.getColumnIndexOrThrow("entity")
            val idIdx = cursor.getColumnIndexOrThrow("id")
            val genIdx = cursor.getColumnIndexOrThrow("generation")
            val opIdx = cursor.getColumnIndexOrThrow("operation")
            while (cursor.moveToNext()) {
                entries += Outbox.Entry(
                    entity = cursor.getString(entityIdx),
                    id = cursor.getString(idIdx),
                    generation = cursor.getLong(genIdx),
                    operation = cursor.getString(opIdx)
                )
            }
        }
        return Outbox.Snapshot(entries)
    }

    /** Поставить/обновить пометку в текущей транзакции вызывающего. */
    fun enqueue(db: SQLiteDatabase, entity: String, id: String, operation: String) {
        if (entity.isEmpty() || id.isEmpty()) return
        val nextGeneration = nextGeneration(db)
        db.execSQL(
            "INSERT OR REPLACE INTO outbox(entity, id, generation, operation) VALUES(?, ?, ?, ?)",
            arrayOf<Any?>(entity, id, nextGeneration, operation)
        )
        db.execSQL(
            "INSERT OR REPLACE INTO sync_state(key, value) VALUES(?, ?)",
            arrayOf<Any?>(GENERATION_KEY, nextGeneration.toString())
        )
    }

    /**
     * Монотонное поколение: не сбрасывается при опустевшем outbox, поэтому
     * устаревший снимок не сможет удалить новую пометку с тем же номером.
     */
    private fun nextGeneration(db: SQLiteDatabase): Long {
        val stored = db.rawQuery(
            "SELECT value FROM sync_state WHERE key = ?", arrayOf(GENERATION_KEY)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.toLongOrNull() ?: 0L else 0L
        }
        val maxInOutbox = db.rawQuery(
            "SELECT COALESCE(MAX(generation), 0) FROM outbox", null
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        return maxOf(stored, maxInOutbox) + 1
    }

    fun commit(db: SQLiteDatabase, snapshot: Outbox.Snapshot) {
        for (entry in snapshot.entries) {
            db.execSQL(
                "DELETE FROM outbox WHERE entity = ? AND id = ? AND generation = ?",
                arrayOf<Any?>(entry.entity, entry.id, entry.generation)
            )
        }
    }

    fun unmark(db: SQLiteDatabase, entity: String, id: String) {
        db.execSQL("DELETE FROM outbox WHERE entity = ? AND id = ?", arrayOf(entity, id))
    }

    fun clear(db: SQLiteDatabase) {
        db.execSQL("DELETE FROM outbox")
    }

    fun hasDirty(db: SQLiteDatabase): Boolean =
        db.rawQuery("SELECT 1 FROM outbox LIMIT 1", null).use { it.moveToFirst() }

    fun markAll(db: SQLiteDatabase, seeds: List<Outbox.Seed>) {
        for (seed in seeds) enqueue(db, seed.entity, seed.id, seed.operation)
    }
}

/** SQLite-реализация outbox для [cafe.as.taskas.data.server.ServerSyncSession]. */
class SqliteOutbox(private val database: TaskasDatabase) : Outbox.PendingOutbox {

    override fun snapshot(): Outbox.Snapshot = OutboxSql.snapshot(database.readableDatabase)

    override fun commit(snapshot: Outbox.Snapshot) {
        if (snapshot.isEmpty()) return
        database.transaction { db -> OutboxSql.commit(db, snapshot) }
    }

    override fun unmark(entity: String, id: String) {
        if (id.isEmpty()) return
        database.writableDatabase.execSQL(
            "DELETE FROM outbox WHERE entity = ? AND id = ?", arrayOf(entity, id)
        )
    }

    override fun hasDirty(): Boolean = OutboxSql.hasDirty(database.readableDatabase)

    fun mark(entity: String, id: String, operation: String = Outbox.OP_UPSERT) {
        database.transaction { db -> OutboxSql.enqueue(db, entity, id, operation) }
    }

    fun markAll(seeds: List<Outbox.Seed>) {
        database.transaction { db -> OutboxSql.markAll(db, seeds) }
    }

    fun clear() {
        database.transaction { db -> OutboxSql.clear(db) }
    }
}
