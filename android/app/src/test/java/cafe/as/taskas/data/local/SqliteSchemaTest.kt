package cafe.`as`.taskas.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Схема SQLite: имена таблиц/колонок и обязательные индексы из требований. */
class SqliteSchemaTest {

    private val createSql = SqliteSchema.CREATE_TABLES.joinToString("\n")
        .replace(Regex("\\s+"), " ")
        .lowercase()
    private val indexSql = SqliteSchema.CREATE_INDEXES.joinToString("\n")
        .replace(Regex("\\s+"), " ")
        .lowercase()

    @Test
    fun `all required tables exist`() {
        assertEquals(8, SqliteSchema.TABLES.size)
        for (table in SqliteSchema.TABLES) {
            assertTrue(
                "в схеме нет таблицы $table",
                createSql.contains("create table if not exists $table")
            )
        }
        assertEquals(
            setOf(
                "settings", "tasks", "notes", "note_texts", "note_folders",
                "files", "sync_state", "outbox"
            ),
            SqliteSchema.TABLES.toSet()
        )
    }

    @Test
    fun `tasks table has server-compatible columns`() {
        val required = listOf(
            "id", "text", "state", "was_red", "has_due", "due_date", "priority",
            "extra1", "extra2", "extra3", "extra4", "extra5", "updated_at",
            "deleted", "rev"
        )
        for (column in required) {
            assertTrue("tasks.$column отсутствует", createSql.contains("$column "))
        }
        assertTrue("due_date должен допускать NULL", createSql.contains("due_date text null"))
    }

    @Test
    fun `notes folders texts and files columns exist`() {
        for (column in listOf("folder_id", "title", "updated_at", "deleted", "rev")) {
            assertTrue("notes.$column отсутствует", createSql.contains("$column "))
        }
        for (column in listOf("note_id", "content")) {
            assertTrue("note_texts.$column отсутствует", createSql.contains("$column "))
        }
        for (column in listOf("parent_id", "name", "color")) {
            assertTrue("note_folders.$column отсутствует", createSql.contains("$column "))
        }
        for (column in listOf("code", "mime", "size", "sha256", "local_path")) {
            assertTrue("files.$column отсутствует", createSql.contains("$column "))
        }
        assertTrue("settings.key", createSql.contains("key text primary key"))
        assertTrue("outbox primary key", createSql.contains("primary key (entity, id)"))
    }

    @Test
    fun `required indexes exist`() {
        for (index in SqliteSchema.INDEXES) {
            assertTrue("индекс $index отсутствует", indexSql.contains("index if not exists $index"))
        }
        assertTrue(indexSql.contains("on tasks(rev)"))
        assertTrue(indexSql.contains("on notes(rev)"))
        assertTrue(indexSql.contains("on note_folders(rev)"))
        assertTrue(indexSql.contains("on files(rev)"))
        assertTrue(indexSql.contains("on notes(folder_id)"))
        assertTrue(indexSql.contains("on outbox(entity)"))
    }

    @Test
    fun `v1 to v2 upgrade plan is ordered and retry safe`() {
        val add = SqliteSchema.UpgradeStep.ADD_NOTE_TEXTS_PRESENT
        val norm = SqliteSchema.UpgradeStep.NORMALIZE_LEGACY_TIMESTAMPS
        val set = SqliteSchema.UpgradeStep.SET_VERSION
        val create = SqliteSchema.UpgradeStep.CREATE_SCHEMA

        // Первый запуск v1→v2: добавить колонку, нормализовать метки, выставить версию.
        assertEquals(listOf(add, norm, set), SqliteSchema.upgradeSteps(1, hasNoteTextsPresent = false))
        // Повторный запуск после прерванного обновления (колонка уже есть): без повторного ALTER.
        assertEquals(listOf(norm, set), SqliteSchema.upgradeSteps(1, hasNoteTextsPresent = true))
        // Новая БД: только создать схему (present уже в CREATE TABLE) и выставить версию.
        assertEquals(listOf(create, set), SqliteSchema.upgradeSteps(0, hasNoteTextsPresent = false))
        // Актуальная версия: план пуст.
        assertTrue(
            SqliteSchema.upgradeSteps(SqliteSchema.VERSION, hasNoteTextsPresent = true).isEmpty()
        )
        // Версия новее (откат сборки): только выставить текущую версию.
        assertEquals(
            listOf(set),
            SqliteSchema.upgradeSteps(SqliteSchema.VERSION + 1, hasNoteTextsPresent = true)
        )
        // Колонка present есть и в CREATE TABLE для новых БД, и в MIGRATE для v1.
        assertTrue(createSql.contains("present integer not null default 1"))
        assertTrue(SqliteSchema.MIGRATE_V1_TO_V2.contains("ALTER TABLE note_texts ADD COLUMN present"))
    }

    @Test
    fun `schema has no room or external cloud leftovers`() {
        assertFalse(createSql.contains("room"))
        assertFalse(createSql.contains("google"))
        assertFalse(createSql.contains("drive"))
        assertFalse(createSql.contains("sqlcipher"))
    }
}
