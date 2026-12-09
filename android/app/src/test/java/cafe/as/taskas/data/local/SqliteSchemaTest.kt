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
    fun `schema has no room or external cloud leftovers`() {
        assertFalse(createSql.contains("room"))
        assertFalse(createSql.contains("google"))
        assertFalse(createSql.contains("drive"))
        assertFalse(createSql.contains("sqlcipher"))
    }
}
