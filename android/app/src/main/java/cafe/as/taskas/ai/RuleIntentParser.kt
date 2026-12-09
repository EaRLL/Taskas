package cafe.`as`.taskas.ai

import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * Детерминированный разбор голосовых команд без LLM.
 *
 * Задача — за миллисекунды закрыть типовые формулировки («создай задачу…»,
 * «напомни завтра…», «покажи просроченные», «есть ли задачи на 28 февраля
 * 2026?») и вернуть `null`, когда фраза слишком свободная: тогда вызывающий
 * код идёт в локальную модель.
 *
 * Важные решения:
 * - Регулярки не используют `\b`: в Java он по умолчанию ASCII и не видит
 *   границ кириллических слов. Вместо него — lookaround по `\p{L}\p{N}_`.
 * - Слова «сегодня/завтра/послезавтра» вырезаются из текста задачи, а время
 *   («в 15:30») остаётся в тексте: UI показывает его как часть формулировки,
 *   но при этом получает и структурное поле [VoiceIntent.CreateTask.time].
 * - Дата без года, которая уже прошла, переносится на следующий год —
 *   «28 февраля» в ноябре означает ближайший февраль.
 */
internal object RuleIntentParser {

    /**
     * Начало даты: граница слова плюс необязательный предлог, чтобы вырезать
     * «на 28 февраля» целиком, а не оставлять висящее «на».
     */
    private const val DATE_PREFIX = """(?<![\p{L}\p{N}_])(?:(?:на|к|до|с|во)\s+)?"""

    private const val PUNCTUATION = ",.;:!?—–"

    private val STOP_WORDS = setOf(
        "пожалуйста", "please", "спасибо", "thanks", "задачу", "задача", "задание"
    )

    /**
     * Прошедшее время / повелительное наклонение → инфинитив.
     * Нужно для фраз «чтобы я сходил…», «сходи в магазин»: в задаче должно быть
     * «Сходить в магазин».
     */
    private val VERB_TO_INFINITIVE = mapOf(
        "сходил" to "Сходить", "сходила" to "Сходить", "сходили" to "Сходить",
        "сходи" to "Сходить",
        "пошел" to "Пойти", "пошла" to "Пойти", "пошли" to "Пойти",
        "поехал" to "Поехать", "поехала" to "Поехать", "поехали" to "Поехать",
        "съездил" to "Съездить", "съездила" to "Съездить", "съездили" to "Съездить",
        "купил" to "Купить", "купила" to "Купить", "купили" to "Купить", "купи" to "Купить",
        "позвонил" to "Позвонить", "позвонила" to "Позвонить",
        "позвонили" to "Позвонить", "позвони" to "Позвонить",
        "сделал" to "Сделать", "сделала" to "Сделать", "сделали" to "Сделать",
        "сделай" to "Сделать",
        "проверил" to "Проверить", "проверила" to "Проверить",
        "проверили" to "Проверить", "проверь" to "Проверить",
        "написал" to "Написать", "написала" to "Написать",
        "написали" to "Написать", "напиши" to "Написать",
        "оплатил" to "Оплатить", "оплатила" to "Оплатить",
        "оплатили" to "Оплатить", "оплати" to "Оплатить",
        "заплатил" to "Заплатить", "заплатила" to "Заплатить",
        "заплатили" to "Заплатить", "заплати" to "Заплатить",
        "забрал" to "Забрать", "забрала" to "Забрать", "забрали" to "Забрать",
        "забери" to "Забрать",
        "отправил" to "Отправить", "отправила" to "Отправить",
        "отправили" to "Отправить", "отправь" to "Отправить",
        "встретился" to "Встретиться", "встретилась" to "Встретиться",
        "встретились" to "Встретиться",
        "посмотрел" to "Посмотреть", "посмотрела" to "Посмотреть",
        "посмотрели" to "Посмотреть", "посмотри" to "Посмотреть",
        "заказал" to "Заказать", "заказала" to "Заказать",
        "заказали" to "Заказать", "закажи" to "Заказать",
        "поговорил" to "Поговорить", "поговорила" to "Поговорить",
        "поговорили" to "Поговорить", "поговори" to "Поговорить",
        "убрал" to "Убрать", "убрала" to "Убрать", "убрали" to "Убрать",
        "убери" to "Убрать",
        "приготовил" to "Приготовить", "приготовила" to "Приготовить",
        "приготовили" to "Приготовить", "приготовь" to "Приготовить",
        "прочитал" to "Прочитать", "прочитала" to "Прочитать",
        "прочитали" to "Прочитать", "прочитай" to "Прочитать",
        "записал" to "Записать", "записала" to "Записать",
        "записали" to "Записать", "запиши" to "Записать",
        "выбрал" to "Выбрать", "выбрала" to "Выбрать", "выбрали" to "Выбрать",
        "выбери" to "Выбрать",
        "решил" to "Решить", "решила" to "Решить", "решили" to "Решить",
        "выяснил" to "Выяснить", "выяснила" to "Выяснить",
        "выяснили" to "Выяснить", "выясни" to "Выяснить",
        "узнал" to "Узнать", "узнала" to "Узнать", "узнали" to "Узнать",
        "узнай" to "Узнать",
        "нашел" to "Найти", "нашла" to "Найти", "нашли" to "Найти",
        "найди" to "Найти",
        "пришел" to "Прийти", "пришла" to "Прийти", "пришли" to "Прийти",
        "отвез" to "Отвезти", "отвезла" to "Отвезти", "отвезли" to "Отвезти",
        "отвези" to "Отвезти",
        "начал" to "Начать", "начала" to "Начать", "начали" to "Начать",
        "закончил" to "Закончить", "закончила" to "Закончить",
        "закончили" to "Закончить", "закончи" to "Закончить",
        "продлил" to "Продлить", "продлила" to "Продлить",
        "продлили" to "Продлить", "продли" to "Продлить",
        "выключил" to "Выключить", "выключила" to "Выключить",
        "выключили" to "Выключить", "выключи" to "Выключить",
        "включил" to "Включить", "включила" to "Включить",
        "включили" to "Включить", "включи" to "Включить",
        "постирал" to "Постирать", "постирала" to "Постирать",
        "постирали" to "Постирать", "постирай" to "Постирать",
        "помыл" to "Помыть", "помыла" to "Помыть", "помыли" to "Помыть",
        "помой" to "Помыть",
        "полил" to "Полить", "полила" to "Полить", "полили" to "Полить",
        "полей" to "Полить",
        "покормил" to "Покормить", "покормила" to "Покормить",
        "покормили" to "Покормить", "покорми" to "Покормить",
        "погладил" to "Погладить", "погладила" to "Погладить",
        "погладили" to "Погладить", "погладь" to "Погладить",
        "отменил" to "Отменить", "отменила" to "Отменить",
        "отменили" to "Отменить", "отмени" to "Отменить",
        "перенес" to "Перенести", "перенесла" to "Перенести",
        "перенесли" to "Перенести", "перенеси" to "Перенести",
        "вернул" to "Вернуть", "вернула" to "Вернуть",
        "вернули" to "Вернуть", "верни" to "Вернуть",
        "навестил" to "Навестить", "навестила" to "Навестить",
        "навестили" to "Навестить", "навести" to "Навестить",
        "забронировал" to "Забронировать", "забронировала" to "Забронировать",
        "забронировали" to "Забронировать", "забронируй" to "Забронировать",
        "оформил" to "Оформить", "оформила" to "Оформить",
        "оформили" to "Оформить", "оформи" to "Оформить",
        "сдал" to "Сдать", "сдала" to "Сдать", "сдали" to "Сдать", "сдай" to "Сдать",
        "записался" to "Записаться", "записалась" to "Записаться",
        "записались" to "Записаться",
        "починил" to "Починить", "починила" to "Починить",
        "починили" to "Починить", "почини" to "Починить"
    )

    // --- команды ---------------------------------------------------------

    /** «Создай (мне) (новую) задачу…», «напомни…», «запиши…». */
    private val CREATE_START = Regex(
        """^(?:а\s+|ну\s+|пожалуйста[,\s]+)*(?:(?:можешь|можете|не\s+мог\s+бы|не\s+могли\s+бы|давай|давайте)\s+)?""" +
            """(?:создай(?:те)?|создать|добавь(?:те)?|добавить|заведи(?:те)?|завести|запиши(?:те)?|записать|""" +
            """поставь(?:те)?|поставить|сделай(?:те)?|сделать|напомни(?:те)?|напомнить)""" +
            """(?:[\s,]+(?:мне|нам|для\s+меня))?""" +
            """(?:[\s,]+(?:пожалуйста|please))?""" +
            """(?:[\s,]+(?:новую|новый|ещ[её]\s+одну|одну))?""" +
            """(?:[\s,]+(?:задачу|задание))?""" +
            """(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /** «Add task…», «Remind me to…», «Create a task…». */
    private val CREATE_START_EN = Regex(
        """^(?:please[,\s]+)?(?:(?:can|could)\s+you\s+)?""" +
            """(?:(?:create|add|make|set)\s+(?:a\s+|an\s+|new\s+)*(?:task|reminder)|""" +
            """remind\s+me(?:\s+to)?|remind(?:\s+me)?)""" +
            """(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /** «Покажи/открой/перейди…» → открыть фильтр или календарь. */
    private val OPEN_START = Regex(
        """^(?:а\s+|ну\s+|пожалуйста[,\s]+)*(?:(?:можешь|можете)\s+)?""" +
            """(?:покажи(?:те)?|показать|открой(?:те)?|открыть|перейди(?:те)?|перейти|открывай(?:те)?|""" +
            """show|open|switch\s+to|go\s+to)""" +
            """(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /** «Какие/что/сколько/есть ли/у меня…» → вопрос о задачах. */
    private val QUERY_START = Regex(
        """^(?:а\s+|ну\s+|пожалуйста[,\s]+)*(?:какие|каких|какое|что|сколько|есть(?:\s+ли)?|""" +
            """у\s+меня(?:\s+есть)?|what|which|how\s+many|do\s+i\s+have|are\s+there|any)""" +
            """(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    // --- поиск по задачам -------------------------------------------------

    /** Глаголы поиска: «поищи», «найди», «find»… */
    private val SEARCH_VERB = Regex(
        """(?<![\p{L}\p{N}_])(?:поищи(?:те)?|поискать|ищи(?:те)?|искать|найди(?:те)?|найти|""" +
            """search|find|look\s+for)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /** «Поиск …» в начале фразы — существительное, тоже команда поиска. */
    private val SEARCH_NOUN_START = Regex(
        """^(?:а\s+|ну\s+|пожалуйста[,\s]+)*(?:поиск|search)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /** Явные поисковые маркеры: «по задачам», «в поиске», «что касается»… */
    private val SEARCH_MARKER = Regex(
        """(?<![\p{L}\p{N}_])(?:по\s+задачам|в\s+задачах|среди\s+задач|в\s+поиске|по\s+тексту|""" +
            """все[,\s]+что\s+касается|всё[,\s]+что\s+касается|все\s+про|всё\s+про|все\s+об|всё\s+об|""" +
            """hashtag|label|пометк|tag)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /** «по метке ПСК» / STT «пометки ПСК» → @ПСК. */
    private val LABEL_MARKER = Regex(
        """(?<![\p{L}\p{N}_])(?:по\s*)?(?:пометк[а-яё]*|метк[а-яё]*|label|tag)\s*[:#@]?\s*(.+)$""",
        RegexOption.IGNORE_CASE
    )

    /** «по хештегу февраль» → #февраль. */
    private val HASHTAG_MARKER = Regex(
        """(?<![\p{L}\p{N}_])(?:по\s+)?(?:х[еэ]штег[а-яё]*|hashtag)\s*[:#@]?\s*(.+)$""",
        RegexOption.IGNORE_CASE
    )

    /** Служебные слова, которые не должны попасть в строку поиска. */
    private val SEARCH_FILLER = Regex(
        """(?<![\p{L}\p{N}_])(?:все|всё|задачи|задачу|задач|задачам|задачах|что|касается|про|""" +
            """об|обо|о|насч[её]т|пожалуйста|мне|в|по|среди|for)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /** Сложные обороты («где упоминаются», «что связано») лучше отдать модели. */
    private val SEARCH_RELATIVE = Regex(
        """(?<![\p{L}\p{N}_])(?:где|котор[а-яё]*|упомин[а-яё]*|связан[а-яё]*|""" +
            """относящ[а-яё]*|речь\s+ид[её]т)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val SEARCH_VERB_STRIP = Regex(
        """^(?:\s*(?:а|ну|пожалуйста|мне)\s*,?\s*)*\s*""" +
            """(?:поищи(?:те)?|поискать|поиск|ищи(?:те)?|искать|найди(?:те)?|найти|""" +
            """search|find|look\s+for)\s*""",
        RegexOption.IGNORE_CASE
    )

    // --- словари ---------------------------------------------------------

    private val TASK_CONTEXT = Regex(
        """(?<![\p{L}\p{N}_])(?:задач[а-я]*|задани[а-я]*|дел(?:о|а|у|ом|е)?|напомин[а-я]*|""" +
            """календар[а-я]*|план[а-я]*|tasks?|to-?dos?|reminders?|calendar|items?)""" +
            """(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val OVERDUE_WORD = Regex(
        """(?<![\p{L}\p{N}_])(?:просроч[а-я]*|overdue)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val AFTER_TOMORROW_WORD = Regex(
        """(?<![\p{L}\p{N}_])послезавтра(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val TOMORROW_WORD = Regex(
        """(?<![\p{L}\p{N}_])(?:завтра|tomorrow)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val TODAY_WORD = Regex(
        """(?<![\p{L}\p{N}_])(?:сегодня|today)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    // --- даты ------------------------------------------------------------

    private val RELATIVE_WORD = Regex(
        """(?<![\p{L}\p{N}_])(сегодня|завтра|послезавтра|today|tomorrow)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /**
     * День недели как дата: «в эту пятницу», «на пятницу», «в среду»,
     * «в следующий вторник». Группа 1 — сам день недели.
     */
    private val WEEKDAY_DATE = Regex(
        """(?<![\p{L}\p{N}_])(?:(?:в|во|на|к|до|с)\s+)?""" +
            """(?:(?:эту|этот|эта|этой|ближайш(?:ую|ий|ее|ей)|следующ(?:ую|ий|ее|ей))\s+)?""" +
            """(понедельник|вторник|сред[ауые]?|четверг|пятниц[ауые]?|суббот[ауые]?|""" +
            """воскресень[ея])(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Дата перед командой: «Завтра напомни…», «В пятницу добавь…».
     * Нужна только чтобы найти сам глагол команды в начале оставшейся строки.
     */
    private val LEADING_DATE = Regex(
        """^\s*(?:(?:(?:в|во|на|к|до|с)\s+)?""" +
            """(?:сегодня|завтра|послезавтра|today|tomorrow)|""" +
            """(?:(?:в|во|на|к|до|с)\s+)?""" +
            """(?:(?:эту|этот|эта|этой|ближайш(?:ую|ий|ее|ей)|следующ(?:ую|ий|ее|ей))\s+)?""" +
            """(?:понедельник|вторник|сред[ауые]?|четверг|пятниц[ауые]?|суббот[ауые]?|""" +
            """воскресень[ея]))\s*[,.;:—–-]?\s*""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_DAYS = Regex(
        """(?<![\p{L}\p{N}_])через\s+([0-9]{1,3})\s+(?:день|дня|дней)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_WEEKS = Regex(
        """(?<![\p{L}\p{N}_])через\s+(?:([0-9]{1,3})\s+)?(?:неделю|недели|недель)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_MONTHS = Regex(
        """(?<![\p{L}\p{N}_])через\s+(?:([0-9]{1,3})\s+)?(?:месяц|месяца|месяцев)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val ISO_DATE = Regex(
        """(?<![0-9])([0-9]{4})-([0-9]{2})-([0-9]{2})(?![0-9])"""
    )

    private val NUMERIC_DATE = Regex(
        """(?<![0-9])([0-9]{1,2})[./]([0-9]{1,2})(?:[./]([0-9]{4}))?(?![0-9])"""
    )

    private val MONTH_DATE = Regex(
        """(?<![\p{L}\p{N}_])([0-9]{1,2})\s+""" +
            """(январ[ья]|феврал[ья]|март[а]?|апрел[ья]|ма[йя]|июн[ья]|июл[ья]|август[а]?|""" +
            """сентябр[ья]|октябр[ья]|ноябр[ья]|декабр[ья])""" +
            """(?:\s+([0-9]{4}))?(?:\s+(?:года|год|г\.?))?(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    // --- время -----------------------------------------------------------

    private val CLOCK_TIME = Regex(
        """(?<![\p{L}\p{N}_])(?:в|к|at)\s+([0-9]{1,2})[:.]([0-9]{2})(?![0-9])""",
        RegexOption.IGNORE_CASE
    )

    private val HOUR_TIME = Regex(
        """(?<![\p{L}\p{N}_])(?:в|к|at)\s+([0-9]{1,2})\s*час(?:ов|а)?""" +
            """(?:\s+([0-9]{1,2})\s*минут(?:ы)?)?(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_HALF_HOUR = Regex(
        """(?<![\p{L}\p{N}_])через\s+полчаса(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_HOUR = Regex(
        """(?<![\p{L}\p{N}_])через\s+(?:час|один\s+час)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_HOURS = Regex(
        """(?<![\p{L}\p{N}_])через\s+([0-9]{1,2})\s+час(?:а|ов)?(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_MINUTES = Regex(
        """(?<![\p{L}\p{N}_])через\s+([0-9]{1,2})\s+минут(?:у|ы)?(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    // --- важность --------------------------------------------------------

    private val IMPORTANCE_MARK = Regex(
        """(?<![\p{L}\p{N}_])(?:это\s+)?(?:очень\s+)?(?:важно|срочно|important|urgent)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val IMPORTANCE_PHRASE = Regex(
        """(?<![\p{L}\p{N}_])(?:это\s+)?(?:очень\s+)?важн(?:ая|ый|ое|ые|ую|ого|ому|ым|ых)\s+""" +
            """(?:задач(?:а|у|и|ей)|дел(?:о|а|у|ом|е)|задани(?:е|я|ю|ем))(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    // --- вырезание служебных слов из текста задачи ------------------------

    private val CONNECTOR = Regex(
        """^(?:[,:;\-–—]\s*)?(?:о\s+том[,\s]+что|о\s+том\s+что|про\s+то[,\s]+что|""" +
            """что|чтобы|про|насч[её]т)\s+""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Придаточное цели: «о том, что бы я сходил», «что бы я», «чтобы»,
     * «чтоб», а также типичная ошибка распознавания «что ыб».
     */
    private val PURPOSE_CLAUSE = Regex(
        """(?<![\p{L}\p{N}_])(?:о\s+том[,\s]+)?(?:что(?:\s*(?:бы|ыб))?|чтобы|чтоб)""" +
            """\s*,?\s*(?:я|мы|мне|нам|вы)?\s*""",
        RegexOption.IGNORE_CASE
    )

    /** «Не забыл(а)…» — это просто напоминание, в текст задачи не входит. */
    private val REMINDER_FILLER = Regex(
        """(?<![\p{L}\p{N}_])(?:не\s+)?(?:забыл(?:а|и)?|забыть|забудь(?:те)?)""" +
            """\s+""",
        RegexOption.IGNORE_CASE
    )

    /** «Напомни купить хлеб» → «Купить хлеб». */
    private val LEADING_REMIND_VERB = Regex(
        """(?iu)^(?:напомни(?:те)?|напомнить|напоминаю|напоминаем)\s+"""
    )

    /** Осталось в начале «я сходил…» / «мы сходили…» — убираем местоимение. */
    private val LEADING_PRONOUN = Regex(
        """^(?:я|мы|мне|нам|вы)\s+""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Предложный оборот, который правила оставят существительным:
     * «о звонке Петрову», «про поездку», «по поводу встречи». Такие фразы
     * должен переформулировать глаголом модель. «О том, что…» сюда не входит —
     * это обычное придаточное, которое правила уже чисто вырезают.
     */
    private val NOMINAL_LEAD = Regex(
        """(?:^|[\s,;])(?:о|об|про|насч[её]т|по\s+поводу)\s+""" +
            """(?!том(?![\p{L}\p{N}_])|этом(?![\p{L}\p{N}_])|то(?![\p{L}\p{N}_])|""" +
            """что(?![\p{L}\p{N}_]))""",
        RegexOption.IGNORE_CASE
    )

    private val MODAL = Regex(
        """^(?:мне\s+)?(?:необходимо|нужно|надо|следует|требуется|хочу|хотел(?:а)?(?:\s+бы)?|""" +
            """(?:я\s+)?(?:должен|должна|должно)|i\s+(?:need|want)|need|to)\s+""",
        RegexOption.IGNORE_CASE
    )

    private val POLITE = Regex(
        """(?<![\p{L}\p{N}_])(?:пожалуйста|please)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val RELATIVE_STRIP = Regex(
        DATE_PREFIX + """(?:послезавтра|завтра|сегодня|tomorrow|today)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_DAYS_STRIP = Regex(
        """(?<![\p{L}\p{N}_])через\s+[0-9]{1,3}\s+(?:день|дня|дней)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_WEEKS_STRIP = Regex(
        """(?<![\p{L}\p{N}_])через\s+(?:[0-9]{1,3}\s+)?(?:неделю|недели|недель)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val THROUGH_MONTHS_STRIP = Regex(
        """(?<![\p{L}\p{N}_])через\s+(?:[0-9]{1,3}\s+)?(?:месяц|месяца|месяцев)(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val ISO_STRIP = Regex(
        DATE_PREFIX + """[0-9]{4}-[0-9]{2}-[0-9]{2}(?![0-9])""",
        RegexOption.IGNORE_CASE
    )

    private val MONTH_STRIP = Regex(
        DATE_PREFIX + """[0-9]{1,2}\s+""" +
            """(?:январ[ья]|феврал[ья]|март[а]?|апрел[ья]|ма[йя]|июн[ья]|июл[ья]|август[а]?|""" +
            """сентябр[ья]|октябр[ья]|ноябр[ья]|декабр[ья])""" +
            """(?:\s+[0-9]{4})?(?:\s+(?:года|год|г\.?))?(?![\p{L}\p{N}_])""",
        RegexOption.IGNORE_CASE
    )

    private val NUMERIC_STRIP = Regex(
        DATE_PREFIX + """[0-9]{1,2}[./][0-9]{1,2}(?:[./][0-9]{4})?(?![0-9])""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Разобрать фразу. `null` — сигнал «правила не уверены», нужен LLM.
     */
    /** Убрать дату, стоящую перед командой: «Завтра напомни…» → «напомни…». */
    private fun stripLeadingDatePrefix(text: String): String {
        val match = LEADING_DATE.find(text) ?: return text
        if (match.range.first != 0) return text
        return text.substring(match.range.last + 1).trimStart()
    }

    /**
     * STT часто пишет время через точку («в 15.30»). Приводим его к «15:30»
     * до разбора, иначе NUMERIC_STRIP вырежет время из текста задачи как дату.
     */
    private fun normalizeClockDots(text: String): String =
        Regex(
            """((?<![\p{L}\p{N}_])(?:в|к|at)\s+)([0-9]{1,2})\.([0-9]{2})(?![0-9])""",
            RegexOption.IGNORE_CASE
        ).replace(text) { match ->
            val hour = match.groupValues[2].toIntOrNull()
            val minute = match.groupValues[3].toIntOrNull()
            if (hour != null && minute != null && hour in 0..23 && minute in 0..59) {
                "${match.groupValues[1]}${match.groupValues[2]}:${match.groupValues[3]}"
            } else {
                match.value
            }
        }

    fun parse(text: String, today: LocalDate, now: LocalTime): VoiceIntent? {
        val raw = normalizeClockDots(text.trim())
        if (raw.isEmpty()) return null
        val lower = normalize(raw)
        // «Завтра напомни…», «В пятницу добавь…»: дата стоит до глагола.
        val commandText = stripLeadingDatePrefix(raw)

        // Поиск проверяем до create/open/query: «поищи по задачам…» — это
        // отдельное действие, а не создание задачи и не фильтр по дате.
        parseSearch(raw)?.let { return it }

        if (CREATE_START.containsMatchIn(commandText) ||
            CREATE_START_EN.containsMatchIn(commandText)
        ) {
            return parseCreate(raw, lower, today, now)
        }

        val open = OPEN_START.containsMatchIn(commandText)
        val query = QUERY_START.containsMatchIn(commandText) || raw.endsWith("?")
        if (!open && !query) return null
        if (!hasTaskContext(lower)) return null

        val (filter, date) = resolveFilter(lower, today)
        return if (open) {
            VoiceIntent.OpenFilter(filter, date)
        } else {
            VoiceIntent.QueryTasks(filter, date)
        }
    }

    /**
     * Разбор только даты из произвольной строки (нужен и LLM-парсеру, если
     * модель вернула дату не в ISO-формате).
     */
    internal fun parseDateText(text: String, today: LocalDate): LocalDate? =
        extractDate(text, today)

    // --- поиск ------------------------------------------------------------

    /**
     * Поиск по задачам в свободной формулировке.
     *
     * Поддерживает три формы, которые важны для поиска:
     * - метка → `@ПСК` («поищи по задачам все по метке ПСК»);
     * - хештег → `#февраль` («поиск по хештегу февраль»);
     * - произвольный текст («найди в поиске все что касается жалюзи»).
     *
     * `null` — сигнал «правила не уверены»: фразу разберёт модель.
     */
    private fun parseSearch(raw: String): VoiceIntent? {
        LABEL_MARKER.find(raw)?.let { match ->
            val value = cleanSearchValue(match.groupValues[1])
            if (value.isNotEmpty()) {
                val query = if (value.startsWith("@") || value.startsWith("#")) {
                    value
                } else {
                    "@$value"
                }
                return VoiceIntent.SearchTasks(query)
            }
        }
        HASHTAG_MARKER.find(raw)?.let { match ->
            val value = cleanSearchValue(match.groupValues[1]).trimStart('#', '@')
            if (value.isNotEmpty()) return VoiceIntent.SearchTasks("#$value")
        }

        val hasVerb = SEARCH_VERB.containsMatchIn(raw)
        val hasNoun = SEARCH_NOUN_START.containsMatchIn(raw)
        if (!hasVerb && !hasNoun) return null
        // «найди всё, где упоминаются жалюзи» — свободная формулировка,
        // которую лучше разберёт модель, а не наивная вырезка слов.
        if (hasVerb && !SEARCH_MARKER.containsMatchIn(raw) &&
            SEARCH_RELATIVE.containsMatchIn(raw)
        ) {
            return null
        }
        // «найди задачи на завтра» — это фильтр/вопрос, а не поиск по тексту.
        if (!SEARCH_MARKER.containsMatchIn(raw) && hasDateOrFilter(raw)) return null

        var text = SEARCH_VERB_STRIP.replaceFirst(raw, " ")
        text = SEARCH_MARKER.replace(text, " ")
        text = SEARCH_FILLER.replace(text, " ")
        text = text.replace(Regex("""\s+"""), " ").trim()
        text = text.trim('"', '«', '»', ',', ';', ':', '.', '!', '?', '—', '–', '-').trim()
        if (text.isEmpty() || text.equals("null", ignoreCase = true)) return null
        return VoiceIntent.SearchTasks(text)
    }

    /** Снять кавычки/пунктуацию по краям поисковой фразы. */
    private fun cleanSearchValue(value: String): String =
        value.trim().trim('"', '«', '»', ',', ';', ':', '.', '!', '?', '—', '–', '-').trim()

    private fun hasDateOrFilter(text: String): Boolean =
        RELATIVE_WORD.containsMatchIn(text) ||
            THROUGH_DAYS.containsMatchIn(text) ||
            THROUGH_WEEKS.containsMatchIn(text) ||
            THROUGH_MONTHS.containsMatchIn(text) ||
            MONTH_DATE.containsMatchIn(text) ||
            ISO_DATE.containsMatchIn(text) ||
            NUMERIC_DATE.containsMatchIn(text) ||
            OVERDUE_WORD.containsMatchIn(text)

    // --- создание задачи --------------------------------------------------

    private fun parseCreate(
        raw: String,
        lower: String,
        today: LocalDate,
        now: LocalTime
    ): VoiceIntent? {
        val important = isImportant(lower)
        var dueDate = extractDate(lower, today)
        var time = parseClockTime(lower)

        // Относительное время («через 2 часа») осмысленно только без явной
        // даты: иначе непонятно, к какому дню его прикладывать.
        if (time == null && dueDate == null) {
            val relative = parseRelativeTime(lower, today, now)
            if (relative != null) {
                time = relative.time
                dueDate = relative.date
            }
        }

        val content = extractTaskText(raw) ?: return null
        // Модель нужна только если канонизатор не смог получить инфинитив
        // (например, «об изменении проекта» без словаря действий).
        val needsLlm = !startsWithInfinitive(content)
        return VoiceIntent.CreateTask(
            text = content,
            important = important,
            dueDate = dueDate,
            time = time,
            needsLlm = needsLlm
        )
    }

    private fun extractTaskText(raw: String): String? {
        var content = raw
        // Дату вырезаем до глагола команды: «Завтра напомни…» иначе начнёт
        // с «Завтра», а CREATE_START ищет глагол в начале строки.
        content = stripDatePhrases(content).trimStart()
        content = CREATE_START.replaceFirst(content, "")
        content = CREATE_START_EN.replaceFirst(content, "")
        // «на эту пятницу, что бы я сходил…»: сначала убираем придаточное,
        // иначе CONNECTOR съест только «что» и оставит «бы я сходил».
        content = PURPOSE_CLAUSE.replace(content, " ")
        content = REMINDER_FILLER.replace(content, " ")
        content = stripConnectors(content)
        content = stripModals(content)
        content = LEADING_PRONOUN.replace(content, " ")
        content = IMPORTANCE_PHRASE.replace(content, " ")
        content = IMPORTANCE_MARK.replace(content, " ")
        content = POLITE.replace(content, " ")
        content = normalizeTaskVerb(content)

        val finalized = finalizeTaskText(content) ?: return null
        if (finalized.lowercase() in STOP_WORDS) return null
        return finalized
    }

    /** «Сходил в магазин» / «сходи в магазин» → «Сходить в магазин». */
    private fun normalizeTaskVerb(text: String): String {
        val trimmed = text.trimStart { it.isWhitespace() || it in PUNCTUATION }
        if (trimmed.isEmpty()) return trimmed
        val firstEnd = trimmed.indexOfFirst { it.isWhitespace() }
        val first = if (firstEnd < 0) trimmed else trimmed.substring(0, firstEnd)
        val rest = if (firstEnd < 0) "" else trimmed.substring(firstEnd).trimStart()
        val key = first
            .trim('"', '«', '»', ',', ';', ':', '.', '!', '?', '—', '–', '-')
            .lowercase()
            .replace('ё', 'е')
        val infinitive = VERB_TO_INFINITIVE[key] ?: return trimmed
        return if (rest.isEmpty()) infinitive else "$infinitive $rest"
    }

    private fun stripDatePhrases(text: String): String {
        var result = WEEKDAY_DATE.replace(text, " ")
        result = RELATIVE_STRIP.replace(result, " ")
        result = THROUGH_DAYS_STRIP.replace(result, " ")
        result = THROUGH_WEEKS_STRIP.replace(result, " ")
        result = THROUGH_MONTHS_STRIP.replace(result, " ")
        result = ISO_STRIP.replace(result, " ")
        result = MONTH_STRIP.replace(result, " ")
        result = NUMERIC_STRIP.replace(result, " ")
        return result
    }

    private fun stripConnectors(text: String): String {
        var result = text.trimStart()
        repeat(3) {
            val next = CONNECTOR.replaceFirst(result, "")
            if (next == result) return result
            result = next.trimStart()
        }
        return result
    }

    private fun stripModals(text: String): String {
        var result = text.trimStart()
        repeat(3) {
            val next = MODAL.replaceFirst(result, "")
            if (next == result) return result
            result = next.trimStart()
        }
        return result
    }

    private fun finalizeTaskText(value: String): String? {
        var text = value.replace(Regex("""\s+"""), " ").trim()
        text = text.trim { it.isWhitespace() || it in PUNCTUATION }
        if (text.isEmpty()) return null
        val first = text[0]
        if (first.isLetter() && first.isLowerCase()) {
            text = first.uppercaseChar() + text.substring(1)
        }
        return text
    }

    // --- фильтры ----------------------------------------------------------

    private fun resolveFilter(
        text: String,
        today: LocalDate
    ): Pair<VoiceFilter, LocalDate?> {
        if (OVERDUE_WORD.containsMatchIn(text)) {
            return VoiceFilter.OVERDUE to null
        }
        if (AFTER_TOMORROW_WORD.containsMatchIn(text)) {
            return VoiceFilter.DATE to today.plusDays(2)
        }
        if (TOMORROW_WORD.containsMatchIn(text)) {
            return VoiceFilter.TOMORROW to null
        }
        if (TODAY_WORD.containsMatchIn(text)) {
            return VoiceFilter.TODAY to null
        }
        val date = extractDate(text, today)
        if (date != null) return VoiceFilter.DATE to date
        // Без даты «покажи задачи» трактуем как «сегодня»: это фильтр по
        // умолчанию на главном экране.
        return VoiceFilter.TODAY to null
    }

    private fun hasTaskContext(text: String): Boolean =
        TASK_CONTEXT.containsMatchIn(text) ||
            RELATIVE_WORD.containsMatchIn(text) ||
            WEEKDAY_DATE.containsMatchIn(text) ||
            THROUGH_DAYS.containsMatchIn(text) ||
            THROUGH_WEEKS.containsMatchIn(text) ||
            THROUGH_MONTHS.containsMatchIn(text) ||
            MONTH_DATE.containsMatchIn(text) ||
            ISO_DATE.containsMatchIn(text) ||
            NUMERIC_DATE.containsMatchIn(text) ||
            OVERDUE_WORD.containsMatchIn(text)

    // --- даты и время -----------------------------------------------------

    private fun extractDate(text: String, today: LocalDate): LocalDate? {
        RELATIVE_WORD.find(text)?.let { match ->
            relativeDate(match.groupValues[1], today)?.let { return it }
        }
        WEEKDAY_DATE.find(text)?.let { match ->
            val date = weekdayDate(match.groupValues[1], today) ?: return@let
            return if (match.value.contains("следующ", ignoreCase = true)) {
                date.plusWeeks(1)
            } else {
                date
            }
        }
        THROUGH_DAYS.find(text)?.let { match ->
            val days = match.groupValues[1].toIntOrNull() ?: return@let
            return today.plusDays(days.toLong())
        }
        THROUGH_WEEKS.find(text)?.let { match ->
            val weeks = match.groupValues[1].ifEmpty { "1" }.toIntOrNull() ?: return@let
            return today.plusWeeks(weeks.toLong())
        }
        THROUGH_MONTHS.find(text)?.let { match ->
            val months = match.groupValues[1].ifEmpty { "1" }.toIntOrNull() ?: return@let
            return today.plusMonths(months.toLong())
        }
        ISO_DATE.find(text)?.let { match ->
            return resolveDate(
                day = match.groupValues[3].toIntOrNull() ?: return@let,
                month = match.groupValues[2].toIntOrNull() ?: return@let,
                year = match.groupValues[1].toIntOrNull(),
                today = today
            )
        }
        NUMERIC_DATE.find(text)?.let { match ->
            return resolveDate(
                day = match.groupValues[1].toIntOrNull() ?: return@let,
                month = match.groupValues[2].toIntOrNull() ?: return@let,
                year = match.groupValues[3].toIntOrNull(),
                today = today
            )
        }
        MONTH_DATE.find(text)?.let { match ->
            return resolveDate(
                day = match.groupValues[1].toIntOrNull() ?: return@let,
                month = monthNumber(match.groupValues[2]) ?: return@let,
                year = match.groupValues[3].toIntOrNull(),
                today = today
            )
        }
        return null
    }

    private fun relativeDate(word: String, today: LocalDate): LocalDate? =
        when (word.lowercase()) {
            "сегодня", "today" -> today
            "завтра", "tomorrow" -> today.plusDays(1)
            "послезавтра" -> today.plusDays(2)
            else -> null
        }

    /**
     * «в эту пятницу» / «в среду» — ближайший такой день недели, включая
     * сегодняшний (если сегодня пятница, «в эту пятницу» = сегодня).
     */
    private fun weekdayDate(token: String, today: LocalDate): LocalDate? {
        val word = token.lowercase().replace('ё', 'е')
        val target = when {
            word.startsWith("понедель") -> DayOfWeek.MONDAY
            word.startsWith("вторник") -> DayOfWeek.TUESDAY
            word.startsWith("сред") -> DayOfWeek.WEDNESDAY
            word.startsWith("четверг") -> DayOfWeek.THURSDAY
            word.startsWith("пятниц") -> DayOfWeek.FRIDAY
            word.startsWith("суббот") -> DayOfWeek.SATURDAY
            word.startsWith("воскресен") -> DayOfWeek.SUNDAY
            else -> return null
        }
        val delta = (target.value - today.dayOfWeek.value + 7) % 7
        return today.plusDays(delta.toLong())
    }

    /**
     * Дата месяцем/днём. Без года: если дата уже прошла — следующий год.
     * Невалидные числа (31 февраля) и года вне 1900..2100 отбрасываются.
     */
    private fun resolveDate(day: Int, month: Int, year: Int?, today: LocalDate): LocalDate? {
        if (month !in 1..12 || day !in 1..31) return null
        if (year != null && year !in 1900..2100) return null
        return try {
            if (year != null) {
                LocalDate.of(year, month, day)
            } else {
                val candidate = LocalDate.of(today.year, month, day)
                if (candidate.isBefore(today)) {
                    LocalDate.of(today.year + 1, month, day)
                } else {
                    candidate
                }
            }
        } catch (e: DateTimeException) {
            null
        }
    }

    private fun monthNumber(token: String): Int? {
        val word = token.lowercase()
        return when {
            word.startsWith("январ") -> 1
            word.startsWith("феврал") -> 2
            word.startsWith("март") -> 3
            word.startsWith("апрел") -> 4
            word == "май" || word == "мая" -> 5
            word.startsWith("июн") -> 6
            word.startsWith("июл") -> 7
            word.startsWith("август") -> 8
            word.startsWith("сентябр") -> 9
            word.startsWith("октябр") -> 10
            word.startsWith("ноябр") -> 11
            word.startsWith("декабр") -> 12
            else -> null
        }
    }

    private fun parseClockTime(text: String): LocalTime? {
        CLOCK_TIME.find(text)?.let { match ->
            val hour = match.groupValues[1].toIntOrNull() ?: return@let
            val minute = match.groupValues[2].toIntOrNull() ?: return@let
            return localTimeOrNull(hour, minute)
        }
        HOUR_TIME.find(text)?.let { match ->
            val hour = match.groupValues[1].toIntOrNull() ?: return@let
            val minute = match.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return@let
            return localTimeOrNull(hour, minute)
        }
        return null
    }

    private fun localTimeOrNull(hour: Int, minute: Int): LocalTime? =
        try {
            LocalTime.of(hour, minute)
        } catch (e: DateTimeException) {
            null
        }

    private data class RelativeMoment(val date: LocalDate, val time: LocalTime)

    private fun parseRelativeTime(
        text: String,
        today: LocalDate,
        now: LocalTime
    ): RelativeMoment? {
        val base = LocalDateTime.of(today, now)
        val shifted: LocalDateTime = when {
            THROUGH_HALF_HOUR.containsMatchIn(text) -> base.plusMinutes(30)
            THROUGH_HOUR.containsMatchIn(text) -> base.plusHours(1)
            else -> {
                val hoursMatch = THROUGH_HOURS.find(text)
                if (hoursMatch != null) {
                    val hours = hoursMatch.groupValues[1].toIntOrNull() ?: return null
                    if (hours !in 1..24) return null
                    base.plusHours(hours.toLong())
                } else {
                    val minutesMatch = THROUGH_MINUTES.find(text)
                    if (minutesMatch == null) return null
                    val minutes = minutesMatch.groupValues[1].toIntOrNull() ?: return null
                    if (minutes !in 1..1440) return null
                    base.plusMinutes(minutes.toLong())
                }
            }
        }
        return RelativeMoment(shifted.toLocalDate(), shifted.toLocalTime())
    }

    // --- мелочи -----------------------------------------------------------

    private fun normalize(text: String): String =
        text.lowercase()
            .replace('ё', 'е')
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun isImportant(text: String): Boolean =
        IMPORTANCE_MARK.containsMatchIn(text) || IMPORTANCE_PHRASE.containsMatchIn(text)

    // --- API для банка шаблонов ------------------------------------------

    internal fun parseDatePublic(text: String, today: LocalDate): LocalDate? =
        extractDate(normalize(text), today)

    internal fun parseClockPublic(text: String): LocalTime? =
        parseClockTime(normalize(text))

    internal fun parseRelativePublic(
        text: String,
        today: LocalDate,
        now: LocalTime
    ): Pair<LocalDate, LocalTime>? =
        parseRelativeTime(normalize(text), today, now)?.let { it.date to it.time }

    /** Убрать из текста все даты/время/относительные длительности. */
    internal fun stripTemporalPhrases(text: String): String {
        var result = stripDatePhrases(text)
        result = THROUGH_HALF_HOUR.replace(result, " ")
        result = THROUGH_HOUR.replace(result, " ")
        result = THROUGH_HOURS.replace(result, " ")
        result = THROUGH_MINUTES.replace(result, " ")
        result = CLOCK_TIME.replace(result, " ")
        result = HOUR_TIME.replace(result, " ")
        return result
    }

    /** Нормализовать действие: инфинитив, без «чтобы я», дат и служебных слов. */
    internal fun canonicalizeAction(raw: String): String? {
        val earlyNominal = NominalActionNormalizer.normalize(
            REMINDER_FILLER.replace(stripTemporalPhrases(raw), " ")
        )
        if (!earlyNominal.isNullOrBlank()) return earlyNominal

        var content = PURPOSE_CLAUSE.replace(stripTemporalPhrases(raw), " ")
        content = REMINDER_FILLER.replace(content, " ")
        content = LEADING_REMIND_VERB.replace(content, " ")
        content = stripConnectors(content)
        content = stripModals(content)
        content = LEADING_PRONOUN.replace(content, " ")
        content = IMPORTANCE_PHRASE.replace(content, " ")
        content = IMPORTANCE_MARK.replace(content, " ")
        content = POLITE.replace(content, " ")
        content = normalizeTaskVerb(content)
        val finalized = finalizeTaskText(content) ?: return null
        return NominalActionNormalizer.normalize(finalized) ?: finalized
    }

    /**
     * То же, но без вырезания времени/дат: для текста, который уже вернула
     * модель, время должно остаться в формулировке.
     */
    internal fun normalizeActionTextKeepTemporal(raw: String): String? {
        val earlyNominal = NominalActionNormalizer.normalize(raw)
        if (!earlyNominal.isNullOrBlank()) return earlyNominal

        var content = PURPOSE_CLAUSE.replace(raw, " ")
        content = REMINDER_FILLER.replace(content, " ")
        content = LEADING_REMIND_VERB.replace(content, " ")
        content = stripConnectors(content)
        content = stripModals(content)
        content = LEADING_PRONOUN.replace(content, " ")
        content = IMPORTANCE_PHRASE.replace(content, " ")
        content = IMPORTANCE_MARK.replace(content, " ")
        content = POLITE.replace(content, " ")
        content = normalizeTaskVerb(content)
        val finalized = finalizeTaskText(content) ?: return null
        return NominalActionNormalizer.normalize(finalized) ?: finalized
    }

    internal fun startsWithInfinitive(text: String): Boolean {
        val first = text.trim().substringBefore(' ').lowercase().replace('ё', 'е')
        return first.length >= 4 && (
            first.endsWith("ть") || first.endsWith("ться") || first.endsWith("чь")
            )
    }

    internal fun isImportantPublic(text: String): Boolean = isImportant(normalize(text))
}
