package cafe.`as`.taskas.data.local

import cafe.`as`.taskas.data.model.AppSettings
import cafe.`as`.taskas.data.model.Note
import cafe.`as`.taskas.data.model.NotesFile
import cafe.`as`.taskas.data.model.ServerSettings
import cafe.`as`.taskas.data.model.Task
import cafe.`as`.taskas.data.model.TasksFile
import cafe.`as`.taskas.data.model.Tombstone
import cafe.`as`.taskas.data.model.Tombstones
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Чистая (без Android) часть миграции JSON → SQLite.
 *
 * Читает ровно те файлы, которые писал прежний Android-клиент:
 * `tasks_local.json`, `notes_local.json`, `settings.json` (в корне `filesDir`
 * или в `config/`), и недоверенный набор `server_dirty` из SharedPreferences
 * (передаётся вызывающим). Затем строит [MigrationPlan] — что и как записать
 * в `taskas.db` одной транзакцией.
 *
 * Ошибки не «заминаются»: при повреждённом или будущем формате
 * [parse] возвращает [LegacyParseResult.error], вызывающий оставляет JSON
 * на месте и логирует ошибку.
 */
object LegacyJson {

    private val settingsGson: Gson = GsonBuilder().create()

    /** Исходные данные для миграции; отсутствующий файл — `null`. */
    data class Sources(
        val tasksJson: String? = null,
        val notesJson: String? = null,
        val settingsJson: String? = null,
        val dirtyTaskIds: Set<String> = emptySet(),
        val dirtyNoteIds: Set<String> = emptySet()
    )

    /** Разобранный снимок legacy-данных. */
    data class Snapshot(
        val tasks: List<Task> = emptyList(),
        val taskTombstones: List<Tombstone> = emptyList(),
        val notes: List<Note> = emptyList(),
        val noteTombstones: List<Tombstone> = emptyList(),
        val settings: AppSettings = AppSettings(),
        val settingsPresent: Boolean = false,
        val baseRev: Long = 0L,
        val dirtyTaskIds: Set<String> = emptySet(),
        val dirtyNoteIds: Set<String> = emptySet(),
        val tasksVersion: Int? = null,
        val notesVersion: Int? = null
    )

    data class ParseResult(
        val snapshot: Snapshot? = null,
        val error: String? = null,
        val warnings: List<String> = emptyList()
    )

    /** Строка outbox, подготовленная миграцией (поколение назначит SQLite). */
    data class OutboxSeed(val entity: String, val id: String, val operation: String)

    /**
     * План импорта. [expected*] используются для проверки количества строк
     * внутри транзакции: не сошлось — rollback, JSON остаётся на месте.
     */
    data class MigrationPlan(
        val tasks: List<Task>,
        val taskTombstones: List<Tombstone>,
        val notes: List<Note>,
        val noteTombstones: List<Tombstone>,
        val settings: Map<String, String>,
        val baseRev: Long,
        val outboxSeeds: List<OutboxSeed>,
        val initialFullPushQueued: Boolean,
        val deleteLegacyJson: Boolean,
        val warnings: List<String>
    ) {
        val expectedTasks: Int get() = tasks.size
        val expectedTaskTombstones: Int get() = taskTombstones.size
        val expectedNotes: Int get() = notes.size
        val expectedNoteTexts: Int get() = notes.size
        val expectedNoteTombstones: Int get() = noteTombstones.size
        val expectedOutbox: Int get() = outboxSeeds.size
    }

    // ------------------------------------------------------------------
    // Разбор
    // ------------------------------------------------------------------

    fun parse(sources: Sources): ParseResult {
        val warnings = ArrayList<String>()

        val tasksFile = try {
            readTasks(sources.tasksJson, warnings)
        } catch (e: Exception) {
            return ParseResult(error = "Не удалось разобрать tasks_local.json: ${e.message}")
        }
        val notesFile = try {
            readNotes(sources.notesJson, warnings)
        } catch (e: Exception) {
            return ParseResult(error = "Не удалось разобрать notes_local.json: ${e.message}")
        }
        if (tasksFile != null && tasksFile.version > TasksFile.CURRENT_VERSION) {
            return ParseResult(
                error = "tasks_local.json новее поддерживаемой версии ${TasksFile.CURRENT_VERSION} " +
                    "(в файле ${tasksFile.version})"
            )
        }
        if (notesFile != null && notesFile.version > NotesFile.CURRENT_VERSION) {
            return ParseResult(
                error = "notes_local.json новее поддерживаемой версии ${NotesFile.CURRENT_VERSION} " +
                    "(в файле ${notesFile.version})"
            )
        }

        val settingsResult = try {
            readSettings(sources.settingsJson)
        } catch (e: Exception) {
            return ParseResult(error = "Не удалось разобрать settings.json: ${e.message}")
        }

        // Дедупликация и разрешение конфликта «живая запись + надгробие» по
        // тем же правилам, что TaskMerge: побеждает более новый modified,
        // при равенстве — живая запись.
        val taskReconciled = reconcile(
            live = tasksFile?.tasks.orEmpty(),
            tombstones = tasksFile?.deleted.orEmpty(),
            idOf = { it.id },
            modifiedOf = { it.modified },
            label = "задач",
            warnings = warnings
        )
        val noteReconciled = reconcile(
            live = notesFile?.notes.orEmpty(),
            tombstones = notesFile?.deleted.orEmpty(),
            idOf = { it.id },
            modifiedOf = { it.modified },
            label = "заметок",
            warnings = warnings
        )

        val snapshot = Snapshot(
            tasks = taskReconciled.first,
            taskTombstones = taskReconciled.second,
            notes = noteReconciled.first,
            noteTombstones = noteReconciled.second,
            settings = settingsResult.settings,
            settingsPresent = settingsResult.present,
            baseRev = settingsResult.baseRev,
            dirtyTaskIds = sources.dirtyTaskIds.filter { it.isNotBlank() }.toSet(),
            dirtyNoteIds = sources.dirtyNoteIds.filter { it.isNotBlank() }.toSet(),
            tasksVersion = tasksFile?.version,
            notesVersion = notesFile?.version
        )
        return ParseResult(snapshot = snapshot, warnings = warnings)
    }

    private class SettingsRead(
        val settings: AppSettings,
        val present: Boolean,
        val baseRev: Long
    )

    @Suppress("SENSELESS_COMPARISON")
    private fun readTasks(text: String?, warnings: MutableList<String>): TasksFile? {
        if (text == null) return null
        if (text.isBlank()) throw IllegalStateException("файл пустой")
        val file = com.google.gson.GsonBuilder()
            .registerTypeAdapter(
                cafe.`as`.taskas.data.model.TaskState::class.java,
                cafe.`as`.taskas.data.model.TaskStateAdapter()
            )
            .registerTypeAdapter(
                cafe.`as`.taskas.data.model.TaskPriority::class.java,
                cafe.`as`.taskas.data.model.TaskPriorityAdapter()
            )
            .create()
            .fromJson(text, TasksFile::class.java)
            ?: throw IllegalStateException("пустой JSON")
        // Gson может положить null в non-null поле — проверяем фактическое содержимое.
        if (file.tasks == null || file.deleted == null) {
            throw IllegalStateException("нет массивов tasks/deleted")
        }
        if (file.version < TasksFile.CURRENT_VERSION) {
            warnings += "tasks_local.json версии ${file.version}: импортируем как есть, " +
                "оригинал не удаляем"
        }
        return file
    }

    @Suppress("SENSELESS_COMPARISON")
    private fun readNotes(text: String?, warnings: MutableList<String>): NotesFile? {
        if (text == null) return null
        if (text.isBlank()) throw IllegalStateException("файл пустой")
        val file = settingsGson.fromJson(text, NotesFile::class.java)
            ?: throw IllegalStateException("пустой JSON")
        if (file.notes == null || file.deleted == null) {
            throw IllegalStateException("нет массивов notes/deleted")
        }
        if (file.version < NotesFile.CURRENT_VERSION) {
            warnings += "notes_local.json версии ${file.version}: импортируем как есть, " +
                "оригинал не удаляем"
        }
        return file
    }

    private fun readSettings(text: String?): SettingsRead {
        if (text == null) return SettingsRead(AppSettings(), present = false, baseRev = 0L)
        if (text.isBlank()) throw IllegalStateException("файл пустой")
        val root = JsonParser.parseString(text)
        if (!root.isJsonObject) throw IllegalStateException("ожидался JSON-объект")
        val obj = root.asJsonObject
        val settings = settingsGson.fromJson(text, AppSettings::class.java)
            ?: throw IllegalStateException("пустой JSON")
        // Проверяем, что секции не null и сериализуются (Gson обходит non-null
        // контракт Kotlin), а также нормализуем режим sync (1 → 0) и адрес.
        SettingsCodec.toMap(settings)
        val baseRev = readLastRev(obj)
        return SettingsRead(settings, present = true, baseRev = baseRev)
    }

    /** `server.lastRev` — строка на десктопе, но терпим число/пробелы. */
    private fun readLastRev(root: JsonObject): Long {
        val server = root.getAsJsonObject("server") ?: return 0L
        val value = server.get("lastRev") ?: return 0L
        if (value.isJsonNull || !value.isJsonPrimitive) return 0L
        return runCatching { value.asJsonPrimitive.asString.trim().toLongOrNull() ?: 0L }
            .getOrDefault(0L)
            .coerceAtLeast(0L)
    }

    /**
     * Убрать дубликаты id и конфликты «живая запись + надгробие».
     * Возвращает (живые, надгробия).
     */
    private fun <T> reconcile(
        live: List<T>,
        tombstones: List<Tombstone>,
        idOf: (T) -> String,
        modifiedOf: (T) -> String,
        label: String,
        warnings: MutableList<String>
    ): Pair<List<T>, List<Tombstone>> {
        val liveById = LinkedHashMap<String, T>()
        var duplicateLive = 0
        for (item in live) {
            val id = idOf(item)
            if (id.isBlank()) {
                warnings += "$label: пропущена запись с пустым id"
                continue
            }
            if (liveById.putIfAbsent(id, item) != null) duplicateLive++
        }
        if (duplicateLive > 0) warnings += "$label: дубликатов id — $duplicateLive"

        val tombById = LinkedHashMap<String, Tombstone>()
        for (tomb in tombstones) {
            if (tomb.id.isBlank()) {
                warnings += "$label: пропущено надгробие с пустым id"
                continue
            }
            val previous = tombById[tomb.id]
            if (previous == null || tomb.modified > previous.modified) {
                tombById[tomb.id] = tomb
            }
        }

        var conflicts = 0
        for ((id, item) in liveById.toList()) {
            val tomb = tombById[id] ?: continue
            if (tomb.modified > modifiedOf(item)) {
                liveById.remove(id)
            } else {
                tombById.remove(id)
            }
            conflicts++
        }
        if (conflicts > 0) {
            warnings += "$label: конфликтов «запись/надгробие» — $conflicts (побеждает более новый modified)"
        }
        return liveById.values.toList() to tombById.values.toList()
    }

    // ------------------------------------------------------------------
    // План импорта
    // ------------------------------------------------------------------

    fun plan(snapshot: Snapshot): MigrationPlan {
        val warnings = ArrayList<String>()
        // Нормализуем настройки через тот же codec, что и рабочее чтение:
        // sync 1 → 0; URL сохраняется как задан пользователем.
        val normalizedSettings = SettingsCodec.fromMap(SettingsCodec.toMap(snapshot.settings))
        val settingsMap = SettingsCodec.toMap(normalizedSettings)

        val seeds = LinkedHashMap<Pair<String, String>, OutboxSeed>()

        fun seed(entity: String, id: String, operation: String) {
            if (id.isBlank()) return
            seeds[entity to id] = OutboxSeed(entity, id, operation)
        }

        // «Грязные» id, пережившие прежний SharedPreferences: только реальные
        // изменения. Устаревшие id (нет ни записи, ни надгробия) пропускаем.
        var staleDirty = 0
        for (id in snapshot.dirtyTaskIds) {
            val live = snapshot.tasks.any { it.id == id }
            val deleted = snapshot.taskTombstones.any { it.id == id }
            when {
                live -> seed(Outbox.ENTITY_TASKS, id, Outbox.OP_UPSERT)
                deleted -> seed(Outbox.ENTITY_TASKS, id, Outbox.OP_DELETE)
                else -> staleDirty++
            }
        }
        for (id in snapshot.dirtyNoteIds) {
            val live = snapshot.notes.any { it.id == id }
            val deleted = snapshot.noteTombstones.any { it.id == id }
            when {
                live -> seed(Outbox.ENTITY_NOTES, id, Outbox.OP_UPSERT)
                deleted -> seed(Outbox.ENTITY_NOTES, id, Outbox.OP_DELETE)
                else -> staleDirty++
            }
        }
        if (staleDirty > 0) {
            warnings += "server_dirty: пропущено устаревших id — $staleDirty"
        }

        // Первый серверный синк (ревизия ещё не известна): один разовой полный
        // push, как раньше делал первый синк. Это допустимо при миграции и
        // выполняется ровно один раз (base_rev/флаг сохраняются в sync_state).
        val initialFullPush = snapshot.baseRev <= 0L &&
            normalizedSettings.system.sync == SettingsCodec.SYNC_SERVER &&
            ServerSettings.isConfigured(normalizedSettings)
        if (initialFullPush) {
            for (task in snapshot.tasks) seed(Outbox.ENTITY_TASKS, task.id, Outbox.OP_UPSERT)
            for (tomb in snapshot.taskTombstones) seed(Outbox.ENTITY_TASKS, tomb.id, Outbox.OP_DELETE)
            for (note in snapshot.notes) seed(Outbox.ENTITY_NOTES, note.id, Outbox.OP_UPSERT)
            for (tomb in snapshot.noteTombstones) seed(Outbox.ENTITY_NOTES, tomb.id, Outbox.OP_DELETE)
            warnings += "первый серверный синк: разовый полный push всех локальных данных"
        }

        // Старый Android не знал note_folders и folder_id. Если оставить
        // base_rev из settings, папки и привязки заметок с сервера никогда
        // не приедут: они уже находятся ниже base_rev. После миграции
        // принудительно делаем один полный pull с сервера; последующие
        // синхронизации снова идут только по дельте.
        val fullPullForFolderHydration =
            normalizedSettings.system.sync == SettingsCodec.SYNC_SERVER &&
                ServerSettings.isConfigured(normalizedSettings)
        if (fullPullForFolderHydration) {
            warnings += "первый серверный синк после миграции: полная сверка с сервером " +
                "(base_rev=0) для получения папок и folder_id"
        }

        // Старые версии JSON не удаляем: они уже импортированы, но оригинал
        // остаётся для ручного восстановления (бэкап делается в любом случае).
        val deleteLegacyJson =
            (snapshot.tasksVersion == null || snapshot.tasksVersion >= TasksFile.CURRENT_VERSION) &&
                (snapshot.notesVersion == null || snapshot.notesVersion >= NotesFile.CURRENT_VERSION)
        if (!deleteLegacyJson) {
            warnings += "JSON старой версии оставлен на диске (импорт выполнен, файл не удалён)"
        }

        return MigrationPlan(
            tasks = snapshot.tasks,
            taskTombstones = snapshot.taskTombstones,
            notes = snapshot.notes,
            noteTombstones = snapshot.noteTombstones,
            settings = settingsMap,
            baseRev = if (fullPullForFolderHydration) 0L else snapshot.baseRev,
            outboxSeeds = seeds.values.toList(),
            initialFullPushQueued = initialFullPush,
            deleteLegacyJson = deleteLegacyJson,
            warnings = warnings
        )
    }
}
