package cafe.`as`.taskas.ai

/**
 * Стартовое наполнение банка шаблонов.
 *
 * Это не список фраз, а набор грамматик: глаголы команд, даты, время,
 * длительности, метки/хештеги и переменная часть действия. Шаблоны
 * компилируются в регулярки один раз при загрузке банка.
 */
object CommandTemplates {

    val builtIn: List<CommandTemplate> = listOf(
        // --- создание задачи ---------------------------------------------
        CommandTemplate(
            code = "create_base",
            name = "Создать задачу: напомни/создай/добавь/запиши/поставь…",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "[{date}] [пожалуйста] {create_verb} [мне] [новую] " +
                "[задачу|задание|напоминание] {action}",
            priority = 100
        ),
        CommandTemplate(
            code = "create_modal",
            name = "Мне нужно/надо создать задачу…",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "[мне] нужно|надо создать|добавить|записать|поставить|напомнить " +
                "[новую] [задачу|задание] [{date}] {action}",
            priority = 95
        ),
        CommandTemplate(
            code = "create_english",
            name = "English: remind me / add task / create task…",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "[please] [can you] {create_verb_en} [a] [new] [task|reminder] {action}",
            priority = 90
        ),
        CommandTemplate(
            code = "create_remind_me",
            name = "Напомни мне…",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "напомни [мне] [новую] [задачу|задание] [{date}] [{time}] " +
                "[{duration}] {action}",
            priority = 106
        ),
        CommandTemplate(
            code = "create_dont_forget",
            name = "Не забудь напомнить…",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "не забудь [напомнить] [мне] [{date}] [{time}] [{duration}] {action}",
            priority = 108
        ),
        CommandTemplate(
            code = "create_before_command",
            name = "Дата/время/через N до команды",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "[{date}] [{time}] [{duration}] [мне] [пожалуйста] " +
                "{create_verb} [мне] [новую] [задачу|задание|напоминание] {action}",
            priority = 102
        ),
        CommandTemplate(
            code = "create_date_after",
            name = "Дата/время после команды",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "{create_verb} [мне] [{date}] [{time}] [{duration}] " +
                "[новую] [задачу|задание] {action}",
            priority = 103
        ),
        CommandTemplate(
            code = "create_pronoun",
            name = "Мне напомни/создай…",
            intent = CommandBankIntent.CREATE_TASK,
            pattern = "мне {create_verb} [новую] [задачу|задание] [{date}] {action}",
            priority = 97
        ),

        // --- поиск --------------------------------------------------------
        CommandTemplate(
            code = "search_label",
            name = "Поиск по метке",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} [по задачам] [все] [по] метке|пометки {label}",
            actionMode = "label",
            priority = 120
        ),
        CommandTemplate(
            code = "search_hashtag",
            name = "Поиск по хештегу",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} [по задачам] [все] [по] хештегу|хэштегу {hashtag}",
            actionMode = "hashtag",
            priority = 120
        ),
        CommandTemplate(
            code = "search_hashtag_with_tasks",
            name = "Найди задачи с хештегом…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} [мне] [все] [задачи|задач] [с|по] " +
                "хештегом|хештегу|хештег {hashtag}",
            actionMode = "hashtag",
            priority = 125
        ),
        CommandTemplate(
            code = "search_label_with_tasks",
            name = "Найди задачи с меткой…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} [мне] [все] [задачи|задач] [с|по] " +
                "меткой|метке|метка {label}",
            actionMode = "label",
            priority = 125
        ),
        CommandTemplate(
            code = "search_tasks_query",
            name = "Найди мне все задачи…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} мне [все] [задачи|задач] {query}",
            actionMode = "text",
            priority = 101
        ),
        CommandTemplate(
            code = "search_tasks_all",
            name = "Найди все задачи…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} все [задачи|задач] {query}",
            actionMode = "text",
            priority = 101
        ),
        CommandTemplate(
            code = "search_in_find",
            name = "Найди в поиске…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} в поиске [все] [что касается] {query}",
            actionMode = "text",
            priority = 110
        ),
        CommandTemplate(
            code = "search_tasks_text",
            name = "Поищи по задачам…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} по задачам [все] [про] {query}",
            actionMode = "text",
            priority = 105
        ),
        CommandTemplate(
            code = "search_about_pro",
            name = "Поиск про…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} [все|что-нибудь] про {query}",
            actionMode = "text",
            priority = 112
        ),
        CommandTemplate(
            code = "search_in_tasks",
            name = "Ищи в задачах…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} в задачах [все] {query}",
            actionMode = "text",
            priority = 103
        ),
        CommandTemplate(
            code = "search_among_tasks",
            name = "Ищи среди задач…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} среди задач [все] {query}",
            actionMode = "text",
            priority = 103
        ),
        CommandTemplate(
            code = "search_by_text",
            name = "Поиск по тексту…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "поиск|search по тексту {query}",
            actionMode = "text",
            priority = 102
        ),
        CommandTemplate(
            code = "search_noun",
            name = "Поиск по задачам…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "поиск|search [по задачам] [все] {query}",
            actionMode = "text",
            priority = 100
        ),
        CommandTemplate(
            code = "search_noun_label",
            name = "Поиск по метке",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "поиск|search [по задачам] [по] метке|пометки {label}",
            actionMode = "label",
            priority = 118
        ),
        CommandTemplate(
            code = "search_noun_hashtag",
            name = "Поиск по хештегу",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "поиск|search [по задачам] [по] хештегу|хэштегу {hashtag}",
            actionMode = "hashtag",
            priority = 118
        ),
        CommandTemplate(
            code = "search_about",
            name = "Всё что касается…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "{search_verb} [всё|все] что касается {query}",
            actionMode = "text",
            priority = 108
        ),
        CommandTemplate(
            code = "search_english",
            name = "English search/find…",
            intent = CommandBankIntent.SEARCH_TASKS,
            pattern = "[please] search|find [for] {query}",
            actionMode = "text",
            priority = 60
        ),

        // --- открыть фильтр / календарь ----------------------------------
        CommandTemplate(
            code = "open_date",
            name = "Покажи мои задачи на дату",
            intent = CommandBankIntent.OPEN_FILTER,
            pattern = "{show_verb} [мои] [задачи|задач|задачу] [на|в] {date}",
            actionMode = "date",
            priority = 110
        ),
        CommandTemplate(
            code = "open_date_short",
            name = "Покажи на дату (без слова «задачи»)",
            intent = CommandBankIntent.OPEN_FILTER,
            pattern = "{show_verb} [мои] [задачи] {date}",
            actionMode = "date",
            priority = 100
        ),
        CommandTemplate(
            code = "open_my_date",
            name = "Мои задачи на дату",
            intent = CommandBankIntent.OPEN_FILTER,
            pattern = "мои [задачи|задач] {date}",
            actionMode = "date",
            priority = 95
        ),
        CommandTemplate(
            code = "open_calendar",
            name = "Открой календарь на дату",
            intent = CommandBankIntent.OPEN_FILTER,
            pattern = "{show_verb} календарь [на|в] {date}",
            actionMode = "date",
            priority = 115
        ),
        CommandTemplate(
            code = "open_overdue",
            name = "Покажи просроченные",
            intent = CommandBankIntent.OPEN_FILTER,
            pattern = "{show_verb} просроченные [задачи]",
            actionMode = "overdue",
            priority = 120
        ),
        CommandTemplate(
            code = "open_default",
            name = "Покажи задачи (по умолчанию сегодня)",
            intent = CommandBankIntent.OPEN_FILTER,
            pattern = "{show_verb} [задачи|задач|задачу]",
            actionMode = "today",
            priority = 80
        ),

        // --- вопросы о задачах -------------------------------------------
        CommandTemplate(
            code = "query_date",
            name = "Вопрос о задачах на дату",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "{query_start} [у меня] [задачи|задач|задачу] {date}",
            actionMode = "date",
            priority = 110
        ),
        CommandTemplate(
            code = "query_overdue",
            name = "Вопрос о просроченных",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "{query_start} просроченные [задачи]",
            actionMode = "overdue",
            priority = 120
        ),
        CommandTemplate(
            code = "query_default",
            name = "Вопрос о задачах сегодня",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "{query_start} [у меня] [задачи|задач|задачу]",
            actionMode = "today",
            priority = 90
        ),
        CommandTemplate(
            code = "query_have_date",
            name = "У меня есть задачи на дату?",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "у меня [есть] [задачи|задач] {date}",
            actionMode = "date",
            priority = 105
        ),
        CommandTemplate(
            code = "query_have",
            name = "У меня есть задачи?",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "у меня [есть] [задачи|задач]",
            actionMode = "today",
            priority = 85
        ),
        CommandTemplate(
            code = "query_planned",
            name = "Что запланировано на дату",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "[что] запланировано [у меня] [на|в] {date}",
            actionMode = "date",
            priority = 100
        ),
        CommandTemplate(
            code = "query_cases",
            name = "Какие дела на дату",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "[какие|что] дела [у меня] [на|в] {date}",
            actionMode = "date",
            priority = 98
        ),
        CommandTemplate(
            code = "query_my_date",
            name = "У меня на дату",
            intent = CommandBankIntent.QUERY_TASKS,
            pattern = "у меня [на|в] {date}",
            actionMode = "date",
            priority = 94
        ),
        CommandTemplate(
            code = "open_overdue_what",
            name = "Покажи, что просрочено",
            intent = CommandBankIntent.OPEN_FILTER,
            pattern = "{show_verb} [что] просрочено|просрочены [задачи]",
            actionMode = "overdue",
            priority = 105
        )
    )
}
