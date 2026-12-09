package cafe.`as`.taskas.ai

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.Executors

/**
 * SQLite-банк шаблонов.
 *
 * В таблице лежат только шаблоны слотов, не конкретные фразы пользователя.
 * `hits`/`confidence` — место для будущего обучения по подтверждениям, но
 * даже без него банк даёт офлайн-покрытие основных команд.
 */
class CommandBankDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE templates (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                code TEXT NOT NULL UNIQUE,
                name TEXT NOT NULL,
                intent TEXT NOT NULL,
                pattern TEXT NOT NULL,
                action_mode TEXT,
                priority INTEGER NOT NULL DEFAULT 100,
                enabled INTEGER NOT NULL DEFAULT 1,
                builtin INTEGER NOT NULL DEFAULT 1,
                hits INTEGER NOT NULL DEFAULT 0,
                confidence REAL NOT NULL DEFAULT 1.0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        seed(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 4) {
            // Новые встроенные шаблоны добавляем, не трогая статистику.
            seed(db)
        }
    }

    private fun seed(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        for (template in CommandTemplates.builtIn) {
            val values = android.content.ContentValues().apply {
                put("code", template.code)
                put("name", template.name)
                put("intent", template.intent.name)
                put("pattern", template.pattern)
                put("action_mode", template.actionMode)
                put("priority", template.priority)
                put("enabled", 1)
                put("builtin", 1)
                put("created_at", now)
                put("updated_at", now)
            }
            db.insertWithOnConflict("templates", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    fun templates(): List<CommandTemplate> {
        val result = ArrayList<CommandTemplate>()
        readableDatabase.query(
            "templates",
            arrayOf("code", "name", "intent", "pattern", "action_mode", "priority", "builtin"),
            "enabled = 1",
            null,
            null,
            null,
            "priority DESC, length(pattern) DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val intent = runCatching {
                    CommandBankIntent.valueOf(cursor.getString(2))
                }.getOrNull() ?: continue
                result += CommandTemplate(
                    code = cursor.getString(0),
                    name = cursor.getString(1),
                    intent = intent,
                    pattern = cursor.getString(3),
                    actionMode = cursor.getString(4),
                    priority = cursor.getInt(5),
                    learned = cursor.getInt(6) == 0
                )
            }
        }
        return result
    }

    fun recordHit(code: String) {
        val db = writableDatabase
        db.execSQL(
            "UPDATE templates SET hits = hits + 1, updated_at = ? WHERE code = ?",
            arrayOf(System.currentTimeMillis(), code)
        )
    }

    /**
     * Сохраняет шаблон, выученный из подтверждённой команды. Полная фраза
     * не сохраняется — только оболочка со слотами.
     */
    fun insertLearned(template: CommandTemplate): Boolean {
        val db = writableDatabase
        val exists = db.rawQuery(
            "SELECT 1 FROM templates WHERE pattern = ? AND intent = ? LIMIT 1",
            arrayOf(template.pattern, template.intent.name)
        ).use { it.moveToFirst() }
        if (exists) return false
        val now = System.currentTimeMillis()
        val values = android.content.ContentValues().apply {
            put("code", template.code)
            put("name", template.name)
            put("intent", template.intent.name)
            put("pattern", template.pattern)
            put("action_mode", template.actionMode)
            put("priority", template.priority)
            put("enabled", 1)
            put("builtin", 0)
            put("hits", 0)
            put("confidence", 1.0)
            put("created_at", now)
            put("updated_at", now)
        }
        return db.insertWithOnConflict(
            "templates", null, values, SQLiteDatabase.CONFLICT_IGNORE
        ) != -1L
    }

    companion object {
        private const val DB_NAME = "command_bank.db"
        private const val DB_VERSION = 4
    }
}

object CommandBank {

    private val hitExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var cachedTemplates: List<CommandTemplate>? = null

    @Volatile
    private var database: CommandBankDatabase? = null

    private fun db(context: Context): CommandBankDatabase {
        database?.let { return it }
        synchronized(this) {
            database?.let { return it }
            return CommandBankDatabase(context.applicationContext).also { database = it }
        }
    }

    fun templates(context: Context): List<CommandTemplate> {
        cachedTemplates?.let { return it }
        val loaded = try {
            db(context).templates()
        } catch (e: Exception) {
            emptyList()
        }.ifEmpty { CommandTemplates.builtIn }
        cachedTemplates = loaded
        return loaded
    }

    fun match(
        context: Context,
        text: String,
        today: java.time.LocalDate,
        now: java.time.LocalTime
    ): Pair<VoiceIntent, CommandTemplate>? {
        val templates = templates(context)
        val match = CommandTemplateMatcher.match(text, templates) ?: return null
        val intent = CommandBankParser.parse(text, listOf(match.template), today, now)
            ?: return null
        hitExecutor.execute {
            runCatching { db(context).recordHit(match.template.code) }
        }
        return intent to match.template
    }

    fun refresh() {
        cachedTemplates = null
    }

    /**
     * Учит банк новой оболочке команды. Вызывается только после того,
     * как пользователь подтвердил создание задачи или выполнился поиск,
     * который банк не смог разобрать сам.
     */
    fun learn(context: Context, raw: String, intent: VoiceIntent): CommandTemplate? {
        val template = CommandTemplateLearner.learn(raw, intent) ?: return null
        android.util.Log.d(
            "TaskasVoice",
            "learned template: ${template.pattern}"
        )
        hitExecutor.execute {
            runCatching {
                if (db(context).insertLearned(template)) {
                    cachedTemplates = null
                }
            }
        }
        return template
    }
}
