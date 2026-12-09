package cafe.`as`.taskas.data.local

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Учёт локальных записей для защиты от гонки с синхронизацией (H4).
 *
 * - [revision] растёт на каждой успешной записи задач/заметок/папок в SQLite
 *   (в том числе из UI);
 * - [withLock] сериализует запись sync-цикла и пользовательских сохранений,
 *   чтобы синхронизация не перезаписала правку, сделанную во время сети.
 *
 * Реентерабельный lock: sync-цикл держит его и вызывает stores, которые
 * берут тот же lock повторно.
 */
object LocalWriteTracker {
    private val lock = ReentrantLock()
    private val revision = AtomicLong(0)

    fun <T> withLock(block: () -> T): T = lock.withLock(block)

    /** Вызывается store после успешной записи в БД. */
    fun bump() {
        revision.incrementAndGet()
    }

    fun current(): Long = revision.get()

    /** Только для unit-тестов, использующих AndroidLocalState вне процесса. */
    fun resetForTests() {
        revision.set(0)
    }
}
