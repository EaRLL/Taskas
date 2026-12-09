package cafe.`as`.taskas.data.server

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter

/**
 * Gson для протокола Taskas Server.
 *
 * Отличия от обычного:
 * - `serializeNulls()`: `due_date: null` уходит явно (как в контракте);
 * - числа терпимы к JSON-строкам и булевым значениям (сервер/старые версии
 *   могли отдать `"rev": "15"` или `"has_due": false`); на запись всегда число.
 *
 * Отдельный объект, чтобы им пользовались и клиент, и тестовый фейковый сервер.
 */
object ServerGson {

    private val intAdapter = object : TypeAdapter<Int>() {
        override fun write(out: JsonWriter, value: Int) {
            out.value(value)
        }

        override fun read(reader: JsonReader): Int = when (reader.peek()) {
            JsonToken.BOOLEAN -> if (reader.nextBoolean()) 1 else 0
            JsonToken.NULL -> {
                reader.nextNull()
                0
            }

            JsonToken.STRING -> reader.nextString().trim().toIntOrNull() ?: 0
            else -> reader.nextInt()
        }
    }

    private val longAdapter = object : TypeAdapter<Long>() {
        override fun write(out: JsonWriter, value: Long) {
            out.value(value)
        }

        override fun read(reader: JsonReader): Long = when (reader.peek()) {
            JsonToken.BOOLEAN -> if (reader.nextBoolean()) 1L else 0L
            JsonToken.NULL -> {
                reader.nextNull()
                0L
            }

            JsonToken.STRING -> reader.nextString().trim().toLongOrNull() ?: 0L
            else -> reader.nextLong()
        }
    }

    val gson: Gson = GsonBuilder()
        .serializeNulls()
        .registerTypeAdapter(Int::class.javaPrimitiveType, intAdapter)
        .registerTypeAdapter(Int::class.javaObjectType, intAdapter)
        .registerTypeAdapter(Long::class.javaPrimitiveType, longAdapter)
        .registerTypeAdapter(Long::class.javaObjectType, longAdapter)
        .create()
}
