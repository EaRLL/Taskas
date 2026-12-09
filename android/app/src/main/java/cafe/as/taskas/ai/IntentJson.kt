package cafe.`as`.taskas.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime

/**
 * Промпт, JSON-схема и разбор ответа локальной модели.
 *
 * Чистый Kotlin (+Gson): здесь нет Android-классов, поэтому всё покрывается
 * обычными JVM-тестами. Схема повторяет контракт `VoiceIntent` и передаётся
 * в LiteRT-LM как `ResponseFormat.json(...)`, чтобы декодер выдавал только
 * валидный JSON нужной формы.
 */
internal object IntentJson {

    private const val KEY_INTENT = "intent"
    private const val KEY_TEXT = "text"
    private const val KEY_IMPORTANT = "important"
    private const val KEY_DUE = "due"
    private const val KEY_TIME = "time"
    private const val KEY_FILTER = "filter"
    private const val KEY_DATE = "date"

    private const val INTENT_CREATE = "create_task"
    private const val INTENT_QUERY = "query_tasks"
    private const val INTENT_OPEN = "open_filter"
    private const val INTENT_SEARCH = "search_tasks"
    private const val INTENT_UNKNOWN = "unknown"

    private const val PUNCTUATION = ",.;:!?—–"

    private val FENCE_START = Regex("""^```(?:json|JSON)?\s*""")

    private val TIME_WITH_SECONDS = Regex("""^([0-9]{1,2}):([0-9]{2})(?::[0-9]{2})?$""")

    /** «Не забыл(а) сходить…» — служебная обёртка, не часть задачи. */
    private val LEADING_REMINDER = Regex(
        """^(?:не\s+)?(?:забыл(?:а|и)?|забыть|забудь(?:те)?)\s+""",
        RegexOption.IGNORE_CASE
    )

    /** «Чтобы я сходил…» / «что бы я…» в ответе модели. */
    private val LEADING_PURPOSE = Regex(
        """^(?:о\s+том[,\s]+)?(?:что(?:\s*(?:бы|ыб))?|чтобы|чтоб)""" +
            """\s*,?\s*(?:я|мы|мне|нам|вы)?\s*""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Системная инструкция: только один JSON-объект, дата и день недели
     * подставляются, few-shot примеры показывают разметку слотов.
     */
    fun systemPrompt(today: LocalDate): String {
        val todayIso = today.toString()
        val tomorrowIso = today.plusDays(1).toString()
        val nextWednesdayIso = nextWeekday(today, DayOfWeek.WEDNESDAY).toString()
        val nextThursdayIso = nextWeekday(today, DayOfWeek.THURSDAY).toString()
        val nextFridayIso = nextWeekday(today, DayOfWeek.FRIDAY).toString()
        val weekday = weekdayRu(today)
        return """
            Ты — разборщик команд голосового помощника приложения Taskas.
            Преврати одну фразу пользователя в ОДИН JSON-объект и ответь только им.
            Никаких пояснений, markdown и текста вокруг JSON.

            Сегодня: $todayIso, $weekday.

            Формат ответа (все ключи обязательны):
            {"intent":"create_task|query_tasks|open_filter|search_tasks|unknown","text":null,"important":null,"due":null,"time":null,"filter":null,"date":null}

            Правила:
            - create_task — просят создать задачу или напоминание. text — короткая формулировка в инфинитиве: «Сходить в магазин» (не «сходил», не «чтобы я сходил»), без даты и служебных слов; время («в 15:30») оставляй в text. important — true, если сказано «важно», «срочно», «important», иначе false. due — дата срока в формате YYYY-MM-DD: «завтра», «послезавтра», «через N дней», «в эту пятницу», «в среду» — ближайший такой день недели, иначе null. time — время в формате HH:MM, иначе null.
            - query_tasks — вопрос о существующих задачах (есть ли, какие, сколько). filter — один из today, tomorrow, overdue, date; для date обязателен date в формате YYYY-MM-DD.
            - open_filter — просьба открыть или показать задачи либо календарь. Поля те же, что у query_tasks.
            - search_tasks — просят найти задачи по метке, хештегу или тексту. text — строка поиска: метка начинается с @, хештег с #, обычный поиск — просто текст. Остальные поля null.
            - unknown — фраза не про задачи, или данных недостаточно. text — короткая причина.
            - date — дата фильтра в формате YYYY-MM-DD, иначе null.
            - Если действие названо существительным («о звонке Петрову», «про поездку»), переформулируй его глаголом в инфинитиве: «Позвонить Петрову», «Съездить».
            - Никогда не подставляй текст из примеров ниже: примеры показывают только формат. Если фраза бессмысленна или не про задачи — верни unknown.
            - Не копируй дату из примеров. Если во фразе назван день недели, due должен быть именно этим днём: «в среду» — среда, «в четверг» — четверг. Если не уверен в дате — due=null.
            - Не выдумывай даты и время, которых нет во фразе. Относительные даты считай от сегодняшней даты.

            Примеры:
            Пользователь: «Создай задачу на 28 февраля 2026 года купить подарок»
            Ответ: {"intent":"create_task","text":"Купить подарок","important":false,"due":"2026-02-28","time":null,"filter":null,"date":null}

            Пользователь: «Напомни мне завтра о том, что необходимо сходить на почту в 15:30 это важно»
            Ответ: {"intent":"create_task","text":"Сходить на почту в 15:30","important":true,"due":"$tomorrowIso","time":"15:30","filter":null,"date":null}

            Пользователь: «У меня есть задачи на 28 февраля 2026 года?»
            Ответ: {"intent":"query_tasks","text":null,"important":null,"due":null,"time":null,"filter":"date","date":"2026-02-28"}

            Пользователь: «Покажи просроченные задачи»
            Ответ: {"intent":"open_filter","text":null,"important":null,"due":null,"time":null,"filter":"overdue","date":null}

            Пользователь: «Поищи по задачам все по метке ПСК»
            Ответ: {"intent":"search_tasks","text":"@ПСК","important":null,"due":null,"time":null,"filter":null,"date":null}

            Пользователь: «Поиск по хештегу февраль»
            Ответ: {"intent":"search_tasks","text":"#февраль","important":null,"due":null,"time":null,"filter":null,"date":null}

            Пользователь: «Найди в поиске все что касается жалюзи»
            Ответ: {"intent":"search_tasks","text":"жалюзи","important":null,"due":null,"time":null,"filter":null,"date":null}

            Пользователь: «Напомни в среду, что бы я сходил в парикмахерскую»
            Ответ: {"intent":"create_task","text":"Сходить в парикмахерскую","important":false,"due":"$nextWednesdayIso","time":null,"filter":null,"date":null}

            Пользователь: «Поставь задачу на эту пятницу, что бы я сходил в хозяйственный магазин»
            Ответ: {"intent":"create_task","text":"Сходить в хозяйственный магазин","important":false,"due":"$nextFridayIso","time":null,"filter":null,"date":null}

            Пользователь: «Напомни в четверг о звонке Петрову»
            Ответ: {"intent":"create_task","text":"Позвонить Петрову","important":false,"due":"$nextThursdayIso","time":null,"filter":null,"date":null}

            Пользователь: «Завтра напомни мне об изменении проекта»
            Ответ: {"intent":"create_task","text":"Изменить проект","important":false,"due":"$tomorrowIso","time":null,"filter":null,"date":null}
        """.trimIndent()
    }

    /** Полный промпт одной строкой: системная часть + запрос + маркер ответа. */
    fun buildPrompt(text: String, today: LocalDate): String = buildString {
        append(systemPrompt(today))
        append("\n\nЗапрос пользователя: ")
        append(text.trim())
        append("\nОтвет (только JSON):")
    }

    /** JSON-схема ответа; кэшируется, строка неизменяемая. */
    fun jsonSchema(): String = schemaJson

    private val schemaJson: String = buildSchema().toString()

    private fun buildSchema(): JsonObject {
        val properties = JsonObject()
        properties.add(
            KEY_INTENT,
            JsonObject().apply {
                add("type", JsonArray().apply { add("string") })
                add(
                    "enum",
                    JsonArray().apply {
                        add(INTENT_CREATE)
                        add(INTENT_QUERY)
                        add(INTENT_OPEN)
                        add(INTENT_SEARCH)
                        add(INTENT_UNKNOWN)
                    }
                )
            }
        )
        properties.add(KEY_TEXT, nullableType("string"))
        properties.add(KEY_IMPORTANT, nullableType("boolean"))
        properties.add(
            KEY_DUE,
            nullableType("string").apply { addProperty("description", "YYYY-MM-DD") }
        )
        properties.add(
            KEY_TIME,
            nullableType("string").apply { addProperty("description", "HH:MM") }
        )
        properties.add(
            KEY_FILTER,
            nullableType("string").apply {
                add(
                    "enum",
                    JsonArray().apply {
                        add("today")
                        add("tomorrow")
                        add("overdue")
                        add("date")
                        add(JsonNull.INSTANCE)
                    }
                )
            }
        )
        properties.add(
            KEY_DATE,
            nullableType("string").apply { addProperty("description", "YYYY-MM-DD") }
        )
        return JsonObject().apply {
            addProperty("type", "object")
            add("properties", properties)
            add("required", JsonArray().apply { add(KEY_INTENT) })
            addProperty("additionalProperties", false)
        }
    }

    private fun nullableType(name: String): JsonObject =
        JsonObject().apply {
            add(
                "type",
                JsonArray().apply {
                    add(name)
                    add("null")
                }
            )
        }

    /**
     * Разобрать ответ модели. Терпим к markdown-заборам и тексту вокруг JSON;
     * при полном мусоре возвращает `null`, при валидном JSON с неизвестными
     * значениями — [VoiceIntent.Unknown]. Никогда не бросает.
     */
    fun parseLlmJson(raw: String, today: LocalDate): VoiceIntent? {
        val json = extractJsonObject(raw) ?: return null
        val element: JsonElement = try {
            JsonParser.parseString(json)
        } catch (e: Exception) {
            return null
        }
        if (!element.isJsonObject) return null
        return try {
            toIntent(element.asJsonObject, today)
        } catch (e: Exception) {
            null
        }
    }

    /** Первый сбалансированный `{...}` с учётом строк и экранирования. */
    fun extractJsonObject(raw: String): String? {
        var text = FENCE_START.replace(raw.trim(), "")
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until text.length) {
            val char = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> inString = false
                }
            } else {
                when (char) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(start, index + 1)
                        if (depth < 0) return null
                    }
                }
            }
        }
        return null
    }

    private fun toIntent(obj: JsonObject, today: LocalDate): VoiceIntent {
        val intent = obj.stringOrNull(KEY_INTENT)?.trim()?.lowercase()
            ?: return VoiceIntent.Unknown("В ответе модели нет поля intent")
        return when (intent) {
            INTENT_CREATE -> createIntent(obj, today)
            INTENT_QUERY -> filterIntent(obj, today, open = false)
            INTENT_OPEN -> filterIntent(obj, today, open = true)
            INTENT_SEARCH -> searchIntent(obj)
            INTENT_UNKNOWN -> {
                val reason = obj.stringOrNull(KEY_TEXT)?.trim()
                VoiceIntent.Unknown(
                    if (reason.isNullOrEmpty()) "Модель не распознала команду" else reason
                )
            }
            else -> VoiceIntent.Unknown("Неизвестный intent: $intent")
        }
    }

    private fun createIntent(obj: JsonObject, today: LocalDate): VoiceIntent {
        val text = cleanTaskText(obj.stringOrNull(KEY_TEXT))
        if (text.isEmpty()) return VoiceIntent.Unknown("Модель не передала текст задачи")
        return VoiceIntent.CreateTask(
            text = text,
            important = obj.booleanOrNull(KEY_IMPORTANT) ?: false,
            dueDate = parseDateValue(obj.stringOrNull(KEY_DUE), today),
            time = parseTimeValue(obj.stringOrNull(KEY_TIME))
        )
    }

    private fun filterIntent(obj: JsonObject, today: LocalDate, open: Boolean): VoiceIntent {
        val rawFilter = obj.stringOrNull(KEY_FILTER)?.trim()?.lowercase()
        val parsedDate = parseDateValue(obj.stringOrNull(KEY_DATE), today)
        val filter = when (rawFilter) {
            "today" -> VoiceFilter.TODAY
            "tomorrow" -> VoiceFilter.TOMORROW
            "overdue" -> VoiceFilter.OVERDUE
            "date" -> VoiceFilter.DATE
            null, "" -> if (parsedDate != null) VoiceFilter.DATE else null
            // Толерантность не должна превращать неизвестный фильтр в догадку.
            else -> return VoiceIntent.Unknown("Неизвестный фильтр: $rawFilter")
        } ?: return VoiceIntent.Unknown("Модель не указала фильтр")

        if (filter == VoiceFilter.DATE && parsedDate == null) {
            return VoiceIntent.Unknown("Модель не указала дату для фильтра date")
        }
        val date = if (filter == VoiceFilter.DATE) parsedDate else null
        return if (open) {
            VoiceIntent.OpenFilter(filter, date)
        } else {
            VoiceIntent.QueryTasks(filter, date)
        }
    }

    private fun searchIntent(obj: JsonObject): VoiceIntent {
        var query = obj.stringOrNull(KEY_TEXT)?.trim().orEmpty()
            .trim('"', '«', '»', ',', ';', ':', '.', '!', '?', '—', '–', '-')
            .trim()
        if (query.isEmpty() || query.equals("null", ignoreCase = true)) {
            return VoiceIntent.Unknown("Модель не передала поисковый запрос")
        }
        // На случай, если модель вернула «метка ПСК» / «хештег февраль».
        if (query.startsWith("метка ", ignoreCase = true) ||
            query.startsWith("метку ", ignoreCase = true) ||
            query.startsWith("label ", ignoreCase = true)
        ) {
            query = "@" + query.substringAfter(' ').trim().trimStart('@', '#')
        } else if (query.startsWith("хештег ", ignoreCase = true) ||
            query.startsWith("hashtag ", ignoreCase = true)
        ) {
            query = "#" + query.substringAfter(' ').trim().trimStart('@', '#')
        }
        if (query.isEmpty() || query == "@" || query == "#") {
            return VoiceIntent.Unknown("Модель не передала поисковый запрос")
        }
        return VoiceIntent.SearchTasks(query)
    }

    private fun parseDateValue(value: String?, today: LocalDate): LocalDate? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty() || text.equals("null", ignoreCase = true)) return null
        // Основной путь — строгий ISO; fallback нужен, если модель ответила
        // «28 февраля 2026» или «28.02.2026» вместо YYYY-MM-DD.
        return try {
            LocalDate.parse(text)
        } catch (e: Exception) {
            RuleIntentParser.parseDateText(text, today)
        }
    }

    private fun parseTimeValue(value: String?): LocalTime? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty() || text.equals("null", ignoreCase = true)) return null
        val match = TIME_WITH_SECONDS.find(text) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        return try {
            LocalTime.of(hour, minute)
        } catch (e: Exception) {
            null
        }
    }

    private fun cleanTaskText(value: String?): String {
        var text = value?.trim().orEmpty()
        if (text.isEmpty() || text.equals("null", ignoreCase = true)) return ""
        text = text.replace(Regex("""\s+"""), " ").trim()
        text = LEADING_REMINDER.replace(text, " ")
        text = LEADING_PURPOSE.replace(text, " ")
        text = text.replace(Regex("""\s+"""), " ").trim()
        // Единый канонизатор: убирает «не забыл/чтобы я», переводит прошлое
        // время в инфинитив и нормализует предложные действия.
        text = RuleIntentParser.normalizeActionTextKeepTemporal(text) ?: text
        text = text.trim { it.isWhitespace() || it in PUNCTUATION }
        if (text.isEmpty()) return ""
        val first = text[0]
        if (first.isLetter() && first.isLowerCase()) {
            text = first.uppercaseChar() + text.substring(1)
        }
        return text
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val element = get(key) ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        return if (primitive.isString) primitive.asString else null
    }

    private fun JsonObject.booleanOrNull(key: String): Boolean? {
        val element = get(key) ?: return null
        if (!element.isJsonPrimitive) return null
        val primitive = element.asJsonPrimitive
        return if (primitive.isBoolean) primitive.asBoolean else null
    }

    private fun nextWeekday(today: LocalDate, target: DayOfWeek): LocalDate {
        var date = today
        repeat(7) {
            if (date.dayOfWeek == target) return date
            date = date.plusDays(1)
        }
        return today
    }

    private fun weekdayRu(date: LocalDate): String = when (date.dayOfWeek) {
        DayOfWeek.MONDAY -> "понедельник"
        DayOfWeek.TUESDAY -> "вторник"
        DayOfWeek.WEDNESDAY -> "среда"
        DayOfWeek.THURSDAY -> "четверг"
        DayOfWeek.FRIDAY -> "пятница"
        DayOfWeek.SATURDAY -> "суббота"
        DayOfWeek.SUNDAY -> "воскресенье"
    }
}
