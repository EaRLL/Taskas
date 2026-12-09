package cafe.`as`.taskas.data.model

/**
 * Слияние списков при синхронизации — схема v3 (порт `TaskMerge.cpp`).
 *
 * [mergeWithTombstones] / [mergeNotesWithTombstones]: у каждой задачи/заметки
 * есть `modified`, у каждого удаления — [Tombstone]. Побеждает самое новое
 * событие из четырёх возможных; при равенстве времени `item` важнее надгробия,
 * а облачная копия — локальной. Эвристик «файл новее» и v2-слияния больше нет.
 *
 * Никаких зависимостей от Android: класс покрыт обычными JUnit-тестами.
 */
object TaskMerge {

    /**
     * @property tasks итоговый живой список
     * @property localChanged локальный список надо перезаписать результатом
     * @property remoteChanged результат надо загрузить в облако
     * @property conflicts сколько задач расходилось по содержимому (для диагностики)
     * @property deletedTasks итоговые надгробия (v3)
     */
    data class Result(
        val tasks: List<Task>,
        val localChanged: Boolean,
        val remoteChanged: Boolean,
        val conflicts: Int,
        val deletedTasks: List<Tombstone> = emptyList()
    )

    /** Результат слияния заметок (v3): живой список + надгробия. */
    data class NotesResult(
        val notes: List<Note>,
        val localChanged: Boolean,
        val remoteChanged: Boolean,
        val conflicts: Int,
        val deletedNotes: List<Tombstone> = emptyList()
    )

    /** Поля, которые на десктопе сравнивает `SameContent` (`modified` и `id` не входят). */
    private fun sameContent(a: Task, b: Task): Boolean =
        a.text == b.text &&
            a.state == b.state &&
            a.wasRed == b.wasRed &&
            a.hasDue == b.hasDue &&
            a.priority == b.priority &&
            a.extra1 == b.extra1 &&
            a.extra2 == b.extra2 &&
            a.extra3 == b.extra3 &&
            a.extra4 == b.extra4 &&
            a.extra5 == b.extra5 &&
            (!a.hasDue || (a.dueYear == b.dueYear && a.dueMonth == b.dueMonth && a.dueDay == b.dueDay))

    private fun sameNoteContent(a: Note, b: Note): Boolean =
        a.title == b.title && a.text == b.text

    // ---------------------------------------------------------------------
    // v3: слияние с надгробиями (порт TaskMerge::MergeWithTombstones)
    // ---------------------------------------------------------------------

    /*
     * Приоритет при равном времени (TaskMerge.cpp:28-36):
     * item > tombstone, облако > локальная копия.
     * Пустое время — не «нет события», а самое старое: иначе задачи из
     * старых файлов без `modified` молча исчезали бы при слиянии.
     */
    private const val KIND_LOCAL_ITEM = 0
    private const val KIND_REMOTE_ITEM = 1
    private const val KIND_LOCAL_TOMBSTONE = 2
    private const val KIND_REMOTE_TOMBSTONE = 3

    private fun kindPriority(kind: Int): Int = when (kind) {
        KIND_LOCAL_ITEM -> 2
        KIND_REMOTE_ITEM -> 3
        KIND_LOCAL_TOMBSTONE -> 0
        else -> 1 // KIND_REMOTE_TOMBSTONE
    }

    /** Первое вхождение id побеждает — как `std::map::emplace` на десктопе. */
    private fun tasksById(tasks: List<Task>): Map<String, Task> {
        val map = LinkedHashMap<String, Task>(tasks.size)
        for (task in tasks) if (task.id !in map) map[task.id] = task
        return map
    }

    private fun notesById(notes: List<Note>): Map<String, Note> {
        val map = LinkedHashMap<String, Note>(notes.size)
        for (note in notes) if (note.id !in map) map[note.id] = note
        return map
    }

    private fun tombstonesById(list: List<Tombstone>): Map<String, Tombstone> {
        val map = LinkedHashMap<String, Tombstone>(list.size)
        for (tomb in list) if (tomb.id !in map) map[tomb.id] = tomb
        return map
    }

    /** Насколько итог отличается от одной из сторон — ровно как `DiffsFrom`. */
    private fun taskListsDiffer(
        items: List<Task>,
        tombstones: List<Tombstone>,
        otherItems: List<Task>,
        otherTombstones: List<Tombstone>
    ): Boolean {
        val otherById = tasksById(otherItems)
        if (items.size != otherItems.size) return true
        for (item in items) {
            val other = otherById[item.id] ?: return true
            if (!sameContent(item, other)) return true
        }
        val tombIds = HashSet<String>(tombstones.size)
        for (tomb in tombstones) tombIds += tomb.id
        if (tombIds.size != otherTombstones.size) return true
        for (tomb in otherTombstones) if (tomb.id !in tombIds) return true
        return false
    }

    private fun noteListsDiffer(
        items: List<Note>,
        tombstones: List<Tombstone>,
        otherItems: List<Note>,
        otherTombstones: List<Tombstone>
    ): Boolean {
        val otherById = notesById(otherItems)
        if (items.size != otherItems.size) return true
        for (item in items) {
            val other = otherById[item.id] ?: return true
            if (!sameNoteContent(item, other)) return true
        }
        val tombIds = HashSet<String>(tombstones.size)
        for (tomb in tombstones) tombIds += tomb.id
        if (tombIds.size != otherTombstones.size) return true
        for (tomb in otherTombstones) if (tomb.id !in tombIds) return true
        return false
    }

    /**
     * Слияние задач с надгробиями — семантика один в один с десктопом.
     *
     * Для каждого id из объединения четырёх множеств (локальные задачи,
     * облачные задачи, локальные надгробия, облачные надгробия) выбирается
     * событие с самым новым `modified`. При равенстве — `item` важнее
     * надгробия, облако важнее локальной копии.
     */
    fun mergeWithTombstones(
        local: List<Task>,
        localDeleted: List<Tombstone>,
        remote: List<Task>,
        remoteDeleted: List<Tombstone>
    ): Result {
        val localById = tasksById(local)
        val remoteById = tasksById(remote)
        val localTomb = tombstonesById(localDeleted)
        val remoteTomb = tombstonesById(remoteDeleted)

        val ids = sortedSetOf<String>()
        ids += localById.keys
        ids += remoteById.keys
        ids += localTomb.keys
        ids += remoteTomb.keys

        val resultTasks = ArrayList<Task>(ids.size)
        val resultDeleted = ArrayList<Tombstone>()

        for (id in ids) {
            val li = localById[id]
            val ri = remoteById[id]
            val lt = localTomb[id]
            val rt = remoteTomb[id]

            var bestTs = ""
            var bestKind = -1
            fun consider(ts: String, kind: Int) {
                if (bestKind < 0 || ts > bestTs ||
                    (ts == bestTs && kindPriority(kind) > kindPriority(bestKind))
                ) {
                    bestTs = ts
                    bestKind = kind
                }
            }
            if (li != null) consider(li.modified, KIND_LOCAL_ITEM)
            if (ri != null) consider(ri.modified, KIND_REMOTE_ITEM)
            if (lt != null) consider(lt.modified, KIND_LOCAL_TOMBSTONE)
            if (rt != null) consider(rt.modified, KIND_REMOTE_TOMBSTONE)

            when (bestKind) {
                KIND_LOCAL_ITEM -> resultTasks += li!!
                KIND_REMOTE_ITEM -> resultTasks += ri!!
                KIND_LOCAL_TOMBSTONE, KIND_REMOTE_TOMBSTONE ->
                    resultDeleted += Tombstone(id = id, modified = bestTs)
                // bestKind == -1 недостижим: id взят из объединения ключей.
            }
        }

        var conflicts = 0
        for (id in ids) {
            val li = localById[id] ?: continue
            val ri = remoteById[id] ?: continue
            if (!sameContent(li, ri)) conflicts++
        }

        return Result(
            tasks = resultTasks,
            localChanged = taskListsDiffer(resultTasks, resultDeleted, local, localDeleted),
            remoteChanged = taskListsDiffer(resultTasks, resultDeleted, remote, remoteDeleted),
            conflicts = conflicts,
            deletedTasks = resultDeleted
        )
    }

    /** Слияние заметок с надгробиями (порт `TaskMerge::MergeNotesWithTombstones`). */
    fun mergeNotesWithTombstones(
        local: List<Note>,
        localDeleted: List<Tombstone>,
        remote: List<Note>,
        remoteDeleted: List<Tombstone>
    ): NotesResult {
        val localById = notesById(local)
        val remoteById = notesById(remote)
        val localTomb = tombstonesById(localDeleted)
        val remoteTomb = tombstonesById(remoteDeleted)

        val ids = sortedSetOf<String>()
        ids += localById.keys
        ids += remoteById.keys
        ids += localTomb.keys
        ids += remoteTomb.keys

        val resultNotes = ArrayList<Note>(ids.size)
        val resultDeleted = ArrayList<Tombstone>()

        for (id in ids) {
            val li = localById[id]
            val ri = remoteById[id]
            val lt = localTomb[id]
            val rt = remoteTomb[id]

            var bestTs = ""
            var bestKind = -1
            fun consider(ts: String, kind: Int) {
                if (bestKind < 0 || ts > bestTs ||
                    (ts == bestTs && kindPriority(kind) > kindPriority(bestKind))
                ) {
                    bestTs = ts
                    bestKind = kind
                }
            }
            if (li != null) consider(li.modified, KIND_LOCAL_ITEM)
            if (ri != null) consider(ri.modified, KIND_REMOTE_ITEM)
            if (lt != null) consider(lt.modified, KIND_LOCAL_TOMBSTONE)
            if (rt != null) consider(rt.modified, KIND_REMOTE_TOMBSTONE)

            when (bestKind) {
                KIND_LOCAL_ITEM -> resultNotes += li!!
                KIND_REMOTE_ITEM -> resultNotes += ri!!
                KIND_LOCAL_TOMBSTONE, KIND_REMOTE_TOMBSTONE ->
                    resultDeleted += Tombstone(id = id, modified = bestTs)
            }
        }

        var conflicts = 0
        for (id in ids) {
            val li = localById[id] ?: continue
            val ri = remoteById[id] ?: continue
            if (!sameNoteContent(li, ri)) conflicts++
        }

        return NotesResult(
            notes = resultNotes,
            localChanged = noteListsDiffer(resultNotes, resultDeleted, local, localDeleted),
            remoteChanged = noteListsDiffer(resultNotes, resultDeleted, remote, remoteDeleted),
            conflicts = conflicts,
            deletedNotes = resultDeleted
        )
    }
}
