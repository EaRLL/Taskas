package cafe.`as`.taskas.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import cafe.`as`.taskas.data.server.ServerTime
import java.time.ZoneId

/**
 * Локальная БД приложения: `filesDir/taskas.db`.
 *
 * Используется прямой [SQLiteDatabase] (без Room и без шифрования), поэтому
 * файл лежит именно в `filesDir`, а не в стандартном `databases/`. Схема
 * версионируется через `PRAGMA user_version` ([SqliteSchema.VERSION]).
 *
 * Режим — WAL, `synchronous=FULL`, включённые внешние ключи и `busy_timeout`;
 * все изменения сущностей идут в транзакциях вместе с outbox-пометкой.
 *
 * Singleton создаётся лениво, файл БД и схема — при первом обращении к
 * [writableDatabase]/[readableDatabase].
 */
class TaskasDatabase private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val dbFile: File = File(appContext.filesDir, DB_NAME)

    @Volatile
    private var opened: SQLiteDatabase? = null

    val writableDatabase: SQLiteDatabase
        get() = open()

    val readableDatabase: SQLiteDatabase
        get() = open()

    private fun open(): SQLiteDatabase {
        opened?.let { if (it.isOpen) return it }
        synchronized(this) {
            opened?.let { if (it.isOpen) return it }
            val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            configure(db)
            upgradeSchema(db)
            opened = db
            return db
        }
    }

    private fun configure(db: SQLiteDatabase) {
        runCatching { db.enableWriteAheadLogging() }
        db.setForeignKeyConstraintsEnabled(true)
        // PRAGMA-настройки применяются к открытому соединению.
        db.rawQuery("PRAGMA foreign_keys=ON", null).use { it.moveToFirst() }
        db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        db.rawQuery("PRAGMA synchronous=FULL", null).use { it.moveToFirst() }
        db.rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() }
    }

    private fun upgradeSchema(db: SQLiteDatabase) {
        val version = db.version
        if (version == SqliteSchema.VERSION) return
        // Создание/обновление схемы, добавление note_texts.present, нормализация
        // меток и user_version — одной транзакцией: после сбоя БД остаётся в
        // согласованном состоянии, а повторный запуск безопасен за счёт hasColumn.
        db.beginTransaction()
        try {
            val hasPresent = version in 1 until SqliteSchema.VERSION &&
                hasColumn(db, "note_texts", "present")
            for (step in SqliteSchema.upgradeSteps(version, hasPresent)) {
                when (step) {
                    SqliteSchema.UpgradeStep.CREATE_SCHEMA -> createTaskasSchema(db)
                    SqliteSchema.UpgradeStep.ADD_NOTE_TEXTS_PRESENT ->
                        db.execSQL(SqliteSchema.MIGRATE_V1_TO_V2)
                    SqliteSchema.UpgradeStep.NORMALIZE_LEGACY_TIMESTAMPS ->
                        normalizeLegacyTimestamps(db)
                    SqliteSchema.UpgradeStep.SET_VERSION ->
                        db.version = SqliteSchema.VERSION
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == column) return true
            }
            false
        }

    private fun normalizeLegacyTimestamps(db: SQLiteDatabase) {
        val zone = ZoneId.systemDefault()
        val tables = listOf("tasks", "notes", "note_texts", "note_folders", "files")
        for (table in tables) {
            // Сначала дочитываем курсор в список, и только потом обновляем ту же
            // таблицу: SQLite не гарантирует порядок обхода при изменении
            // таблицы во время открытого SELECT.
            val updates = ArrayList<Pair<Long, String>>()
            db.rawQuery("SELECT rowid, updated_at FROM $table", null).use { c ->
                while (c.moveToNext()) {
                    val old = c.getString(1).orEmpty()
                    val utc = ServerTime.legacyLocalToUtc(old, zone)?.let {
                        ServerTime.serverToClient(it, ZoneId.of("UTC"))
                    } ?: old
                    if (utc != old) updates += c.getLong(0) to utc
                }
            }
            for ((rowid, utc) in updates) {
                db.execSQL("UPDATE $table SET updated_at = ? WHERE rowid = ?", arrayOf(utc, rowid))
            }
        }
    }

    /** Атомарная транзакция: блок выполняется, коммит — только без исключения. */
    fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    fun close() {
        synchronized(this) {
            runCatching { opened?.close() }
            opened = null
        }
    }

    companion object {
        const val DB_NAME = "taskas.db"

        @Volatile
        private var instance: TaskasDatabase? = null

        /** Вернуть singleton БД, создав его при первом обращении. */
        fun get(context: Context): TaskasDatabase {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val db = TaskasDatabase(context.applicationContext)
                instance = db
                return db
            }
        }
    }
}

/** Создать все таблицы и индексы. */
internal fun createTaskasSchema(db: SQLiteDatabase) {
    for (sql in SqliteSchema.CREATE_TABLES) db.execSQL(sql)
    for (sql in SqliteSchema.CREATE_INDEXES) db.execSQL(sql)
}
