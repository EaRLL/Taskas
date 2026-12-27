package cafe.`as`.taskas.data.local

import android.content.Context
import android.util.Log

/**
 * Служебное состояние синхронизации в таблице `sync_state`.
 *
 * `base_rev` — ревизия последней успешной синхронизации. Служебный флаг
 * [KEY_INITIAL_PUSH_QUEUED] — разовый полный push уже поставлен в outbox.
 */
object SyncStateStore {

    private const val TAG = "SyncStateStore"

    const val KEY_BASE_REV = "base_rev"
    const val KEY_INITIAL_PUSH_QUEUED = "outbox.initial_queued"
    const val KEY_OWNER = "sync.owner"

    private fun db(context: Context): TaskasDatabase = TaskasDatabase.get(context)

    /** `base_rev` строкой, как в `server.lastRev`; пусто — синка ещё не было. */
    fun getBaseRev(context: Context): String = try {
        SyncStateDao(db(context).readableDatabase).get(KEY_BASE_REV)
    } catch (e: Exception) {
        Log.e(TAG, "Не удалось прочитать base_rev", e)
        ""
    }

    fun setBaseRev(context: Context, rev: Long) {
        val value = rev.coerceAtLeast(0).toString()
        if (getBaseRev(context) == value) return
        put(context, KEY_BASE_REV, value)
    }

    fun resetBaseRev(context: Context) {
        try {
            db(context).transaction { database ->
                SyncStateDao(database).remove(KEY_BASE_REV)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось сбросить base_rev", e)
        }
    }

    fun get(context: Context, key: String): String = try {
        SyncStateDao(db(context).readableDatabase).get(key)
    } catch (e: Exception) {
        ""
    }

    fun put(context: Context, key: String, value: String) {
        try {
            db(context).transaction { database ->
                SyncStateDao(database).put(key, value)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Не удалось записать sync_state[$key]", e)
        }
    }

    fun isInitialPushQueued(context: Context): Boolean =
        get(context, KEY_INITIAL_PUSH_QUEUED) == "1"

    fun markInitialPushQueued(context: Context) {
        put(context, KEY_INITIAL_PUSH_QUEUED, "1")
    }

    fun resetInitialPushQueued(context: Context) {
        put(context, KEY_INITIAL_PUSH_QUEUED, "0")
    }

    fun getOwner(context: Context): String = get(context, KEY_OWNER)

    fun setOwner(context: Context, owner: String) = put(context, KEY_OWNER, owner)
}
