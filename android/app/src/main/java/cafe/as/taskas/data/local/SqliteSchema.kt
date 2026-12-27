package cafe.`as`.taskas.data.local

/**
 * Схема локальной БД `filesDir/taskas.db`.
 *
 * Только константы/SQL — без `android.database.sqlite`, чтобы схему можно было
 * проверять обычными JVM-тестами. Применяется в `TaskasDatabase` через
 * `createTaskasSchema`.
 *
 * Требования к схеме (совместимость с серверным `sync.php`):
 * - настройки — key/value;
 * - задачи/заметки/папки/файлы хранят надгробия (`deleted = 1`) и `rev`
 *   строки сервера, чтобы удаления переживали синхронизацию;
 * - текст заметки — отдельная таблица `note_texts` (как на сервере);
 * - `outbox` — постоянный набор локальных изменений с поколением.
 */
object SqliteSchema {

    const val VERSION = 2

    const val TABLE_SETTINGS = "settings"
    const val TABLE_TASKS = "tasks"
    const val TABLE_NOTES = "notes"
    const val TABLE_NOTE_TEXTS = "note_texts"
    const val TABLE_NOTE_FOLDERS = "note_folders"
    const val TABLE_FILES = "files"
    const val TABLE_SYNC_STATE = "sync_state"
    const val TABLE_OUTBOX = "outbox"

    val TABLES: List<String> = listOf(
        TABLE_SETTINGS,
        TABLE_TASKS,
        TABLE_NOTES,
        TABLE_NOTE_TEXTS,
        TABLE_NOTE_FOLDERS,
        TABLE_FILES,
        TABLE_SYNC_STATE,
        TABLE_OUTBOX
    )

    val INDEXES: List<String> = listOf(
        "idx_tasks_rev",
        "idx_notes_rev",
        "idx_note_folders_rev",
        "idx_files_rev",
        "idx_notes_folder",
        "idx_outbox_entity"
    )

    /** `CREATE TABLE`-выражения в порядке создания (без внешних ключей). */
    val CREATE_TABLES: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS settings (
            key   TEXT PRIMARY KEY,
            value TEXT NOT NULL
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS tasks (
            id         TEXT PRIMARY KEY,
            text       TEXT NOT NULL DEFAULT '',
            state      INTEGER NOT NULL DEFAULT 1,
            was_red    INTEGER NOT NULL DEFAULT 0,
            has_due    INTEGER NOT NULL DEFAULT 0,
            due_date   TEXT NULL DEFAULT NULL,
            priority   INTEGER NOT NULL DEFAULT -1,
            extra1     TEXT NOT NULL DEFAULT '',
            extra2     TEXT NOT NULL DEFAULT '',
            extra3     TEXT NOT NULL DEFAULT '',
            extra4     TEXT NOT NULL DEFAULT '',
            extra5     TEXT NOT NULL DEFAULT '',
            updated_at TEXT NOT NULL DEFAULT '',
            deleted    INTEGER NOT NULL DEFAULT 0,
            rev        INTEGER NOT NULL DEFAULT 0
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS notes (
            id         TEXT PRIMARY KEY,
            title      TEXT NOT NULL DEFAULT '',
            folder_id  TEXT NOT NULL DEFAULT '',
            updated_at TEXT NOT NULL DEFAULT '',
            deleted    INTEGER NOT NULL DEFAULT 0,
            rev        INTEGER NOT NULL DEFAULT 0
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS note_texts (
            note_id    TEXT PRIMARY KEY,
            content    TEXT NOT NULL DEFAULT '',
            updated_at TEXT NOT NULL DEFAULT '',
            rev        INTEGER NOT NULL DEFAULT 0,
            present    INTEGER NOT NULL DEFAULT 1
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS note_folders (
            id         TEXT PRIMARY KEY,
            parent_id  TEXT NOT NULL DEFAULT '',
            name       TEXT NOT NULL DEFAULT '',
            color      TEXT NOT NULL DEFAULT '4F8C75',
            updated_at TEXT NOT NULL DEFAULT '',
            deleted    INTEGER NOT NULL DEFAULT 0,
            rev        INTEGER NOT NULL DEFAULT 0
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS files (
            id         TEXT PRIMARY KEY,
            code       TEXT NOT NULL DEFAULT '',
            name       TEXT NOT NULL DEFAULT '',
            mime       TEXT NOT NULL DEFAULT 'application/octet-stream',
            size       INTEGER NOT NULL DEFAULT 0,
            sha256     TEXT NOT NULL DEFAULT '',
            local_path TEXT NOT NULL DEFAULT '',
            updated_at TEXT NOT NULL DEFAULT '',
            deleted    INTEGER NOT NULL DEFAULT 0,
            rev        INTEGER NOT NULL DEFAULT 0
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS sync_state (
            key   TEXT PRIMARY KEY,
            value TEXT NOT NULL DEFAULT ''
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS outbox (
            entity     TEXT NOT NULL,
            id         TEXT NOT NULL,
            generation INTEGER NOT NULL,
            operation  TEXT NOT NULL DEFAULT 'upsert',
            PRIMARY KEY (entity, id)
        )
        """
    )

    /** `CREATE INDEX`-выражения (ровно индексы из требований). */
    val CREATE_INDEXES: List<String> = listOf(
        "CREATE INDEX IF NOT EXISTS idx_tasks_rev ON tasks(rev)",
        "CREATE INDEX IF NOT EXISTS idx_notes_rev ON notes(rev)",
        "CREATE INDEX IF NOT EXISTS idx_note_folders_rev ON note_folders(rev)",
        "CREATE INDEX IF NOT EXISTS idx_files_rev ON files(rev)",
        "CREATE INDEX IF NOT EXISTS idx_notes_folder ON notes(folder_id)",
        "CREATE INDEX IF NOT EXISTS idx_outbox_entity ON outbox(entity)"
    )

    const val MIGRATE_V1_TO_V2 = "ALTER TABLE note_texts ADD COLUMN present INTEGER NOT NULL DEFAULT 1"

    enum class UpgradeStep { CREATE_SCHEMA, ADD_NOTE_TEXTS_PRESENT, NORMALIZE_LEGACY_TIMESTAMPS, SET_VERSION }

    fun upgradeSteps(fromVersion: Int, hasNoteTextsPresent: Boolean): List<UpgradeStep> {
        if (fromVersion == VERSION) return emptyList()
        val steps = ArrayList<UpgradeStep>()
        if (fromVersion == 0) {
            steps += UpgradeStep.CREATE_SCHEMA
        } else if (fromVersion < VERSION) {
            if (!hasNoteTextsPresent) steps += UpgradeStep.ADD_NOTE_TEXTS_PRESENT
            steps += UpgradeStep.NORMALIZE_LEGACY_TIMESTAMPS
        }
        steps += UpgradeStep.SET_VERSION
        return steps
    }
}
