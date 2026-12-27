// SqlStore.h — локальное хранилище Taskas в SQLite (DataDir()\data\taskas.db).
//
// Всё локальное состояние приложения (настройки, задачи, заметки, метаданные
// файлов «Обмена») лежит в обычной (незашифрованной) базе SQLite из Windows
// SDK (winsqlite3).
//
// Модель в памяти (g_tasks/g_notes/g_noteFolders + надгробия) — единственная:
// UI и синхронизация работают с ней напрямую, а SQLite — слой хранения.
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
    std::wstring       entity;      // "task" | "note" | "folder" | "canvas" | "setting"
    std::wstring       id;
    unsigned long long generation = 0;
    std::wstring       operation;   // "upsert" | "delete"
};

// Локальная активность заметок («Обзор»): хранится только в SQLite этого
// клиента, не синхронизируется с сервером и не пишется в outbox.
struct NoteActivityInfo {
    std::wstring noteId;
    long long    openedAt = 0;   // Unix ms последнего открытия
    int          viewCount = 0;  // сколько раз открывали
    int          scrollPos = 0;  // px прокрутки в режиме просмотра
    int          scrollMax = 0;
};

namespace SqlStore {

    // =============================================================
    // Открытие / инициализация
    // =============================================================
    // Открывает (создаёт) БД и применяет схему. Идемпотентно: повторный
    // вызов ничего не делает.
    // false — БД недоступна (причина — в LastError()).
    bool Init();
    void Shutdown();

    bool IsReady();
    std::wstring LastError();

    // =============================================================
    // Задачи
    // =============================================================
    // Загрузка БД в g_tasks/g_deletedTasks.
    bool LoadTasksIntoMemory();
    // Загрузка БД в переданные контейнеры (без обращения к глобалам).
    bool LoadTasks(std::vector<Task>& outTasks,
        std::vector<Tombstone>& outDeleted);
    // Снимок состояния в одной транзакции (живые задачи + надгробия).
    bool SaveTasks(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deleted);

    // =============================================================
    // Заметки, тексты, папки
    // =============================================================
    bool LoadNotesIntoMemory();
    // outLastModified — самая свежая отметка изменения локальной копии.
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
    // Холсты: документ целиком в data (JSON), надгробия — deleted=1
    // =============================================================
    bool LoadCanvasesIntoMemory();
    bool LoadCanvases(std::vector<Canvas>& outCanvases,
        std::vector<Tombstone>& outDeletedCanvases);
    bool SaveCanvases(const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases);

    // Атомарно сохранить все применённые серверные дельты и новую ревизию
    // server.base_rev в одной транзакции SQLite. При ошибке ничего не
    // записывается, ревизия не меняется; false — причина в LastError().
    bool SaveServerState(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deletedTasks,
        const std::vector<Note>& notes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedNotes,
        const std::vector<Tombstone>& deletedFolders,
        const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases,
        const std::wstring& rev);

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
    bool SettingsSetMany(
        const std::vector<std::pair<std::wstring, std::wstring>>& kv);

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
    bool OutboxLoad(std::vector<SqlOutboxRow>& out);

    // =============================================================
    // Активность заметок («Обзор») — только локально, без sync/outbox
    // =============================================================
    // Открытие заметки: upsert, last_opened_at=nowMs, view_count+1
    // (текущие scroll_pos/scroll_max сохраняются).
    bool NoteActivity_RecordOpen(const std::wstring& noteId, long long nowMs);
    // Прокрутка: только scroll_pos/scroll_max, без инкремента и без
    // изменения last_opened_at.
    bool NoteActivity_UpdateScroll(const std::wstring& noteId, int pos, int maxPos);
    // Активность конкретной заметки (только живые заметки, deleted=0).
    bool NoteActivity_Get(const std::wstring& noteId, NoteActivityInfo& out);
    // Последняя открытая заметка (History limit 1).
    bool NoteActivity_Last(NoteActivityInfo& out);
    // История просмотра: ORDER BY last_opened_at DESC, не больше 25.
    bool NoteActivity_History(int limit, std::vector<NoteActivityInfo>& out);
    // Часто просматриваемые: ORDER BY view_count DESC, last_opened_at DESC.
    bool NoteActivity_Frequent(int limit, std::vector<NoteActivityInfo>& out);

} // namespace SqlStore
