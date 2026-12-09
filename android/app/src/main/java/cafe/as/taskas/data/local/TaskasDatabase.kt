package cafe.`as`.taskas.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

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
 * Перед первым открытием вызывается [LegacyMigrator]: если БД ещё нет, а
 * рядом лежат `tasks_local.json`/`notes_local.json`/`settings.json`, данные
 * импортируются одной транзакцией. Только после успешной проверки количества
 * создаётся `taskas.db`.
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
        if (version == 0) {
            createTaskasSchema(db)
            db.version = SqliteSchema.VERSION
        } else if (version < SqliteSchema.VERSION) {
            // Версия 1 — первая SQLite-схема. Будущие апгрейды добавляются здесь.
            createTaskasSchema(db)
            db.version = SqliteSchema.VERSION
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

        @Volatile
        private var ready = false

        /**
         * Гарантировать миграцию legacy-JSON и вернуть singleton БД.
         * Вызывается из stores; в обычном процессе миграция уже выполнена
         * в `TaskasApp.onCreate`.
         */
        fun get(context: Context): TaskasDatabase {
            ensureReady(context)
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val db = TaskasDatabase(context.applicationContext)
                instance = db
                return db
            }
        }

        fun ensureReady(context: Context) {
            if (ready) return
            synchronized(this) {
                if (ready) return
                LegacyMigrator.ensure(context.applicationContext)
                ready = true
            }
        }

        /** Только для тестов/инструментальных сценариев. */
        internal fun resetForTests() {
            synchronized(this) {
                instance?.close()
                instance = null
                ready = false
            }
        }
    }
}

/** Создать все таблицы и индексы (используется и временной БД миграции). */
internal fun createTaskasSchema(db: SQLiteDatabase) {
    for (sql in SqliteSchema.CREATE_TABLES) db.execSQL(sql)
    for (sql in SqliteSchema.CREATE_INDEXES) db.execSQL(sql)
}
