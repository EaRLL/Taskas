package cafe.`as`.taskas.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Явное различение «пусто» и «ошибка чтения»: от него зависит,
 * разрешено ли заменять полный снимок и создавать надгробия.
 */
class LoadResultTest {

    @Test
    fun `success keeps empty flag separate from failure`() {
        val empty: LoadResult<Unit> = LoadResult.Success(Unit, empty = true)

        assertTrue(empty is LoadResult.Success)
        assertTrue("пустое хранилище — не ошибка", (empty as LoadResult.Success).empty)
    }

    @Test
    fun `failure carries error and is not success`() {
        val error = IllegalStateException("db is unreadable")
        val result: LoadResult<Unit> = LoadResult.Failure(error)

        assertTrue(result is LoadResult.Failure)
        assertSame(error, (result as LoadResult.Failure).error)
    }

    @Test
    fun `snapshot replacement requires confirmed success and explicit request`() {
        assertTrue(
            "подтверждённый пустой снимок — валидная замена",
            SnapshotSavePolicy.mayReplaceSnapshot(
                LoadResult.Success(Unit, empty = true),
                replaceAllRequested = true
            )
        )
        assertTrue(
            SnapshotSavePolicy.mayReplaceSnapshot(
                LoadResult.Success(Unit),
                replaceAllRequested = true
            )
        )
        assertFalse(
            "ошибка чтения не даёт права создавать надгробия",
            SnapshotSavePolicy.mayReplaceSnapshot(
                LoadResult.Failure(IllegalStateException("read failed")),
                replaceAllRequested = true
            )
        )
        assertFalse(
            "без явной замены отсутствующие строки не трогаются",
            SnapshotSavePolicy.mayReplaceSnapshot(
                LoadResult.Success(Unit),
                replaceAllRequested = false
            )
        )
    }
}
