package cafe.`as`.taskas.data.model

import com.google.gson.annotations.SerializedName

/**
 * Надгробие удаления — порт `Tombstone` из десктопного `TaskMerge.h` (4.723).
 *
 * Удалённая сущность исчезает из массива `tasks`/`notes`, а в массив `deleted`
 * того же файла кладётся пара `{id, modified}`. Так удаление переживает
 * синхронизацию: без надгробия «нет в облаке» неотличимо от «не удалось
 * прочитать облако», и задача/заметка воскресала бы с другой стороны.
 *
 * [modified] — время удаления в формате `"YYYY_MM_DD_HH_MM_SS[_mmm]"`,
 * сравнение лексикографическое (как на десктопе).
 */
data class Tombstone(
    @SerializedName("id") var id: String = "",
    @SerializedName("modified") var modified: String = ""
)

/**
 * Чистые операции над списком надгробий (без Android — покрыты JVM-тестами).
 *
 * Семантика повторяет десктоп (`AppSync.cpp`: `UpsertTombstone` /
 * `UpsertTombstoneLocal`):
 * - повторное удаление обновляет время, а не добавляет дубликат;
 * - восстановление сущности обязано убрать её надгробие, иначе следующее
 *   слияние снова её удалит.
 */
object Tombstones {

    /** Добавляет надгробие или обновляет время уже существующего. */
    fun upsert(list: List<Tombstone>, id: String, modified: String): List<Tombstone> {
        if (id.isEmpty()) return list
        var found = false
        val result = ArrayList<Tombstone>(list.size + 1)
        for (t in list) {
            if (t.id == id) {
                if (!found) {
                    result += Tombstone(id = id, modified = modified)
                    found = true
                }
                // Повторные дубликаты того же id сворачиваем в один.
            } else {
                result += t
            }
        }
        if (!found) result += Tombstone(id = id, modified = modified)
        return result
    }

    /** Убирает надгробия указанных id (воскрешение сущности). */
    fun remove(list: List<Tombstone>, ids: Set<String>): List<Tombstone> {
        if (ids.isEmpty() || list.isEmpty()) return list
        return list.filterNot { it.id in ids }
    }

    fun ids(list: List<Tombstone>): Set<String> =
        list.mapTo(LinkedHashSet()) { it.id }
}
