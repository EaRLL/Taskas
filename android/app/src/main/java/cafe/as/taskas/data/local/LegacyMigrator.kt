package cafe.`as`.taskas.data.local

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import cafe.`as`.taskas.util.DateUtils
import java.io.File

/**
 * Состояние миграции для UI/диагностики.
 *
 * Если миграция не удалась, JSON-файлы остаются на месте, а сообщение
 * показывается один раз в `MainActivity` и всегда пишется в logcat.
 */
object MigrationState {
    @Volatile
    var message: String? = null
        private set

    @Volatile
    var completed: Boolean = false
        private set

    internal fun success(text: String) {
        completed = true
        message = text
    }

    internal fun failure(text: String) {
        completed = false
        message = text
    }

    /** Забрать сообщение (повторно не показывается). */
    fun consume(): String? {
        val value = message
        message = null
        return value
    }
}

/**
 * Одноразовая миграция legacy JSON → SQLite.
 *
 * Порядок:
 * 1. если `taskas.db` уже есть — ничего не делаем;
 * 2. читаем `tasks_local.json`, `notes_local.json`, `settings.json`
 *    (в корне или `config/`) и `server_dirty` из SharedPreferences;
 * 3. разбираем и строим план ([LegacyJson]); при ошибке JSON остаётся,
 *    пишется лог/сообщение;
 * 4. копируем исходники в `filesDir/backup/legacy-<время>/`;
 * 5. импортируем во временную БД одной транзакцией и сверяем количество;
 * 6. переименовываем временную БД в `taskas.db` (только после успеха);
 * 7. удаляем исходные JSON, чистим `server_dirty` и кэш внешнего облака
 *    (с бэкапом).
 */
object LegacyMigrator {

    private const val TAG = "LegacyMigrator"
    private const val TEMP_DB = "taskas.db.migrating"
    private const val DIRTY_PREFS = "server_dirty"

    @Volatile
    private var attempted = false

    fun ensure(context: Context) {
        if (attempted) return
        synchronized(this) {
            if (attempted) return
            try {
                migrate(context.applicationContext)
            } catch (e: Exception) {
                val text = "Миграция JSON→SQLite не удалась: ${e.message ?: e.javaClass.simpleName}. " +
                    "Старые JSON оставлены на месте."
                Log.e(TAG, text, e)
                MigrationState.failure(text)
                runCatching { writeErrorMarker(context, text) }
            } finally {
                attempted = true
            }
        }
    }

    // ------------------------------------------------------------------

    private fun migrate(context: Context) {
        val dbFile = File(context.filesDir, TaskasDatabase.DB_NAME)

        val root = context.filesDir
        val tasksFile = File(root, "tasks_local.json")
        val notesFile = File(root, "notes_local.json")
        val settingsCandidates = listOf(
            File(File(root, "config"), "settings.json"),
            File(root, "settings.json")
        ).filter { it.exists() }
        val dirtyPrefs = context.getSharedPreferences(DIRTY_PREFS, Context.MODE_PRIVATE)
        val dirtyTasks = dirtyPrefs.getStringSet("tasks", emptySet()).orEmpty()
        val dirtyNotes = dirtyPrefs.getStringSet("notes", emptySet()).orEmpty()

        val hasLegacySources = tasksFile.exists() || notesFile.exists() ||
            settingsCandidates.isNotEmpty() || dirtyTasks.isNotEmpty() || dirtyNotes.isNotEmpty()

        // Уже существующая БД: миграция нужна только если предыдущая попытка
        // упала и БД осталась пустой (JSON при этом сохранён).
        val existingDb = dbFile.exists()
        if (existingDb) {
            if (!hasLegacySources) {
                Log.i(TAG, "taskas.db уже существует — миграция не нужна")
                return
            }
            if (!isDatabaseEmpty(dbFile)) {
                Log.i(TAG, "taskas.db уже содержит данные — повторная миграция не нужна")
                return
            }
            Log.w(TAG, "taskas.db пуста, а legacy-JSON есть — повторяем миграцию")
        } else if (!hasLegacySources) {
            Log.i(TAG, "legacy-данных нет — создаём пустую SQLite-схему")
            return
        }

        val sources = LegacyJson.Sources(
            tasksJson = readOrNull(tasksFile),
            notesJson = readOrNull(notesFile),
            settingsJson = settingsCandidates.firstOrNull()?.let { readOrNull(it) },
            dirtyTaskIds = dirtyTasks,
            dirtyNoteIds = dirtyNotes
        )
        val parsed = LegacyJson.parse(sources)
        if (parsed.error != null) {
            val text = "Миграция отменена: ${parsed.error}. JSON-файлы не тронуты."
            Log.e(TAG, text)
            MigrationState.failure(text)
            writeErrorMarker(context, text)
            return
        }
        val snapshot = parsed.snapshot
            ?: throw IllegalStateException("пустой снимок миграции")
        val plan = LegacyJson.plan(snapshot)
        for (warning in parsed.warnings + plan.warnings) Log.w(TAG, warning)

        val backupDir = backup(context, listOfNotNull(
            tasksFile.takeIf { it.exists() }?.let { it to "tasks_local.json" },
            notesFile.takeIf { it.exists() }?.let { it to "notes_local.json" }
        ) + settingsCandidates.map { file ->
            file to if (file.parentFile?.name == "config") "config/settings.json" else "settings.json"
        })

        if (existingDb) {
            importIntoExistingDatabase(dbFile, plan)
            verifyFinalDatabase(dbFile, plan)
        } else {
            importToTempDatabase(context, plan)
            promoteTempDatabase(context, dbFile)
            verifyFinalDatabase(dbFile, plan)
        }

        writeReport(backupDir, plan, parsed.warnings)
        cleanupAfterSuccess(context, tasksFile, notesFile, settingsCandidates, dirtyPrefs, plan)

        val summary = "Миграция JSON→SQLite завершена: задач ${plan.expectedTasks}, " +
            "заметок ${plan.expectedNotes}, надгробий ${plan.expectedTaskTombstones + plan.expectedNoteTombstones}"
        Log.i(TAG, summary)
        MigrationState.success(summary)
    }

    /** БД есть, но в ней нет пользовательских данных (прошлая миграция упала). */
    private fun isDatabaseEmpty(dbFile: File): Boolean {
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            val hasSchema = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'tasks' LIMIT 1",
                null
            ).use { it.moveToFirst() }
            if (!hasSchema) return true
            val tasks = count(db, "SELECT COUNT(*) FROM tasks")
            val notes = count(db, "SELECT COUNT(*) FROM notes")
            val texts = count(db, "SELECT COUNT(*) FROM note_texts")
            val folders = count(db, "SELECT COUNT(*) FROM note_folders")
            val files = count(db, "SELECT COUNT(*) FROM files")
            val outbox = count(db, "SELECT COUNT(*) FROM outbox")
            tasks == 0 && notes == 0 && texts == 0 && folders == 0 && files == 0 && outbox == 0
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось проверить существующую БД на пустоту", e)
            false
        } finally {
            runCatching { db?.close() }
        }
    }

    // ------------------------------------------------------------------
    // Чтение/бэкап
    // ------------------------------------------------------------------

    private fun readOrNull(file: File): String? = try {
        if (!file.exists()) null else file.readText(Charsets.UTF_8)
    } catch (e: Exception) {
        throw IllegalStateException("не удалось прочитать ${file.name}: ${e.message}", e)
    }

    private fun backup(context: Context, sources: List<Pair<File, String>>): File {
        val stamp = DateUtils.nowTimestamp() + "_" + System.currentTimeMillis()
        val dir = File(File(context.filesDir, "backup"), "legacy-$stamp")
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("не удалось создать каталог бэкапа ${dir.path}")
        }
        for ((source, relative) in sources) {
            val target = File(dir, relative)
            target.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IllegalStateException("не удалось создать ${parent.path}")
                }
            }
            source.copyTo(target, overwrite = true)
            if (target.length() != source.length()) {
                throw IllegalStateException("бэкап ${source.name} неполный (${target.length()} из ${source.length()} байт)")
            }
        }
        return dir
    }

    private fun writeErrorMarker(context: Context, message: String) {
        val dir = File(context.filesDir, "backup")
        if (!dir.exists()) dir.mkdirs()
        File(dir, "migration-error.txt").writeText(
            "${DateUtils.nowTimestamp()}\n$message\n", Charsets.UTF_8
        )
    }

    // ------------------------------------------------------------------
    // Импорт
    // ------------------------------------------------------------------

    private fun importToTempDatabase(context: Context, plan: LegacyJson.MigrationPlan) {
        val tempFile = File(context.filesDir, TEMP_DB)
        deleteDatabaseFiles(tempFile)

        val db = openMigrationDatabase(tempFile)
        try {
            db.beginTransaction()
            try {
                SettingsDao(db).replaceAll(plan.settings)
                TaskDao(db).save(plan.tasks, plan.taskTombstones, "", enqueue = false)
                NoteDao(db).save(plan.notes, plan.noteTombstones, "", enqueue = false)
                OutboxSql.markAll(db, plan.outboxSeeds.map {
                    Outbox.Seed(it.entity, it.id, it.operation)
                })

                val sync = SyncStateDao(db)
                if (plan.baseRev > 0L) sync.put(SyncStateStore.KEY_BASE_REV, plan.baseRev.toString())
                if (plan.initialFullPushQueued) {
                    sync.put(SyncStateStore.KEY_INITIAL_PUSH_QUEUED, "1")
                }
                sync.put(
                    SyncStateStore.KEY_MIGRATION_STATUS,
                    "completed ${DateUtils.nowTimestamp()}"
                )

                verifyCounts(db, plan)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            runCatching { db.close() }
        }
    }

    /** Временная БД миграции: journal mode DELETE, чтобы после close не было -wal. */
    private fun openMigrationDatabase(file: File): SQLiteDatabase {
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA journal_mode=DELETE", null).use { it.moveToFirst() }
        if (db.version == 0) {
            createTaskasSchema(db)
            db.version = SqliteSchema.VERSION
        }
        return db
    }

    /**
     * Повторная миграция в уже существующую, но пустую БД (первая попытка
     * упала после создания файла). Всё — одной транзакцией.
     */
    private fun importIntoExistingDatabase(dbFile: File, plan: LegacyJson.MigrationPlan) {
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
            createTaskasSchema(db)
            db.beginTransaction()
            try {
                SettingsDao(db).replaceAll(plan.settings)
                TaskDao(db).save(plan.tasks, plan.taskTombstones, "", enqueue = false)
                NoteDao(db).save(plan.notes, plan.noteTombstones, "", enqueue = false)
                OutboxSql.markAll(db, plan.outboxSeeds.map {
                    Outbox.Seed(it.entity, it.id, it.operation)
                })
                val sync = SyncStateDao(db)
                if (plan.baseRev > 0L) sync.put(SyncStateStore.KEY_BASE_REV, plan.baseRev.toString())
                if (plan.initialFullPushQueued) {
                    sync.put(SyncStateStore.KEY_INITIAL_PUSH_QUEUED, "1")
                }
                sync.put(
                    SyncStateStore.KEY_MIGRATION_STATUS,
                    "completed ${DateUtils.nowTimestamp()}"
                )
                verifyCounts(db, plan)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun verifyCounts(db: SQLiteDatabase, plan: LegacyJson.MigrationPlan) {        val tasks = count(db, "SELECT COUNT(*) FROM tasks WHERE deleted = 0")
        val taskTombs = count(db, "SELECT COUNT(*) FROM tasks WHERE deleted <> 0")
        val notes = count(db, "SELECT COUNT(*) FROM notes WHERE deleted = 0")
        val noteTombs = count(db, "SELECT COUNT(*) FROM notes WHERE deleted <> 0")
        val texts = count(db, "SELECT COUNT(*) FROM note_texts")
        val outbox = count(db, "SELECT COUNT(*) FROM outbox")
        val settings = count(db, "SELECT COUNT(*) FROM settings")
        if (tasks != plan.expectedTasks) {
            throw IllegalStateException("задач в БД $tasks, ожидалось ${plan.expectedTasks}")
        }
        if (taskTombs != plan.expectedTaskTombstones) {
            throw IllegalStateException("надгробий задач $taskTombs, ожидалось ${plan.expectedTaskTombstones}")
        }
        if (notes != plan.expectedNotes) {
            throw IllegalStateException("заметок в БД $notes, ожидалось ${plan.expectedNotes}")
        }
        if (noteTombs != plan.expectedNoteTombstones) {
            throw IllegalStateException("надгробий заметок $noteTombs, ожидалось ${plan.expectedNoteTombstones}")
        }
        if (texts != plan.expectedNoteTexts) {
            throw IllegalStateException("текстов заметок $texts, ожидалось ${plan.expectedNoteTexts}")
        }
        if (outbox != plan.expectedOutbox) {
            throw IllegalStateException("outbox $outbox, ожидалось ${plan.expectedOutbox}")
        }
        if (settings != plan.settings.size) {
            throw IllegalStateException("настроек $settings, ожидалось ${plan.settings.size}")
        }
    }

    private fun count(db: SQLiteDatabase, sql: String): Int =
        db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun promoteTempDatabase(context: Context, dbFile: File) {
        val tempFile = File(context.filesDir, TEMP_DB)
        if (!tempFile.exists()) throw IllegalStateException("временная БД не создана")
        dbFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        if (dbFile.exists()) throw IllegalStateException("taskas.db появился во время миграции")
        if (!tempFile.renameTo(dbFile)) {
            tempFile.copyTo(dbFile, overwrite = true)
            if (dbFile.length() != tempFile.length()) {
                throw IllegalStateException("не удалось перенести временную БД в taskas.db")
            }
            tempFile.delete()
        }
        deleteSidecar(File(tempFile.path + "-journal"))
        deleteSidecar(File(tempFile.path + "-wal"))
        deleteSidecar(File(tempFile.path + "-shm"))
    }

    private fun verifyFinalDatabase(dbFile: File, plan: LegacyJson.MigrationPlan) {
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            val tasks = count(db, "SELECT COUNT(*) FROM tasks WHERE deleted = 0")
            val notes = count(db, "SELECT COUNT(*) FROM notes WHERE deleted = 0")
            if (tasks != plan.expectedTasks || notes != plan.expectedNotes) {
                throw IllegalStateException(
                    "после переключения: задач $tasks/${plan.expectedTasks}, " +
                        "заметок $notes/${plan.expectedNotes}"
                )
            }
        } catch (e: Exception) {
            // Битый/неполный файл не оставляем: JSON цел, миграция повторится
            // при следующем запуске процесса.
            runCatching { db?.close() }
            db = null
            deleteDatabaseFiles(dbFile)
            throw e
        } finally {
            runCatching { db?.close() }
        }
    }

    // ------------------------------------------------------------------
    // Очистка
    // ------------------------------------------------------------------

    private fun cleanupAfterSuccess(
        context: Context,
        tasksFile: File,
        notesFile: File,
        settingsCandidates: List<File>,
        dirtyPrefs: SharedPreferences,
        plan: LegacyJson.MigrationPlan
    ) {
        if (plan.deleteLegacyJson) {
            deleteQuietly(tasksFile)
            deleteQuietly(notesFile)
            for (file in settingsCandidates) deleteQuietly(file)
            // Пустой config/ после удаления settings.json не нужен.
            runCatching {
                val config = File(context.filesDir, "config")
                if (config.isDirectory && config.listFiles().isNullOrEmpty()) config.delete()
            }
        } else {
            Log.w(TAG, "JSON старой версии оставлен на диске (бэкап создан)")
        }

        // server_dirty переехал в таблицу outbox.
        runCatching { dirtyPrefs.edit().clear().commit() }
    }

    private fun writeReport(
        dir: File,
        plan: LegacyJson.MigrationPlan,
        parseWarnings: List<String>
    ) {
        runCatching {
            val text = buildString {
                appendLine("Taskas: миграция JSON → SQLite")
                appendLine("Время: ${DateUtils.nowTimestamp()}")
                appendLine("Задач: ${plan.expectedTasks}")
                appendLine("Надгробий задач: ${plan.expectedTaskTombstones}")
                appendLine("Заметок: ${plan.expectedNotes}")
                appendLine("Надгробий заметок: ${plan.expectedNoteTombstones}")
                appendLine("Outbox: ${plan.expectedOutbox}")
                appendLine("base_rev: ${plan.baseRev}")
                appendLine("Полный push при первом синке: ${plan.initialFullPushQueued}")
                for (warning in parseWarnings + plan.warnings) appendLine("Внимание: $warning")
            }
            File(dir, "migration-report.txt").writeText(text, Charsets.UTF_8)
        }
    }

    // ------------------------------------------------------------------
    // Мелочи
    // ------------------------------------------------------------------

    private fun deleteQuietly(file: File) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Не удалось удалить ${file.path} (оставлен)")
        }
    }

    private fun deleteSidecar(file: File) {
        if (file.exists()) file.delete()
    }

    private fun deleteDatabaseFiles(file: File) {
        deleteQuietly(file)
        deleteSidecar(File(file.path + "-journal"))
        deleteSidecar(File(file.path + "-wal"))
        deleteSidecar(File(file.path + "-shm"))
    }
}
