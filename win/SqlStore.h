// SqlStore.h — локальное хранилище Taskas в SQLite (DataDir()\data\taskas.db).
//
// Зачем: раньше задачи/заметки/настройки лежали в JSON-файлах (tasks_local.json,
// notes_local.json, config\settings.json), а синхронизация — во внешнем облаке.
// Теперь локальное хранилище — обычная (незашифрованная) база SQLite из
// Windows SDK (winsqlite3). JSON-файлы читаются ТОЛЬКО один раз при первом
// запуске новой версии (миграция) и остаются на диске как резервные копии.
//
// Модель в памяти (g_tasks/g_notes/g_noteFolders + надгробия) сохранена:
// UI и синхронизация работают как раньше, меняется только слой хранения.
//
// Все записи выполняются в транзакциях. Для каждой изменённой/удалённой
// сущности в таблицу outbox пишется пометка с generation — её использует
// ServerSync, чтобы не отправлять всё заново при каждом запуске.
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <utility>
#include <vector>

#include "AppSync.h"      // Task, Tombstone
#include "NotesStore.h"   // Note, NoteFolder

// Строка outbox: что именно изменено локально и в каком поколении.
struct SqlOutboxRow {
    std::wstring       entity;      // "task" | "note" | "folder"
    std::wstring       id;
    unsigned long long generation = 0;
    std::wstring       operation;   // "upsert" | "delete"
};

namespace SqlStore {

    // =============================================================
    // Открытие / инициализация
    // =============================================================
    // Открывает (создаёт) БД, применяет схему, выполняет разовую миграцию
    // JSON-файлов. Идемпотентно: повторный вызов ничего не делает.
    // false — БД недоступна (outError можно получить через LastError()).
    bool Init();
    void Shutdown();

    bool IsReady();
    std::wstring DbPath();
    std::wstring LastError();

    // true — в этом запуске выполнялась миграция JSON→SQLite.
    // Нужно для одноразового полного push на сервер.
    bool JustMigrated();

    // =============================================================
    // Задачи
    // =============================================================
    // Загрузка БД в g_tasks/g_deletedTasks. outLastModified — отметка
    // локальной копии (для статуса), может быть пустой.
    bool LoadTasksIntoMemory(std::wstring& outLastModified);
    bool LoadTasks(std::vector<Task>& outTasks,
        std::wstring& outLastModified,
        std::vector<Tombstone>& outDeleted);
    // Снимок состояния в одной транзакции (живые задачи + надгробия).
    bool SaveTasks(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deleted);

    // =============================================================
    // Заметки, тексты, папки
    // =============================================================
    bool LoadNotesIntoMemory();
    bool LoadNotes(std::vector<Note>& outNotes,
        std::vector<NoteFolder>& outFolders,
        std::vector<Tombstone>& outDeletedNotes,
        std::vector<Tombstone>& outDeletedNoteFolders,
        std::wstring& outLastModified);
    bool SaveNotes(const std::vector<Note>& notes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedNotes,
        const std::vector<Tombstone>& deletedFolders,
        const std::wstring& lastModified);

    // =============================================================
    // Файлы «Обмена»: только метаданные, содержимое — не в БД
    // =============================================================
    // code — 4-значный код файла (id), size — размер в байтах.
    bool SaveFileMeta(const std::wstring& code,
        const std::wstring& name,
        const std::wstring& mime,
        long long size,
        const std::wstring& sha256);

    // =============================================================
    // Простое key/value: settings и sync_state
    // =============================================================
    bool SettingsGet(const std::wstring& key, std::wstring& outValue);
    bool SettingsSet(const std::wstring& key, const std::wstring& value);
    bool SettingsSetMany(
        const std::vector<std::pair<std::wstring, std::wstring>>& kv);
    bool SettingsLoadAll(
        std::vector<std::pair<std::wstring, std::wstring>>& out);

    bool SyncStateGet(const std::wstring& key, std::wstring& outValue);
    bool SyncStateSet(const std::wstring& key, const std::wstring& value);

    // =============================================================
    // Outbox (постоянные пометки изменений для ServerSync)
    // =============================================================
    bool OutboxPut(const std::wstring& entity, const std::wstring& id,
        unsigned long long generation, const std::wstring& operation);
    bool OutboxDelete(const std::wstring& entity, const std::wstring& id);
    // Удаляет пометку только если её поколение не изменилось (за время push
    // сущность могли изменить заново).
    bool OutboxDeleteIfGeneration(const std::wstring& entity,
        const std::wstring& id, unsigned long long generation);
    bool OutboxClear();
    bool OutboxLoad(std::vector<SqlOutboxRow>& out);

    // =============================================================
    // SAFE-01: повреждённый JSON при миграции
    // =============================================================
    // true — соответствующий JSON существовал, но не был разобран: файл НЕ
    // удалён (рядом сохранена копия .bad-<дата>), запись/синхронизация
    // блокируются до устранения причины (как в прежней версии).
    bool TasksLoadFailed(std::wstring& outMessage, std::wstring& outBackupName);
    bool NotesLoadFailed(std::wstring& outMessage, std::wstring& outBackupName);
    bool TasksWritable();
    bool NotesWritable();
    bool SettingsWritable();

} // namespace SqlStore
