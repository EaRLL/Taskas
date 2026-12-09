# Taskas для Android — устройство и функционал

Android-клиент Taskas — мобильное приложение для задач, заметок, календаря,
напоминаний, обмена файлами и голосового ввода. Приложение работает
оффлайн-first: все данные лежат в локальной SQLite, а собственные сетевые
запросы оно делает только к серверу Taskas — для синхронизации и обмена файлами.
При этом голосовой ввод использует системный `SpeechRecognizer`: на части
устройств распознавание речи может обращаться к сети, локально же обрабатывается
уже распознанный текст (разбор команд и LLM). Внешнего облака в клиенте нет:
остались режимы «Оффлайн» и «Сервер Taskas»
([android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt:12](../android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt#L12)).

Документ описывает, как устроен клиент, что он умеет и где это реализовано.
Код не изменялся — все утверждения получены чтением исходников. Серверная
часть описана в [docs/cloud.md](cloud.md), настольный клиент — в
[docs/win.md](win.md); протокол синхронизации у Android и Windows общий.

## Содержание

- [Краткая карточка](#краткая-карточка)
- [Назначение и место в экосистеме](#назначение-и-место-в-экосистеме)
- [Сборка и запуск](#сборка-и-запуск)
- [Архитектура](#архитектура)
- [Локальная база данных и миграция](#локальная-база-данных-и-миграция)
- [Модель задач](#модель-задач)
- [Экран задач и навигация](#экран-задач-и-навигация)
- [Заметки](#заметки)
- [Календарь](#календарь)
- [Метки и хештеги](#метки-и-хештеги)
- [Обмен файлами](#обмен-файлами)
- [Голосовой ИИ-помощник](#голосовой-ии-помощник)
- [Напоминания](#напоминания)
- [PIN и биометрия](#pin-и-биометрия)
- [Синхронизация с сервером](#синхронизация-с-сервером)
- [Безопасность](#безопасность)
- [Совместимость версий и протокола](#совместимость-версий-и-протокола)
- [Ограничения](#ограничения)
- [Карта кода](#карта-кода)
- [Тесты](#тесты)
- [Связанные документы](#связанные-документы)

## Краткая карточка

| Параметр | Значение |
| --- | --- |
| Назначение | мобильный клиент Taskas: задачи, заметки, календарь, напоминания, обмен файлами, голосовой помощник |
| Язык и UI | Kotlin, Activity-based UI на AndroidX/Material3, разметка XML, `ViewBinding` |
| Версия | `versionCode = 22`, `versionName = "2.3.2"` |
| SDK | `compileSdk`/`targetSdk` 35, `minSdk` 26 (Android 8.0+) |
| Сборка | Gradle 9.4.1 (wrapper), AGP 9.2.1, Java 17 |
| Локальные данные | SQLite `filesDir/taskas.db` напрямую через `SQLiteDatabase` (WAL, `synchronous=FULL`), без Room и без шифрования |
| Сеть | только собственный сервер Taskas (OkHttp, HTTP Basic), режимы «Оффлайн»/«Сервер Taskas» |
| Защита | PIN 4–8 цифр (PBKDF2-HMAC-SHA256), биометрия, замок при возврате из фона |
| Дополнительно | локальная LLM (LiteRT-LM) для голосового помощника, WorkManager для напоминаний |

## Назначение и место в экосистеме

Android-клиент — третья реализация одного и того же продукта Taskas: те же
задачи, заметки (Markdown), папки заметок, файлы по 4-значному коду, те же
идентификаторы и тот же протокол `sync.php`. Это видно по общим ключам
настроек и форматам данных:

- настройки хранятся под теми же именами, что у десктопа: `system.sync`,
  `system.theme`, `system.pinHash`, `server.url` и т.п.
  ([android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt:19](../android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt#L19),
  [android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt:41](../android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt#L41));
- идентификатор задачи — та же 19-символьная метка времени `YYYY_MM_DD_HH_MM_SS`
  с суффиксом при коллизии
  ([android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt:13](../android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt#L13),
  [android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt:37](../android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt#L37));
- `modified` задачи — формат десктопа с миллисекундами
  ([android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt:16](../android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt#L16));
- удаления передаются надгробиями `{id, modified}`, как на десктопе
  ([android/app/src/main/java/cafe/as/taskas/data/model/Tombstone.kt:5](../android/app/src/main/java/cafe/as/taskas/data/model/Tombstone.kt#L5));
- синхронизация — с собственным сервером Taskas; прежний облачный режим `1`
  при чтении и миграции приводится к оффлайну `0`
  ([android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt:55](../android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt#L55)).

Оффлайн-first означает: открытие задач, заметок, календаря и настроек не
делает сетевых запросов. Сеть запускается только явно (кнопка синхронизации,
pull-to-refresh, автосинк один раз за процесс) или при действиях «Обмена»,
который в оффлайн-режиме недоступен
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1124](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1124),
[android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:215](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L215)).

## Сборка и запуск

Сборка — обычный Gradle-проект в каталоге `android/`. Версии зависимостей
собраны в одном version-catalog-файле
([android/gradle/libs.versions.toml:2](../android/gradle/libs.versions.toml#L2)).
В `app/build.gradle.kts` объявлен только плагин `com.android.application`
([android/app/build.gradle.kts:1](../android/app/build.gradle.kts#L1)) — отдельного
`kotlin-android` там нет.

1. **Параметры приложения.** `namespace`/`applicationId` — `cafe.as.taskas`,
   `versionCode = 22`, `versionName = "2.3.2"`
   ([android/app/build.gradle.kts:6](../android/app/build.gradle.kts#L6),
   [android/app/build.gradle.kts:13](../android/app/build.gradle.kts#L13)).
2. **SDK и Java.** `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`
   ([android/app/build.gradle.kts:7](../android/app/build.gradle.kts#L7),
   [android/app/build.gradle.kts:11](../android/app/build.gradle.kts#L11),
   [android/app/build.gradle.kts:12](../android/app/build.gradle.kts#L12));
   исходники и байткод — Java 17
   ([android/app/build.gradle.kts:31](../android/app/build.gradle.kts#L31)).
3. **Gradle.** Wrapper скачивает Gradle 9.4.1, AGP — 9.2.1
   ([android/gradle/wrapper/gradle-wrapper.properties:4](../android/gradle/wrapper/gradle-wrapper.properties#L4),
   [android/gradle/libs.versions.toml:4](../android/gradle/libs.versions.toml#L4)).
   Репозитории — Google и Maven Central, без репозиториев проектов
   ([android/settings.gradle.kts:17](../android/settings.gradle.kts#L17)).
4. **Зависимости.** Gson для JSON и протокола, OkHttp для сервера, WorkManager
   для напоминаний, `androidx.biometric` для отпечатка, `litertlm-android` для
   локальной модели, Flexbox для облака тегов, flexmark для Markdown, ZXing
   для QR
   ([android/app/build.gradle.kts:72](../android/app/build.gradle.kts#L72),
   [android/app/build.gradle.kts:78](../android/app/build.gradle.kts#L78),
   [android/app/build.gradle.kts:81](../android/app/build.gradle.kts#L81),
   [android/app/build.gradle.kts:85](../android/app/build.gradle.kts#L85),
   [android/app/build.gradle.kts:88](../android/app/build.gradle.kts#L88),
   [android/app/build.gradle.kts:91](../android/app/build.gradle.kts#L91),
   [android/app/build.gradle.kts:97](../android/app/build.gradle.kts#L97)).
5. **Варианты сборки.** Есть только `debug` и `release`; в release
   `isMinifyEnabled = false`, а правила R8 лежат в `src/main/keepRules/rules.keep`
   (комментарий прямо запрещает включать minify без прогона чек-листа)
   ([android/app/build.gradle.kts:22](../android/app/build.gradle.kts#L22)).
   Debug-вариант добавляет приёмник `DebugCommandReceiver` для тестовых
   голосовых команд
   ([android/app/src/debug/AndroidManifest.xml:5](../android/app/src/debug/AndroidManifest.xml#L5)).
6. **Команды.**

   ```bash
   cd android
   ./gradlew :app:assembleDebug        # debug APK
   ./gradlew :app:testDebugUnitTest    # JVM-тесты (без эмулятора)
   ./gradlew :app:assembleRelease      # release APK (minify выключен)
   ```

   Для запуска нужен Android SDK; его путь берётся из `local.properties`
   (`sdk.dir`), который в репозиторий не коммитится.

## Архитектура

Приложение построено на Activity и слое локальных хранилищ; общего
DI-контейнера нет, хранилища — синглтоны Kotlin (`object`) поверх единой
SQLite-базы.

1. **Точка входа.** `TaskasApp.onCreate` до первого экрана гарантирует
   готовность базы: `TaskasDatabase.ensureReady` выполняет одноразовую
   миграцию legacy-JSON и только потом открывает `taskas.db`
   ([android/app/src/main/java/cafe/as/taskas/TaskasApp.kt:16](../android/app/src/main/java/cafe/as/taskas/TaskasApp.kt#L16),
   [android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt:115](../android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt#L115)).
2. **Пакеты.** `ai/` — разбор голосовых команд и локальная LLM; `data/local/` —
   SQLite, DAO, хранилища, миграция; `data/model/` — модели и слияние;
   `data/server/` — протокол `sync.php` и файловый обмен; `notifications/` —
   планировщик напоминаний; `ui/` — Activity и View; `util/` — даты, хештеги,
   PIN-криптография, QR.
3. **Слои данных.** Activity вызывает `TasksStore`/`NotesStore`/`SettingsStore`;
   те получают singleton-обёртку `TaskasDatabase.get(context)`, а доступ к
   `SQLiteDatabase` идёт через `writableDatabase`/`readableDatabase`; конкретный
   SQL — в DAO
   ([android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt:25](../android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt#L25),
   [android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt:104](../android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt#L104)).
4. **Гонки записи.** Пользовательские сохранения и sync-цикл сериализуются
   `LocalWriteTracker` (реентерабельный lock + счётчик ревизии)
   ([android/app/src/main/java/cafe/as/taskas/data/local/LocalWriteTracker.kt:18](../android/app/src/main/java/cafe/as/taskas/data/local/LocalWriteTracker.kt#L18)).
   Все изменения сущности пишутся в транзакции вместе с outbox-пометкой
   ([android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt:75](../android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt#L75)).
5. **Потоки.** Сетевые и файловые операции — на `Dispatchers.IO`
   ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1151](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1151),
   [android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:243](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L243));
   PBKDF2 для PIN считается на `Dispatchers.Default`
   ([android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:212](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L212)).
   `LocalWriteTracker` сериализует запись и не даёт sync-циклу перезаписать
   файл в момент пользовательского сохранения, но не отменяет LWW-слияние:
   если серверная версия новее, она может заменить локальную. Пометки outbox и
   один повторный цикл уменьшают риск потери, но не гарантируют победу
   локальной правки (см. раздел о синхронизации).

Навигация между экранами и точками входа:

```mermaid
graph TD
    PIN[PinActivity — PIN/биометрия] -->|успешный вход| MAIN[MainActivity — задачи]
    NOTE_SHARE[ShareToTaskActivity — «Поделиться» из других приложений] --> MAIN
    MAIN -->|нижняя навигация| NOTES[NotesActivity — заметки]
    MAIN -->|нижняя навигация| CAL[CalendarActivity — календарь]
    MAIN -->|нижняя навигация| SHARE[ShareActivity — обмен файлами]
    MAIN -->|диалоги| DLG[Быстрая задача / Задача / Настройки]
    MAIN -->|боковое меню| TAGS[Облако тегов — bottom sheet]
    MAIN -->|FAB микрофона| VOICE[AssistantOverlay — голосовой ввод]
    MAIN -->|меню| ASET[AssistantSettingsActivity — модель и шаблоны]
    NOTES --> NVIEW[NoteViewActivity — просмотр Markdown]
    NVIEW --> NEDIT[NoteEditActivity — редактор]
    NOTES --> NEDIT
    SHARE --> SCAN[ShareCaptureActivity — QR-сканер]
    ASET --> MAIN
```

## Локальная база данных и миграция

Локальная БД — обычный `android.database.sqlite` без Room и без шифрования;
файл лежит не в стандартном `databases/`, а в `filesDir/taskas.db`
([android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt:10](../android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt#L10),
[android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt:25](../android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt#L25)).
При открытии включаются WAL, `synchronous=FULL`, внешние ключи и `busy_timeout=5000`
([android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt:49](../android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt#L49)).
Версия схемы хранится в `PRAGMA user_version` и равна 1
([android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt:19](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt#L19),
[android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt:58](../android/app/src/main/java/cafe/as/taskas/data/local/TaskasDatabase.kt#L58)).

Схема — восемь таблиц (плюс индексы):

| Таблица | Назначение |
| --- | --- |
| `settings` | настройки в виде key/value |
| `tasks` | задачи и надгробия задач (`deleted = 1`) |
| `notes` | метаданные заметок и надгробия |
| `note_texts` | Markdown-текст заметки отдельной строкой |
| `note_folders` | папки заметок, иерархия через `parent_id` |
| `files` | справочные метаданные файлов «Обмена» |
| `sync_state` | `base_rev` и служебные флаги синхронизации |
| `outbox` | постоянный набор локальных изменений с поколением |

Список таблиц и индексов объявлен константами, а DDL — отдельными строками
([android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt:30](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt#L30),
[android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt:51](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt#L51)).
У задач и заметок есть `updated_at`, `deleted`, `rev`
([android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt:59](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt#L59),
[android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt:78](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt#L78));
текст заметки вынесен в `note_texts`, как на сервере
([android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt:87](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt#L87));
`outbox` имеет составной первичный ключ `(entity, id)`
([android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt:127](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteSchema.kt#L127)).

**DAO и хранилища.** `TaskDao`, `NoteDao`, `NoteFolderDao`, `FileDao` — тонкий
SQL-слой; `TasksStore`, `NotesStore`, `NoteFoldersStore`, `FilesStore`,
`SettingsStore`, `PinStore`, `SyncStateStore` — публичные фасады с транзакциями
и обработкой ошибок. У сохранения два режима: пользовательский (`enqueue = true`
ставит outbox-пометку) и из синхронизации (`saveFromSync`, без пометки, чтобы
серверные данные не считались локальной правкой)
([android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt:48](../android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt#L48),
[android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt:62](../android/app/src/main/java/cafe/as/taskas/data/local/TasksStore.kt#L62)).

**Outbox.** Каждая пометка получает монотонно растущее поколение; при успешном
push `commit(snapshot)` удаляет строку только если поколение не изменилось,
поэтому правка, сделанная во время отправки, остаётся в outbox до следующего
цикла
([android/app/src/main/java/cafe/as/taskas/data/local/SqliteOutbox.kt:5](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteOutbox.kt#L5),
[android/app/src/main/java/cafe/as/taskas/data/local/SqliteOutbox.kt:57](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteOutbox.kt#L57),
[android/app/src/main/java/cafe/as/taskas/data/local/SqliteOutbox.kt:71](../android/app/src/main/java/cafe/as/taskas/data/local/SqliteOutbox.kt#L71)).
Служебные ключи синхронизации — `base_rev`, `outbox.initial_queued`,
`migration.status`
([android/app/src/main/java/cafe/as/taskas/data/local/SyncStateStore.kt:17](../android/app/src/main/java/cafe/as/taskas/data/local/SyncStateStore.kt#L17)).

**Миграция legacy-JSON.** Прежний Android-клиент хранил данные в
`tasks_local.json`, `notes_local.json` и `settings.json`. При первом запуске
после обновления выполняется одноразовая миграция: прочитать JSON, разобрать и
построить план, сделать бэкап исходников в `filesDir/backup/legacy-<время>/`,
импортировать всё одной транзакцией во временную БД `taskas.db.migrating`,
сверить количество и только после этого переименовать её в `taskas.db`
([android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt:44](../android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt#L44),
[android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt:87](../android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt#L87),
[android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt:142](../android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt#L142),
[android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt:235](../android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt#L235)).
Временная БД открывается в `journal_mode=DELETE`, чтобы после закрытия не
осталось `-wal`-файлов
([android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt:270](../android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt#L270)).
При ошибке JSON-файлы остаются на месте, ошибка пишется в
`backup/migration-error.txt`, а пользователь видит сообщение один раз
([android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt:223](../android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt#L223),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:167](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L167)).
Если база уже существует, но пуста, миграция повторяется; если в базе есть
данные — JSON не трогается
([android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt:104](../android/app/src/main/java/cafe/as/taskas/data/local/LegacyMigrator.kt#L104)).

## Модель задач

`Task` — Gson-модель с полями `id`, `text`, `state`, `wasRed`, `hasDue`,
`dueYear/Month/Day`, `priority`, `extra1..extra5` (метки), `modified`; поле
`rev` помечено `@Transient` и существует только в локальной БД
([android/app/src/main/java/cafe/as/taskas/data/model/Task.kt:28](../android/app/src/main/java/cafe/as/taskas/data/model/Task.kt#L28),
[android/app/src/main/java/cafe/as/taskas/data/model/Task.kt:56](../android/app/src/main/java/cafe/as/taskas/data/model/Task.kt#L56)).

- **Состояния:** `RED(0)` — «важная/красная», `NORMAL(1)`, `DONE(2)`
  ([android/app/src/main/java/cafe/as/taskas/data/model/Task.kt:5](../android/app/src/main/java/cafe/as/taskas/data/model/Task.kt#L5)).
  Переключение чекбокса: не выполненная → `DONE`; повторное нажатие возвращает
  `RED`, если задача была красной (`wasRed`), иначе `NORMAL`
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:801](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L801)).
- **Приоритеты:** `NONE(-1)`, `INFO(0)`, `URGENT(1)`, `HIGH(2)`, `MEDIUM(3)`,
  `LOW(4)`; показываются иконкой приоритета, а `NONE` — без иконки
  ([android/app/src/main/java/cafe/as/taskas/data/model/Task.kt:15](../android/app/src/main/java/cafe/as/taskas/data/model/Task.kt#L15),
  [android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt:195](../android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt#L195)).
- **Срок.** Хранится датой (год/месяц/день) и в SQLite как ISO `YYYY-MM-DD`
  ([android/app/src/main/java/cafe/as/taskas/data/local/TaskDao.kt:212](../android/app/src/main/java/cafe/as/taskas/data/local/TaskDao.kt#L212)).
  Бейдж показывает «Просрочено (N дн.)», «Сегодня», «Завтра» или дату; хвостовая
  дата у относительных подписей срезается, у выполненных — всегда дата
  ([android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt:300](../android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt#L300),
  [android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt:71](../android/app/src/main/java/cafe/as/taskas/util/DateUtils.kt#L71)).
- **Метки** хранятся строкой в `extra1` и выводятся чипами; клик по метке
  подставляет в поиск `@метка`
  ([android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt:211](../android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt#L211),
  [android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1888](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1888)).
- **Хештеги** ищутся в тексте и подсвечиваются; клик открывает поиск по тегу
  ([android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt:25](../android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt#L25),
  [android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1882](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1882)).
  Алгоритм намеренно повторяет десктопный, включая «наивность»: тег — это `#`
  и всё до пробела, вместе с запятой и точкой
  ([android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt:5](../android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt#L5)).
- **Инлайн-чекбоксы** `[ ] ` / `[X] ` в начале строки заменяются квадратом;
  клик меняет только символ в скобках, `state` задачи не трогается
  ([android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt:87](../android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt#L87),
  [android/app/src/main/java/cafe/as/taskas/ui/main/InlineCheckboxSpan.kt:11](../android/app/src/main/java/cafe/as/taskas/ui/main/InlineCheckboxSpan.kt#L11)).
- **Текст без изменений при sync.** `text` уходит на сервер как есть; при
  превышении лимитов сервера задача не отправляется целиком, а не обрезается
  (см. раздел о синхронизации).

Слияние при синхронизации — LWW по `modified` с надгробиями: побеждает самое
новое событие; при равенстве времени живая запись важнее надгробия, а облачная
копия — локальной
([android/app/src/main/java/cafe/as/taskas/data/model/TaskMerge.kt:60](../android/app/src/main/java/cafe/as/taskas/data/model/TaskMerge.kt#L60),
[android/app/src/main/java/cafe/as/taskas/data/model/TaskMerge.kt:144](../android/app/src/main/java/cafe/as/taskas/data/model/TaskMerge.kt#L144)).
Если у одной задачи разошлось содержимое, слияние учитывает это в счётчике
`conflicts` для диагностики
([android/app/src/main/java/cafe/as/taskas/data/model/TaskMerge.kt:194](../android/app/src/main/java/cafe/as/taskas/data/model/TaskMerge.kt#L194)).

Удаление задачи ставит надгробие и показывает Snackbar с «Вернуть»; возврат
удаляет надгробие, иначе следующее слияние снова удалило бы задачу
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:818](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L818),
[android/app/src/main/java/cafe/as/taskas/data/model/Tombstone.kt:53](../android/app/src/main/java/cafe/as/taskas/data/model/Tombstone.kt#L53)).

## Экран задач и навигация

Главный экран (`activity_main.xml`) — это `DrawerLayout`: сверху шапка с
меню, логотипом, кнопкой синхронизации и поиском
([android/app/src/main/res/layout/activity_main.xml:2](../android/app/src/main/res/layout/activity_main.xml#L2),
[android/app/src/main/res/layout/activity_main.xml:50](../android/app/src/main/res/layout/activity_main.xml#L50),
[android/app/src/main/res/layout/activity_main.xml:62](../android/app/src/main/res/layout/activity_main.xml#L62),
[android/app/src/main/res/layout/activity_main.xml:74](../android/app/src/main/res/layout/activity_main.xml#L74)).
Ниже — компактный календарь текущего месяца, фильтры-чипы, список задач с
обновлением свайпом и два FAB: «Быстрая задача» и «Добавление задачи»
([android/app/src/main/res/layout/activity_main.xml:142](../android/app/src/main/res/layout/activity_main.xml#L142),
[android/app/src/main/res/layout/activity_main.xml:192](../android/app/src/main/res/layout/activity_main.xml#L192),
[android/app/src/main/res/layout/activity_main.xml:201](../android/app/src/main/res/layout/activity_main.xml#L201),
[android/app/src/main/res/layout/activity_main.xml:219](../android/app/src/main/res/layout/activity_main.xml#L219),
[android/app/src/main/res/layout/activity_main.xml:245](../android/app/src/main/res/layout/activity_main.xml#L245),
[android/app/src/main/res/layout/activity_main.xml:289](../android/app/src/main/res/layout/activity_main.xml#L289)).
Внизу встроена общая нижняя навигация с микрофоном
([android/app/src/main/res/layout/activity_main.xml:305](../android/app/src/main/res/layout/activity_main.xml#L305),
[android/app/src/main/res/layout/view_bottom_nav.xml:25](../android/app/src/main/res/layout/view_bottom_nav.xml#L25)).
В боковом меню остались «Хештеги и метки», «ИИ-Помощник» и «Настройки»;
пункты «Задачи/Заметки/Календарь/Обмен» скрыты — их заменила нижняя навигация
([android/app/src/main/res/layout/activity_main.xml:331](../android/app/src/main/res/layout/activity_main.xml#L331),
[android/app/src/main/res/layout/activity_main.xml:332](../android/app/src/main/res/layout/activity_main.xml#L332),
[android/app/src/main/res/layout/activity_main.xml:335](../android/app/src/main/res/layout/activity_main.xml#L335)).

**Фильтры и сортировка.** Фильтры взаимоисключающие: «Все», «Просроченные»,
«Сегодня», «Завтра» и «Последние» (последний не фильтрует, а меняет порядок).
В чипах показывается количество активных задач
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:139](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L139),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:852](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L852)).
Порядок по умолчанию: сначала незавершённые, внутри — по «весу» срока
(просрочено → сегодня → завтра → остальное → без срока), затем по времени
изменения; выполненные — по убыванию id. «Последние» сортирует по убыванию id
(это таймстемп)
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:941](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L941),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:974](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L974)).

**Поиск.** Строка поиска фильтрует по тексту; запрос, начинающийся с `@`,
ищет по строке меток как по подстроке (как на десктопе)
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:913](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L913),
[android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt:67](../android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt#L67)).
Если включена настройка «Скрывать выполненные» и поиск пуст, выполненные
заменяются строкой-маркером «Скрыто N выполненных задач»; тап по ней
показывает их
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:927](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L927),
[android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt:70](../android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt#L70)).

**Диалоги задач.**

- «Быстрая задача» — `BottomSheetDialog` только с текстом и флажком
  «Важная»; срок/метки/приоритет не задаются, клавиатура открывается сразу
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1205](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1205),
  [android/app/src/main/res/layout/dialog_quick_task.xml:23](../android/app/src/main/res/layout/dialog_quick_task.xml#L23)).
- «Добавление задачи» — тот же `dialog_task.xml`: текст, выбор приоритета,
  чекбоксы «Важная» и «Со сроком», дата, поле меток и облако популярных
  хештегов/меток, которые вставляются в текст по нажатию
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1249](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1249),
  [android/app/src/main/res/layout/dialog_task.xml:79](../android/app/src/main/res/layout/dialog_task.xml#L79),
  [android/app/src/main/res/layout/dialog_task.xml:140](../android/app/src/main/res/layout/dialog_task.xml#L140)).
- Редактирование открывается двойным тапом по задаче: `GestureDetector`
  вызывает контекстное меню «Редактировать/Удалить», а двойной тап по тексту
  работает даже через `LinkMovementMethod`
  ([android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt:323](../android/app/src/main/java/cafe/as/taskas/ui/main/TaskAdapter.kt#L323),
  [android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:770](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L770)).

**Настройки.** `BottomSheetDialog` из `dialog_settings.xml` содержит блок
ИИ-помощника, режим синхронизации, серверные поля, чекбоксы
«скрывать выполненные»/«сохранять при выходе»/«синхронизироваться при
запуске», блок напоминаний и кнопки «Отмена/Сохранить»
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1596](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1596),
[android/app/src/main/res/layout/dialog_settings.xml:51](../android/app/src/main/res/layout/dialog_settings.xml#L51),
[android/app/src/main/res/layout/dialog_settings.xml:202](../android/app/src/main/res/layout/dialog_settings.xml#L202)).
Кнопка «Проверить подключение» делает `ping` и `login` к серверу и показывает
логин и версию
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1689](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1689)).
Смена адреса или логина сбрасывает `base_rev` (другой аккаунт требует полной
сверки), а вход в серверный режим помечает всё локальное к отправке
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1750](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1750),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1782](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1782)).

**Нижняя навигация.** `BottomNav` открывает четыре экрана и FAB микрофона;
активная вкладка подсвечивается пилюлей и жирным шрифтом
([android/app/src/main/java/cafe/as/taskas/ui/common/BottomNav.kt:14](../android/app/src/main/java/cafe/as/taskas/ui/common/BottomNav.kt#L14),
[android/app/src/main/java/cafe/as/taskas/ui/common/BottomNav.kt:41](../android/app/src/main/java/cafe/as/taskas/ui/common/BottomNav.kt#L41)).

**Сценарий «Поделиться».** `ShareToTaskActivity` экспортирована наружу для
`ACTION_SEND` (`text/plain`, `text/html`) и `PROCESS_TEXT`; своего UI не
показывает — передаёт текст в `MainActivity`, где открывается обычный диалог
задачи с заполненным текстом
([android/app/src/main/AndroidManifest.xml:74](../android/app/src/main/AndroidManifest.xml#L74),
[android/app/src/main/java/cafe/as/taskas/ui/share/ShareToTaskActivity.kt:10](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareToTaskActivity.kt#L10),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:590](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L590)).

## Заметки

Заметки — отдельный экран со списком, поиском по названию, кнопкой
синхронизации и меню. Список сортируется по убыванию id (id — метка времени),
поиск фильтрует по подстроке в заголовке
([android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt:164](../android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt#L164),
[android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt:184](../android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt#L184)).

- **Просмотр.** `NoteViewActivity` получает `note_id`, загружает заметку из
  SQLite, рендерит Markdown через flexmark с расширениями таблиц, task-list и
  сносок
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt:55](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt#L55),
  [android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt:62](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt#L62)).
  HTML-страница собирается с CSS под текущую тему (цвета берутся из ресурсов)
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt:111](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt#L111)).
- **Безопасность рендера.** В WebView выключен JavaScript, а все `http(s)`-
  подзапросы перехватываются и глушатся пустым ответом: заметка не должна
  ходить в сеть
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt:79](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt#L79),
  [android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt:85](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt#L85)).
- **Редактор.** `NoteEditActivity` сохраняет только по кнопке (или с
  подтверждением при выходе), без автосохранения; при сохранении сохраняются
  `folder_id` и `rev` исходной заметки, чтобы правка не сбрасывала папку
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt:18](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt#L18),
  [android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt:101](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt#L101)).
  Новый id выдаётся по тому же формату, что и у задач
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt:132](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt#L132)).
- **Папки.** В модели и БД есть `note_folders` с иерархией `parent_id`, и папка
  заметки синхронизируется, но Android-UI папки пока не показывает
  ([android/app/src/main/java/cafe/as/taskas/data/model/NoteFolder.kt:5](../android/app/src/main/java/cafe/as/taskas/data/model/NoteFolder.kt#L5),
  [android/app/src/main/java/cafe/as/taskas/data/local/NoteFoldersStore.kt:9](../android/app/src/main/java/cafe/as/taskas/data/local/NoteFoldersStore.kt#L9)).
  Сохранение `folder_id` при правке — сознательное решение, чтобы заметка не
  «переезжала» из папки после редактирования на телефоне
  ([android/app/src/main/java/cafe/as/taskas/data/model/Note.kt:10](../android/app/src/main/java/cafe/as/taskas/data/model/Note.kt#L10)).
- **Заметка из «Поделиться»** превращается в задачу, а не в заметку: отдельной
  точки входа для создания заметки извне нет
  ([android/app/src/main/java/cafe/as/taskas/ui/share/ShareToTaskActivity.kt:10](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareToTaskActivity.kt#L10)).
- **Нюанс кода.** В `NotesActivity` есть комментарий, что создание и
  редактирование заметок «в этой версии не поддерживается», но кнопки
  «+»/FAB и кнопка «Редактировать» в просмотре реально ведут в
  `NoteEditActivity`, который сохраняет данные
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt:250](../android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt#L250),
  [android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt:66](../android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt#L66),
  [android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt:40](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt#L40)).
  То есть комментарий устарел, а редактор доступен.

## Календарь

`CalendarActivity` показывает компактную карточку трёх недель и повестку
выбранного дня
([android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:19](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L19)).
Сетка начинается с понедельника; три строки недель строятся от выбранной даты
с запасом назад
([android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:163](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L163)).
Дни с задачами помечаются красной точкой
([android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:211](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L211)).
Ниже — заголовок вида «<день> <месяц в родительном падеже>, <день недели>» и
список задач выбранного дня с чекбоксом
и текстом
([android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:234](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L234),
[android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:248](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L248)).
Календарь можно открыть сразу на нужной дате из голосового помощника: Activity
принимает `EXTRA_DATE_MILLIS`
([android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:29](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L29),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1864](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1864)).
Поиск по календарю пока заглушка («Поиск по календарю скоро»)
([android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:56](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L56)).

## Метки и хештеги

Облако тегов — `BottomSheetDialog` на `FlexboxLayout`
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:420](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L420),
[android/app/src/main/res/layout/fragment_tags.xml:27](../android/app/src/main/res/layout/fragment_tags.xml#L27)).
Оно собирается по всем задачам: хештеги — из текста, метки — из `extra1`;
размер шрифта растёт логарифмически от частоты, максимум — 23 sp
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:442](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L442),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:493](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L493)).
Клик по хештегу открывает поиск с `#тегом`, по метке — с `@меткой`
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:430](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L430)).
В диалоге задачи показываются 15 самых частых хештегов и меток — их можно
вставить в текст или в поле меток одним нажатием
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:719](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L719),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1373](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1373)).
Поиск по метке ищет подстроку во всей строке `extra1`, поэтому `@bc` найдёт
`abc def` — это порт десктопного поведения
([android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt:63](../android/app/src/main/java/cafe/as/taskas/util/TextUtils.kt#L63)).

## Обмен файлами

Обмен работает только через собственный сервер Taskas и **всегда по
4-значному коду** (`short_code` сервера, 0000–9999); в оффлайне обмен
недоступен
([android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:46](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L46),
[android/app/src/main/java/cafe/as/taskas/ui/share/ShareInput.kt:6](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareInput.kt#L6)).
Поле кода принимает ровно 4 цифры и одинаково во всех режимах
([android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:205](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L205),
[android/app/src/main/java/cafe/as/taskas/ui/share/ShareInput.kt:28](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareInput.kt#L28)).

- **Экран.** `activity_share.xml`: выбор файла, имя файла, кнопки
  «Загрузить/Отмена», прогресс, статус, поле кода, кнопки «Скачать» и
  «Сканировать QR», строка результата с кодом и QR-картинкой
  ([android/app/src/main/res/layout/activity_share.xml:109](../android/app/src/main/res/layout/activity_share.xml#L109),
  [android/app/src/main/res/layout/activity_share.xml:194](../android/app/src/main/res/layout/activity_share.xml#L194),
  [android/app/src/main/res/layout/activity_share.xml:236](../android/app/src/main/res/layout/activity_share.xml#L236)).
  Сканирование запускается через ZXing `ScanContract` и собственную
  `ShareCaptureActivity` с ориентацией `sensor`
  ([android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:179](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L179),
  [android/app/src/main/java/cafe/as/taskas/ui/share/ShareCaptureActivity.kt:14](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareCaptureActivity.kt#L14)).
- **Загрузка.** Клиент считает SHA-256 и MD5, вызывает
  `api/files_prepare.php`, при `dedup` сразу получает готовый код, иначе шлёт
  файл чанками (64 КиБ–16 МиБ, по умолчанию 4 МиБ) в `files_chunk.php` и
  завершает `files_commit.php`
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerFileTransfer.kt:58](../android/app/src/main/java/cafe/as/taskas/data/server/ServerFileTransfer.kt#L58),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerFileTransfer.kt:84](../android/app/src/main/java/cafe/as/taskas/data/server/ServerFileTransfer.kt#L84),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt:140](../android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt#L140),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt:156](../android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt#L156)).
  После успеха показываются код и QR; при `dedup` — сообщение «файл уже был на
  сервере»
  ([android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:332](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L332),
  [android/app/src/main/res/values/strings.xml:99](../android/app/src/main/res/values/strings.xml#L99)).
- **QR.** Содержимое — `TASKAS|id=<код>|md5=<MD5 содержимого>`, тот же формат,
  что читает десктопный клиент
  ([android/app/src/main/java/cafe/as/taskas/util/QrCode.kt:10](../android/app/src/main/java/cafe/as/taskas/util/QrCode.kt#L10),
  [android/app/src/main/java/cafe/as/taskas/util/QrCode.kt:21](../android/app/src/main/java/cafe/as/taskas/util/QrCode.kt#L21)).
  При сканировании код извлекается из «сырого» текста QR
  ([android/app/src/main/java/cafe/as/taskas/util/QrCode.kt:24](../android/app/src/main/java/cafe/as/taskas/util/QrCode.kt#L24)).
- **Скачивание.** Поток `files_get.php?code=…` пишется во временный файл,
  SHA-256 принятого потока сверяется с `ETag`/`X-File-Sha256`; на Android 10+
  файл попадает в `Downloads/Taskas`, на старых версиях — через системный
  диалог сохранения
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt:196](../android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt#L196),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerFileTransfer.kt:7](../android/app/src/main/java/cafe/as/taskas/data/server/ServerFileTransfer.kt#L7),
  [android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:398](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L398)).
- **Метаданные.** Код, имя, размер, MIME и SHA-256 складываются в локальную
  таблицу `files`; в `sync.php` файлы не участвуют и outbox не трогают
  ([android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:289](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L289),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt:22](../android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt#L22)).

## Голосовой ИИ-помощник

Помощник — оверлей поверх текущего экрана с анимированным «орбом», который
запускается удержанием FAB микрофона
([android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:37](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L37),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:299](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L299)).

**Порядок разбора команды — три уровня:**

1. **Банк шаблонов** в отдельной SQLite-базе `CommandBankDatabase`
   (таблица `templates` с `pattern`, `intent`, `priority`, `builtin`,
   `hits`). Встроенные шаблоны — это грамматика команд, а не список фраз;
   шаблон со слотами компилируется в регулярку при загрузке
   ([android/app/src/main/java/cafe/as/taskas/ai/CommandBank.kt:15](../android/app/src/main/java/cafe/as/taskas/ai/CommandBank.kt#L15),
   [android/app/src/main/java/cafe/as/taskas/ai/CommandTemplate.kt:3](../android/app/src/main/java/cafe/as/taskas/ai/CommandTemplate.kt#L3),
   [android/app/src/main/java/cafe/as/taskas/ai/CommandTemplates.kt:3](../android/app/src/main/java/cafe/as/taskas/ai/CommandTemplates.kt#L3)).
   Порог применения — 0.80
   ([android/app/src/main/java/cafe/as/taskas/ai/CommandTemplate.kt:39](../android/app/src/main/java/cafe/as/taskas/ai/CommandTemplate.kt#L39)).
2. **Детерминированные правила** `RuleIntentParser` — даты («сегодня»,
   «завтра», «в среду», «28 февраля»), время, важность, фильтры и поиск;
   работают за миллисекунды, не используют `\b` (он в Java ASCII-only) и
   переносят прошедшую дату без года на следующий год
   ([android/app/src/main/java/cafe/as/taskas/ai/RuleIntentParser.kt:9](../android/app/src/main/java/cafe/as/taskas/ai/RuleIntentParser.kt#L9),
   [android/app/src/main/java/cafe/as/taskas/ai/RuleIntentParser.kt:483](../android/app/src/main/java/cafe/as/taskas/ai/RuleIntentParser.kt#L483)).
3. **Локальная LLM** (LiteRT-LM, `.litertlm`): включается, только если
   шаблон/правила не дали результата или черновик требует нормализации.
   Модель отвечает строго JSON по схеме `VoiceIntent`; ответ разбирается с
   терпимостью к markdown-заборам, «мусор» отвергается
   ([android/app/src/main/java/cafe/as/taskas/ai/IntentJson.kt:12](../android/app/src/main/java/cafe/as/taskas/ai/IntentJson.kt#L12),
   [android/app/src/main/java/cafe/as/taskas/ai/IntentJson.kt:137](../android/app/src/main/java/cafe/as/taskas/ai/IntentJson.kt#L137),
   [android/app/src/main/java/cafe/as/taskas/ai/IntentJson.kt:208](../android/app/src/main/java/cafe/as/taskas/ai/IntentJson.kt#L208),
   [android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:445](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L445)).
   Слоты даты/времени из сырой фразы всегда важнее ответа модели
   (`DeterministicSlots`) — 1B-модель иногда копирует дату из few-shot примера
   ([android/app/src/main/java/cafe/as/taskas/ai/DeterministicSlots.kt:7](../android/app/src/main/java/cafe/as/taskas/ai/DeterministicSlots.kt#L7),
   [android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:486](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L486)).

**Модель не входит в APK.** Пользователь импортирует свой `.litertlm` через
SAF; файл кладётся в `files/models/assistant.litertlm`, минимальный размер —
50 МБ (отсекает случайные мелкие файлы). Загрузка движка идёт сначала на GPU,
затем на CPU
([android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt:68](../android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt#L68),
[android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt:78](../android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt#L78),
[android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt:99](../android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt#L99),
[android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt:203](../android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt#L203),
[android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt:223](../android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt#L223)).
Раздел «ИИ-Помощник» (`AssistantSettingsActivity`) показывает состояние
модели, кнопки «Загрузить/Удалить» и список шаблонов с их интентами
([android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantSettingsActivity.kt:23](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantSettingsActivity.kt#L23),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantSettingsActivity.kt:120](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantSettingsActivity.kt#L120)).

**Поведение оверлея.** При удержании микрофона фон блюрится (RenderEffect на
Android 12+, иначе тёмный скрим), по центру — только орб; если за 5 секунд не
распознано ни слова, помощник закрывается с короткой ошибкой. Для создания
задачи и неоднозначного поиска показываются крупный текст и две кнопки
«Отмена/Подтвердить»; фильтры и поиск выполняются сразу
([android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:164](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L164),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:227](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L227),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:327](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L327),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:599](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L599)).
Распознавание речи — системное (`SpeechRecognizer`, язык `ru-RU`), отдельной
модели ASR в приложении нет; если распознавателя нет, показывается сообщение
и оверлей закрывается — отдельного текстового поля в оверлее нет
([android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:298](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L298),
[android/app/src/main/res/values/strings.xml:103](../android/app/src/main/res/values/strings.xml#L103)).
Новую «оболочку» фразы банк запоминает по-разному: для создания задачи — после
подтверждения карточки, для успешного поиска — сразу, без отдельного
подтверждения. Сохраняется служебная часть + слот `{action}`/`{query}`, а не
вся фраза
([android/app/src/main/java/cafe/as/taskas/ai/CommandTemplateLearner.kt:3](../android/app/src/main/java/cafe/as/taskas/ai/CommandTemplateLearner.kt#L3),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:242](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L242),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:549](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L549)).

**Ограничения помощника.** Набор фильтров закрытый (сегодня/завтра/
просроченные/конкретная дата); создание задачи поддерживает текст, важность и
дату, но не метки/приоритет
([android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt:28](../android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt#L28),
[android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt:41](../android/app/src/main/java/cafe/as/taskas/ai/AssistantBrain.kt#L41),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1814](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1814)).
Если модель не установлена или не загрузилась и при этом у детерминированных
правил нет черновика, оверлей показывает ошибку загрузки модели и закрывается.
Локальная нормализация применяется к уже полученному черновику: когда правила
собрали задачу, но формулировка требует уточнения, или когда LLM вернула
`needsLlm`. `NominalActionNormalizer` превращает, например, «о звонке Петрову»
в «Позвонить Петрову»
([android/app/src/main/java/cafe/as/taskas/ai/NominalActionNormalizer.kt:3](../android/app/src/main/java/cafe/as/taskas/ai/NominalActionNormalizer.kt#L3),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:505](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L505),
[android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:576](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L576)).

## Напоминания

Напоминания — периодическое уведомление о задачах на сегодня. Настройки:
включение, интервал 1/3/6/12 часов, режим «Постоянно» (сетка от полуночи) или
окно «с … до …»
([android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt:55](../android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt#L55),
[android/app/src/main/java/cafe/as/taskas/notifications/ReminderPlanner.kt:20](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderPlanner.kt#L20)).

- **Планировщик** (`ReminderPlanner`) — чистая логика без Android: возвращает
  моменты срабатывания внутри суток и ближайший слот. Конец окна включается
  всегда, даже если не попал на сетку; некорректные значения прижимаются и не
  бросают исключений; переходы DST обрабатываются через `ZonedDateTime`
  ([android/app/src/main/java/cafe/as/taskas/notifications/ReminderPlanner.kt:49](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderPlanner.kt#L49),
  [android/app/src/main/java/cafe/as/taskas/notifications/ReminderPlanner.kt:95](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderPlanner.kt#L95)).
- **Планирование** — ровно одна задача WorkManager с уникальным именем
  `taskas_reminder`; `apply()` идемпотентен, старый план отменяется
  ([android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt:24](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt#L24),
  [android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt:36](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt#L36),
  [android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt:69](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt#L69)).
- **Срабатывание** — `ReminderWorker` публикует одно уведомление (id 1001) и
  пересобирает расписание, поэтому окно не «застревает»
  ([android/app/src/main/java/cafe/as/taskas/notifications/ReminderWorker.kt:11](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderWorker.kt#L11),
  [android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt:33](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderManager.kt#L33)).
- **Содержимое** — «У Вас на сегодня N задач» (русские формы числа), список из
  активных задач на сегодня; при нажатии открывается `MainActivity` на чипсе
  «Сегодня»
  ([android/app/src/main/java/cafe/as/taskas/notifications/ReminderNotification.kt:28](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderNotification.kt#L28),
  [android/app/src/main/java/cafe/as/taskas/notifications/ReminderNotification.kt:58](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderNotification.kt#L58),
  [android/app/src/main/res/values/strings_notifications.xml:10](../android/app/src/main/res/values/strings_notifications.xml#L10)).
- **Разрешения.** На Android 13+ спрашивается `POST_NOTIFICATIONS`; клиент
  проверяет и системное разрешение, и согласие на канале
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:603](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L603),
  [android/app/src/main/java/cafe/as/taskas/notifications/ReminderNotification.kt:37](../android/app/src/main/java/cafe/as/taskas/notifications/ReminderNotification.kt#L37)).
  Канал создаётся заранее, при старте экрана задач
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:415](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L415)).

## PIN и биометрия

PIN совместим с десктопом: PBKDF2-HMAC-SHA256, 100 000 итераций по умолчанию,
соль 16 байт, хеш и соль — lowercase hex. Старый формат (одиночный SHA-256 без
соли) поддерживается только для чтения и автоматически переводится на PBKDF2
при первом успешном входе
([android/app/src/main/java/cafe/as/taskas/util/PinCrypto.kt:8](../android/app/src/main/java/cafe/as/taskas/util/PinCrypto.kt#L8),
[android/app/src/main/java/cafe/as/taskas/util/PinCrypto.kt:22](../android/app/src/main/java/cafe/as/taskas/util/PinCrypto.kt#L22),
[android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt:90](../android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt#L90)).

- **Длина и проверка.** PIN — 4–8 цифр; при совпадении с ожидаемой длиной
  проверка запускается автоматически, иначе — по кнопке «✓». Для legacy-PIN
  неизвестной длины требуется явное подтверждение
  ([android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt:17](../android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt#L17),
  [android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:185](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L185)).
- **Брутфорс.** После 5 неудачных попыток включается блокировка с
  экспоненциальной задержкой (30 с, максимум 15 минут); счётчики хранятся в
  настройках и десктопом игнорируются
  ([android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt:21](../android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt#L21),
  [android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt:108](../android/app/src/main/java/cafe/as/taskas/data/local/PinVerifier.kt#L108)).
- **Экран.** `PinActivity` — индикатор-точки, цифровая клавиатура 1–9/0,
  «✓»/«⌫», кнопка «Забыли PIN?» и (если доступна) кнопка отпечатка
  ([android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:69](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L69),
  [android/app/src/main/res/layout/activity_pin.xml:47](../android/app/src/main/res/layout/activity_pin.xml#L47)).
- **Биометрия.** `BiometricPrompt` показывается автоматически один раз за
  жизнь экрана, если на устройстве настроен отпечаток/лицо; при ошибке
  остаётся PIN
  ([android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:318](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L318),
  [android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:336](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L336)).
- **Забыли PIN.** Сброс требует подтверждения экраном блокировки устройства
  (`KeyguardManager`); без настроенного способа блокировки сброс невозможен —
  так чужой человек не обойдёт защиту
  ([android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:379](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L379),
  [android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:405](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L405)).
- **Замок сессии.** Отличие от десктопа: если приложение провело в фоне
  дольше 60 секунд, при возврате снова требуется PIN. Проверка — в `onStart`
  каждого экрана, отметка — в `onStop`
  ([android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt:7](../android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt#L7),
  [android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt:22](../android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt#L22),
  [android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt:64](../android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt#L64)).
- **Back и уведомления.** «Назад» на экране PIN закрывает приложение, а не
  возвращает к данным; нажатие уведомления или шаринг текста, пока приложение
  за PIN, откладываются до разблокировки
  ([android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:97](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L97),
  [android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt:37](../android/app/src/main/java/cafe/as/taskas/ui/main/Session.kt#L37)).

## Синхронизация с сервером

Синхронизация возможна только в режиме `sync = 2`; в оффлайне кнопка и
pull-to-refresh сообщают, что синхронизация отключена
([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:277](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L277),
[android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1124](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1124)).

**Точка входа.** `ServerSyncManager.sync` блокирует одновременный запуск двух
циклов, проверяет, что адрес/логин/пароль заданы, и при первом синке на
устройстве один раз помечает всё локальное в outbox (флаг
`outbox.initial_queued` не даёт повторять это на каждом запуске)
([android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt:48](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt#L48),
[android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt:53](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt#L53),
[android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt:67](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt#L67)).
Локальное состояние передаётся в цикл через `LocalStatePort`, поэтому
`ServerSyncSession` не знает про Android и покрыт JVM-тестами
([android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt:119](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt#L119)).

**Цикл:** pull → применить дельты → сохранить → push outbox → применить
ответ → сохранить
([android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt:10](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt#L10)).
Каждая страница — `POST /api/sync.php` с телом `{base_rev, changes}`
([android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt:98](../android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt#L98),
[android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt:97](../android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt#L97)).
Ответ содержит `rev`, `changes`, `conflicts`, `has_more`, `reset_required`,
`server_time`
([android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt:114](../android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt#L114)).

```mermaid
sequenceDiagram
    participant A as Android (ServerSyncSession)
    participant P as ServerSyncProtocol
    participant S as Сервер Taskas (sync.php)
    participant DB as SQLite (base_rev, outbox, сущности)

    A->>DB: снимок состояния + outbox (под локом записи)
    A->>P: pull(base_rev)
    P->>S: POST /api/sync.php {base_rev, changes: {}}
    S-->>P: rev, changes, has_more, reset_required
    Note over P: при reset_required — один полный pull с base_rev=0
    P-->>A: PullBatch
    A->>A: ServerMerge.apply*Deltas (LWW + надгробия)
    A->>DB: saveFromSync (без outbox), setLastRev(rev)
    A->>P: push(base_rev, изменения из outbox)
    P->>S: POST /api/sync.php {base_rev, changes}
    S-->>P: rev, changes (эхо/конфликты), conflicts
    P-->>A: PushBatch
    A->>A: применить ответ и конфликты
    A->>DB: saveFromSync, commit(outbox snapshot)
    Note over A: если за время push была правка — один повторный цикл
```

- **Пагинация и reset.** `has_more` дочитывается страницами (не более 1000
  страниц), `reset_required` приводит к полной сверке с `base_rev = 0`
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt:57](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt#L57),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt:22](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt#L22)).
  Если сервер ответил `server_newer`, но версия элемента не пришла в ответе,
  выполняется один полный re-pull
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt:137](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt#L137),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt:280](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt#L280)).
- **Слияние дельт.** `ServerMerge` применяет только пришедшие элементы:
  более новый `updated_at` побеждает, при равенстве считается, что верна
  серверная версия (эхо собственного push). `resolved` — id, совпавшие с
  сервером; их outbox-метки снимаются
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerMerge.kt:29](../android/app/src/main/java/cafe/as/taskas/data/server/ServerMerge.kt#L29),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt:321](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt#L321)).
- **Push.** `ServerPushBuilder` отправляет живые сущности полным объектом,
  удалённые — надгробием; для заметки дополнительно уходит `note_texts`, а
  `folder_id` — всегда
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt:10](../android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt#L10)).
  Невалидные id и значения сверх лимитов сервера **не отправляются** (не
  обрезаются) и остаются в outbox до следующей попытки: текст задачи 256 КиБ,
  `extra1..5` — 255 байт, заметка — 1 МиБ, заголовок — 255 байт
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt:129](../android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt#L129),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt:139](../android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt#L139),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt:200](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt#L200)).
- **Гонка с UI.** Если ревизия локальных записей изменилась за время сети,
  `saveMerged` вливает диск в результат по LWW; если правка появилась после
  отправки push — выполняется один повторный цикл, и правка уезжает
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt:340](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt#L340),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt:274](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncSession.kt#L274)).
- **Время.** Клиентские метки (`YYYY_MM_DD_HH_MM_SS_mmm`) и серверные UTC
  (`YYYY-MM-DD HH:MM:SS.mmm`) конвертируются на границе; сравнение всегда
  внутри одного формата
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt:11](../android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt#L11),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt:42](../android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt#L42)).
- **Ошибки.** Исключения классифицируются (`CONFIG`, `NETWORK`, `TIMEOUT`,
  `UNAUTHORIZED`, `QUOTA_EXCEEDED`, `PROTOCOL`…), а для машинных кодов сервера
  есть русские тексты
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerErrors.kt:4](../android/app/src/main/java/cafe/as/taskas/data/server/ServerErrors.kt#L4),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerErrors.kt:50](../android/app/src/main/java/cafe/as/taskas/data/server/ServerErrors.kt#L50)).
  Общий предохранитель UI — 90 секунд на весь цикл
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:146](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L146),
  [android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1155](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1155)).
- **Автосинхронизация.** Один раз за жизнь процесса, только если включена
  настройка `autoSyncOnStart`, задан сервер и есть сеть; выполняется молча
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:641](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L641),
  [android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:152](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L152)).
  Заметки синхронизируются тем же циклом: отдельная кнопка в
  `NotesActivity` вызывает `ServerSyncManager.sync`
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt:210](../android/app/src/main/java/cafe/as/taskas/ui/notes/NotesActivity.kt#L210)).
- **Смена сервера/режима.** При смене адреса или логина `base_rev`
  сбрасывается; при выходе из серверного режима outbox очищается, чтобы не
  копить «непонятные» пометки
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1750](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1750),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt:114](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncManager.kt#L114)).

## Безопасность

- **Только HTTPS.** Сетевая политика запрещает cleartext (`http://`) на уровне
  платформы; пользовательские сертификаты не добавляются
  ([android/app/src/main/res/xml/network_security_config.xml:11](../android/app/src/main/res/xml/network_security_config.xml#L11),
  [android/app/src/main/AndroidManifest.xml:21](../android/app/src/main/AndroidManifest.xml#L21)).
  При попытке `http` клиент показывает понятное указание использовать `https://`
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt:337](../android/app/src/main/java/cafe/as/taskas/data/server/ServerClient.kt#L337)).
- **Пароль сервера** хранится целиком, как на десктопе (осознанное решение
  владельца); KDoc прямо требует не выводить его в логи, и тексты ошибок
  содержат только статусы/коды, без секретов
  ([android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt:20](../android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt#L20),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerErrors.kt:31](../android/app/src/main/java/cafe/as/taskas/data/server/ServerErrors.kt#L31)).
- **База не шифруется** — это явно зафиксировано в комментарии к зависимостям
  ([android/app/build.gradle.kts:54](../android/app/build.gradle.kts#L54));
  доступ к файлу защищён песочницей Android, а вход — PIN/биометрией.
- **Резервные копии.** `allowBackup=false`, правила авто-бэкапа пустые:
  данные не уходят в облачный бэкап Android
  ([android/app/src/main/AndroidManifest.xml:18](../android/app/src/main/AndroidManifest.xml#L18),
  [android/app/src/main/res/xml/backup_rules.xml:2](../android/app/src/main/res/xml/backup_rules.xml#L2)).
- **Экспортированные компоненты.** Наружу открыты только лаунчер
  (`PinActivity`) и `ShareToTaskActivity` для `ACTION_SEND`/`PROCESS_TEXT`;
  остальные Activity — `exported="false"`
  ([android/app/src/main/AndroidManifest.xml:34](../android/app/src/main/AndroidManifest.xml#L34),
  [android/app/src/main/AndroidManifest.xml:74](../android/app/src/main/AndroidManifest.xml#L74)).
- **Заметки в WebView** не исполняют JS и не ходят в сеть
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt:79](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteViewActivity.kt#L79)).
- **Отладка.** Тестовый приёмник голосовых команд существует только в debug-
  сборке; в release его нет, поэтому на боевом APK он недоступен
  ([android/app/src/debug/AndroidManifest.xml:5](../android/app/src/debug/AndroidManifest.xml#L5),
  [android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantDebugBridge.kt:3](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantDebugBridge.kt#L3)).
- **PIN** — PBKDF2 + соль + счётчик неудач + сброс только через блокировку
  устройства (см. раздел «PIN и биометрия»).

## Совместимость версий и протокола

| Компонент | Версия в коде | Что означает |
| --- | --- | --- |
| Android | `versionName 2.3.2`, `versionCode 22` | сборка клиента; `minSdk 26` |
| Сервер Taskas API | `version: "1.0"` в `api/ping.php` | версия HTTP API, которую показывает «Проверить подключение» |
| Windows-клиент | `4.883` (`version.h`) | настольная версия, использующая тот же протокол |

Версии: [android/app/build.gradle.kts:13](../android/app/build.gradle.kts#L13),
[cloud/api/ping.php:16](../cloud/api/ping.php#L16),
[win/version.h:7](../win/version.h#L7).

- **Общий протокол.** Android и десктоп ходят в `POST /api/sync.php` с
  `base_rev`/`changes`, дочитывают `has_more`, обрабатывают `reset_required` и
  конфликты `server_newer`
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt:9](../android/app/src/main/java/cafe/as/taskas/data/server/ServerSyncProtocol.kt#L9),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt:97](../android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt#L97)).
- **Терпимость к старым серверам.** `folder_id` в заметке необязателен: если
  сервер его не прислал, локальная папка не затирается
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt:42](../android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt#L42),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerMerge.kt:16](../android/app/src/main/java/cafe/as/taskas/data/server/ServerMerge.kt#L16)).
  Числовые поля читаются и из строк/булевых значений — старые версии сервера
  могли отдать `"rev": "15"`
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerGson.kt:10](../android/app/src/main/java/cafe/as/taskas/data/server/ServerGson.kt#L10)).
- **Совместимость настроек.** Формат PIN общий с десктопом, поэтому PIN,
  заданный на ПК, принимается на телефоне, и наоборот
  ([android/app/src/main/java/cafe/as/taskas/util/PinCrypto.kt:8](../android/app/src/main/java/cafe/as/taskas/util/PinCrypto.kt#L8)).
  Ключ `system.sync` понимает только `0` и `2`; устаревший `1` нормализуется в
  `0`
  ([android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt:48](../android/app/src/main/java/cafe/as/taskas/data/local/SettingsCodec.kt#L48)).
  Ключи `system.theme` и `system.autoSaveMinutes` сохраняются для переносимости
  настроек, но Android-интерфейс их не использует (тема — системная
  day/night, автосохранения в заметках нет)
  ([android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt:67](../android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt#L67),
  [android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt:38](../android/app/src/main/java/cafe/as/taskas/data/model/AppSettings.kt#L38)).
- **Заметки.** Текст хранится отдельной таблицей `note_texts` — как на
  сервере — чтобы обмен не переписывал метаданные при изменении текста
  ([android/app/src/main/java/cafe/as/taskas/data/model/Note.kt:5](../android/app/src/main/java/cafe/as/taskas/data/model/Note.kt#L5)).
- **Файлы.** Android не отправляет файлы через `sync.php`: `files` всегда пуст
  в push, обмен идёт методами `files_*`
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt:22](../android/app/src/main/java/cafe/as/taskas/data/server/ServerPushBuilder.kt#L22),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt:71](../android/app/src/main/java/cafe/as/taskas/data/server/ServerJson.kt#L71)).
- **Время.** Сервер хранит UTC, клиент — локальное время устройства. При
  неоднозначном часе (перевод стрелок назад) `ServerTime` берёт первое
  вхождение локального времени, поэтому две разные UTC-метки могут стать одной
  локальной; это может влиять на порядок LWW. Несуществующее локальное время
  сдвигается вперёд, а информация о смещении повторяющегося часа не
  сохраняется
  ([android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt:52](../android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt#L52),
  [android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt:76](../android/app/src/main/java/cafe/as/taskas/data/server/ServerTime.kt#L76)).

## Ограничения

- **Папки заметок не показываются в UI**, хотя модель, таблица и
  синхронизация есть
  ([android/app/src/main/java/cafe/as/taskas/data/local/NoteFoldersStore.kt:9](../android/app/src/main/java/cafe/as/taskas/data/local/NoteFoldersStore.kt#L9)).
- **Поиск по календарю** — заглушка с тостом «скоро»
  ([android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt:56](../android/app/src/main/java/cafe/as/taskas/ui/calendar/CalendarActivity.kt#L56)).
- **Обмен файлами** работает только в режиме «Сервер Taskas» и только с
  заполненными адресом/логином/паролем; в оффлайне — сообщение и никаких
  действий
  ([android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt:215](../android/app/src/main/java/cafe/as/taskas/ui/share/ShareActivity.kt#L215),
  [android/app/src/main/res/values/strings.xml:96](../android/app/src/main/res/values/strings.xml#L96)).
- **Нет выбора темы оформления** в настройках: тёмная тема включается только
  системным режимом day/night
  ([android/app/src/main/res/values-night/themes.xml:3](../android/app/src/main/res/values-night/themes.xml#L3)).
  Ключ темы сохраняется ради совместимости, но UI его не меняет.
- **Нет фоновой синхронизации**: WorkManager используется только для
  напоминаний; автосинк — один раз за процесс при открытии
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:152](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L152)).
- **Голосовой помощник требует установленной модели** (>50 МБ): без неё кнопка
  микрофона показывает диалог «модель не загружена»
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:308](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L308),
  [android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:692](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L692)).
- **Создание задачи голосом** не задаёт метки, приоритет и чекбоксы — только
  текст, важность и дату
  ([android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt:1814](../android/app/src/main/java/cafe/as/taskas/ui/main/MainActivity.kt#L1814)).
- **Системное распознавание речи** может отсутствовать на устройстве; тогда
  помощник предлагает ввод текстом (в debug-сборке есть мост для тестов)
  ([android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt:293](../android/app/src/main/java/cafe/as/taskas/ui/assistant/AssistantOverlay.kt#L293)).
- **Сброс PIN** невозможен без настроенного способа блокировки устройства
  ([android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt:386](../android/app/src/main/java/cafe/as/taskas/ui/auth/PinActivity.kt#L386)).
- **Автосохранение заметок отсутствует** — сохраняется только по кнопке, при
  выходе спрашивают подтверждение
  ([android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt:18](../android/app/src/main/java/cafe/as/taskas/ui/notes/NoteEditActivity.kt#L18)).
- **Комментарий в `NotesActivity` о «неподдерживаемом редактировании» устарел**
  (см. раздел «Заметки»).

## Карта кода

| Пакет / файл | Ответственность |
| --- | --- |
| `TaskasApp.kt` | Application: подготовка БД и миграции до первого экрана |
| `data/model/Task.kt` | модель задачи, состояния и приоритеты |
| `data/model/TaskMerge.kt` | LWW-слияние задач и заметок с надгробиями |
| `data/model/Tombstone.kt` | надгробия и операции над ними |
| `data/model/Note.kt`, `NoteFolder.kt` | заметки и папки |
| `data/model/AppSettings.kt` | настройки, ключи PIN, режим sync, сервер |
| `data/local/SqliteSchema.kt` | DDL таблиц и индексов |
| `data/local/TaskasDatabase.kt` | открытие БД, PRAGMA, транзакции |
| `data/local/TaskDao.kt`, `NoteDao.kt`, `NoteFolderDao.kt`, `FileDao.kt` | SQL-доступ |
| `data/local/TasksStore.kt`, `NotesStore.kt`, `NoteFoldersStore.kt` | фасады хранилищ |
| `data/local/Outbox.kt`, `SqliteOutbox.kt` | очередь локальных изменений с поколениями |
| `data/local/SyncStateStore.kt` | `base_rev` и служебные флаги |
| `data/local/LegacyMigrator.kt`, `LegacyJson.kt` | миграция JSON → SQLite |
| `data/local/SettingsCodec.kt`, `SettingsStore.kt` | настройки key/value |
| `data/local/PinVerifier.kt`, `PinStore.kt` | проверка и установка PIN |
| `data/server/ServerSyncSession.kt` | цикл pull→push с защитой от гонок |
| `data/server/ServerSyncProtocol.kt` | `sync.php`: страницы, reset_required, конфликты |
| `data/server/ServerMerge.kt` | применение дельт к локальному состоянию |
| `data/server/ServerPushBuilder.kt` | сборка `changes` из outbox |
| `data/server/ServerClient.kt`, `ServerApi.kt` | HTTP-клиент и контракт API |
| `data/server/ServerFileTransfer.kt` | prepare/chunk/commit и скачивание по коду |
| `data/server/ServerJson.kt` | DTO протокола и лимиты |
| `data/server/ServerTime.kt` | конверсия времени клиент↔сервер |
| `data/server/ServerErrors.kt`, `ServerAuth.kt`, `ServerGson.kt` | ошибки, Basic-auth, Gson |
| `ai/RuleIntentParser.kt` | детерминированный разбор команд |
| `ai/AssistantBrain.kt` | загрузка модели и вызов LLM |
| `ai/IntentJson.kt` | промпт, JSON-схема и разбор ответа модели |
| `ai/CommandBank.kt`, `CommandTemplate*.kt`, `CommandTemplates.kt` | банк шаблонов команд |
| `ai/DeterministicSlots.kt`, `TaskTextRefinement.kt`, `NominalActionNormalizer.kt` | защита от ошибок модели |
| `notifications/ReminderPlanner.kt` | расписание напоминаний |
| `notifications/ReminderManager.kt`, `ReminderWorker.kt` | WorkManager и канал |
| `notifications/ReminderNotification.kt` | содержимое уведомления |
| `ui/main/MainActivity.kt` | задачи, фильтры, календарь, настройки, помощник |
| `ui/main/TaskAdapter.kt` | отрисовка задачи (цвет, теги, чекбоксы, срок) |
| `ui/notes/*` | список, просмотр и редактор заметок |
| `ui/calendar/CalendarActivity.kt` | календарь |
| `ui/share/*` | обмен файлами, QR-сканер, шаринг текста в задачу |
| `ui/auth/PinActivity.kt` | ввод/создание PIN и биометрия |
| `ui/assistant/*` | оверлей и раздел «ИИ-Помощник» |
| `util/DateUtils.kt`, `TextUtils.kt`, `PinCrypto.kt`, `QrCode.kt` | даты, разбор текста, PIN, QR |

## Тесты

JVM-тесты лежат в `app/src/test/java/cafe/as/taskas/` и не требуют эмулятора.
Они — дополнительный источник поведения: например, `FakeServer` реализует
контракт `Taskas Server/api` (Basic-auth, `sync.php` с `has_more`/`reset_required`/
конфликтами, `login`/`ping`, `files_*`) и через него гоняются боевые
`ServerClient`, `ServerSyncSession` и `ServerFileTransfer`
([android/app/src/test/java/cafe/as/taskas/data/server/FakeServer.kt:16](../android/app/src/test/java/cafe/as/taskas/data/server/FakeServer.kt#L16)).

Ключевые наборы:

| Тест | Что проверяет |
| --- | --- |
| `ServerSyncSessionTest` | цикл pull/push, reset, гонки, повторы |
| `ServerSyncProtocol`-тесты (`ServerJsonTest`, `ServerMergeTest`, `ServerPushBuilderTest`) | DTO, слияние, лимиты |
| `ServerClientHttpTest`, `ServerAuthTest`, `ServerErrorMessagesTest` | HTTP-клиент против фейкового сервера |
| `ServerFileTransferTest` | prepare/chunk/commit и проверка SHA-256 |
| `TaskMergeTombstoneTest`, `TombstonesTest`, `TaskJsonTest`, `V3JsonTest` | слияние и формат v3 |
| `OutboxTest`, `SqliteSchemaTest`, `SettingsCodecTest` | outbox, схема, настройки |
| `LegacyJsonTest` | разбор legacy-JSON и план миграции |
| `PinVerifierTest`, `PinCryptoTest` | PBKDF2, legacy-хеш, блокировки |
| `ReminderPlannerTest` | слоты, окна, DST |
| `DateUtilsTest`, `TextUtilsTest`, `QrCodeTest`, `ShareInputTest` | утилиты и форматы |
| `RuleIntentParserTest`, `IntentJsonTest`, `CommandBankParserTest`, `CommandTemplateLearnerTest`, `DeterministicSlotsTest`, `NominalActionNormalizerTest`, `TaskTextRefinementTest` | голосовой разбор |

Запуск: `./gradlew :app:testDebugUnitTest` (см. раздел «Сборка и запуск»).

## Связанные документы

- [Windows-клиент Taskas](win.md) — настольная версия с теми же форматами и
  протоколом; там же скриншоты интерфейса Windows-клиента.
- [Сервер Taskas](cloud.md) — `sync.php`, файловое API, схема БД и
  администрирование.

Скриншотов Android-клиента в репозитории нет: этот документ построен по коду.
Снимки Windows-клиента лежат в `docs/screenshots/` и описаны в
[win.md](win.md#скриншоты).
