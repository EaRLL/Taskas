package cafe.`as`.taskas.data.model

import com.google.gson.*
import java.lang.reflect.Type

class TaskStateAdapter : JsonSerializer<TaskState>, JsonDeserializer<TaskState> {
    override fun serialize(src: TaskState?, typeOfSrc: Type?, context: JsonSerializationContext?): JsonElement {
        return JsonPrimitive(src?.value ?: 1)
    }
    override fun deserialize(json: JsonElement?, typeOfT: Type?, context: JsonDeserializationContext?): TaskState {
        return try { TaskState.fromInt(json?.asInt ?: 1) } catch (e: Exception) { TaskState.NORMAL }
    }
}

class TaskPriorityAdapter : JsonSerializer<TaskPriority>, JsonDeserializer<TaskPriority> {
    override fun serialize(src: TaskPriority?, typeOfSrc: Type?, context: JsonSerializationContext?): JsonElement {
        return JsonPrimitive(src?.value ?: -1)
    }
    override fun deserialize(json: JsonElement?, typeOfT: Type?, context: JsonDeserializationContext?): TaskPriority {
        return try { TaskPriority.fromInt(json?.asInt ?: -1) } catch (e: Exception) { TaskPriority.NONE }
    }
}

object GsonProvider {
    val gson: Gson = GsonBuilder()
        .setPrettyPrinting()
        .registerTypeAdapter(TaskState::class.java, TaskStateAdapter())
        .registerTypeAdapter(TaskPriority::class.java, TaskPriorityAdapter())
        .create()
}