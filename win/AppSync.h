// AppSync.h — общие объявления для логики синхронизации
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <vector>
#include <atomic>
#include "NotesStore.h"   // struct Note

// Приоритет задачи.
enum class TaskPriority { None = -1, Info = 0, Urgent = 1, High = 2, Medium = 3, Low = 4 };


// =============================================================
// Этапы синхронизации.
// =============================================================
enum class SyncStage : int {
    Idle = 0,          // "Синхронизировано в HH:MM:SS (N сек назад)"
    Connecting,        // "Подключение ..."
    Connected,         // "Успешное подключение"
    TasksAnalyzing,    // "Синхронизация задач ..." (pull)
    TasksApplying,     // "Синхронизация задач ..." (применение)
    NotesAnalyzing,    // "Синхронизация заметок ..." (pull)
    NotesApplying,     // "Синхронизация заметок N/M" (push)
    Done,              // "Синхронизировано в HH:MM:SS (N сек назад)"
    Error,             // текст ошибки
};

// Сообщение в главное окно: сменить этап.
// wParam = (WPARAM)SyncStage
// lParam = указатель на heap-allocated std::wstring* (доп. текст) или nullptr.



enum class TaskState { Red = 0, Normal = 1, Done = 2 };

struct Task {
    std::wstring id;
    std::wstring text;
    TaskState    state = TaskState::Normal;
    bool         wasRed = false;
    bool         hasDue = false;
    SYSTEMTIME   due{};
    TaskPriority priority = TaskPriority::None;
    std::wstring extra1;
    std::wstring extra2;
    std::wstring extra3;
    std::wstring extra4;
    std::wstring extra5;
    // Время последнего изменения самой задачи ("YYYY_MM_DD_HH_MM_SS[_mmm]").
    // Нужно для per-item слияния при синхронизации: по нему решается, чья
    // правка новее, поэтому изменения проигравшей стороны не затираются
    // молча.
    std::wstring modified;
};

// Холст: документ целиком. Геометрия и элементы лежат в data —
// JSON в том же формате, который читает/пишет CanvasPanel; C++ хранит его
// как непрозрачную строку и синхронизирует документ целиком по updated_at.
struct Canvas {
    std::wstring id;
    std::wstring title;
    std::wstring data;
    std::wstring modified; // "YYYY_MM_DD_HH_MM_SS[_mmm]" — дата изменения
};

constexpr size_t kServerMaxCanvasBytes = 4u * 1024u * 1024u; // 4 МиБ UTF-8 JSON

extern std::vector<Task> g_tasks;
extern std::vector<Canvas> g_canvases;
extern HWND g_hMainWnd;

// =============================================================
// Надгробия (tombstones) для синхронизации удалений.
// Удалённая сущность не исчезает из модели: она остаётся записью
// {id, modified}. Так удаление с одного устройства надёжно доезжает
// до остальных и не «воскресает» со старой копией.
// =============================================================
struct Tombstone {
    std::wstring id;
    std::wstring modified;   // время удаления
};

extern std::vector<Tombstone> g_deletedTasks;
extern std::vector<Tombstone> g_deletedNotes;
extern std::vector<Tombstone> g_deletedNoteFolders;
extern std::vector<Tombstone> g_deletedCanvases;

// =============================================================
// Сервер Taskas: общие структуры обмена между фоновым движком
// (ServerSync) и главным потоком (AppSync). Живут здесь, чтобы
// ServerSync.h мог их использовать без циклических include.
// =============================================================

// Дельта заметки с сервера. Метаданные (id/title/modified) и текст в
// модели сервера — разные строки с разными updated_at, поэтому отдельно
// помечаем, пришёл ли в этой дельте актуальный текст.
struct ServerNoteDelta {
    Note         note;            // id/title/modified (клиентский формат)
    bool         hasMeta = false; // пришла строка notes (title может быть пустым)
    bool         hasText = false; // пришла строка note_texts
    std::wstring textModified;    // время текста (клиентский формат)
};

// Один конфликт из ответа sync.php. Сервер Taskas возвращает только причину
// и время (server_updated_at), но если в будущем/другой сборке он пришлёт
// полную версию элемента — разберём и её (hasTask/hasNote).
struct ServerConflictInfo {
    std::wstring entity;         // "tasks" | "notes" | "note_texts"
    std::wstring id;
    std::wstring reason;         // "server_newer", "invalid_id", ...
    std::wstring serverUpdatedAt;// клиентский формат ("" — сервер не прислал)
    bool hasTask = false;
    Task task;
    bool hasNote = false;
    Note note;
};

// Ставит/обновляет надгробие задачи. Возвращает true, если задача была
// удалена из g_tasks (или уже отсутствовала).
bool MarkTaskDeleted(const std::wstring& id);
// То же для заметок.
bool MarkNoteDeleted(const std::wstring& id);
// То же для холстов.
bool MarkCanvasDeleted(const std::wstring& id);
// Удаляет надгробия старше 90 дней (вызывается после синка).
void PruneTombstones();

extern std::atomic<bool> g_syncRunning;
extern std::atomic<bool> g_appBusy;

// Пока true — идёт первичная синхронизация.
extern std::atomic<bool> g_initialSyncPhase;

// Единый этап синхронизации. Обновляется ТОЛЬКО в главном потоке.
extern std::atomic<SyncStage> g_syncStage;

// Текст этапа (для NotesApplying — "N/M", для Error — текст).
extern std::wstring g_stageExtra;
extern int          g_stageCurrent;
extern int          g_stageTotal;

extern SYSTEMTIME g_lastSyncTime;
extern bool       g_haveLastSync;
// Сколько изменений осталось неподтверждёнными после последнего серверного
// цикла: сервер их отклонил или локальная сериализация не смогла отправить.
// 0 — всё подтверждено. Пока >0, статус не должен показывать «Синхронизировано».
extern int        g_unsentChanges;
extern std::wstring g_statusBase;
extern bool         g_statusIsError;
extern bool g_hideCompleted;

constexpr UINT WM_APP_SYNC_START = WM_APP + 20;
constexpr UINT WM_APP_SYNC_DONE = WM_APP + 21;


// Запрос на синхронизацию заметок из окна заметки.
// Отправляется из NativeNoteWindow::SAVE_NOTE_TEXT в главное окно.
constexpr UINT WM_APP_NOTES_SYNC_AFTER_SAVE = WM_APP + 601;

// Результат серверной синхронизации заметок, отправляется во все окна
// заметок (NativeNoteWindow), которые ждут подтверждения сохранения.
// wParam = 1 (ok) / 0 (fail), lParam = std::pair<bool,std::wstring>*
constexpr UINT WM_APP_NOTE_SYNCED = WM_APP + 702;

constexpr UINT_PTR kAutoSaveTimerId = 0xA17;
constexpr UINT     kAutoSaveTimerMs = 60 * 1000;
constexpr UINT_PTR kStatusTimerId = 0xA18;
constexpr UINT     kStatusTimerMs = 1000;

// Ограничение сервера Taskas на размер текста заметки (1 МиБ, UTF-8).
// Используется для предупреждения пользователю до push.
constexpr size_t kServerMaxNoteTextBytes = 1024u * 1024u;

// Результат фоновой фазы синхронизации с сервером Taskas: приходит в
// главное окно через WM_APP_SYNC_DONE (lParam — SyncDonePayload*).
struct SyncDonePayload {
    bool         ok = false;

    // ---- Сервер Taskas (serverMode = true) ----
    // Фаза, к которой относится payload: false — pull (дельты сервера),
    // true — push (ответ на отправку + возможно чужие дельты).
    bool         serverMode = false;
    bool         serverPushPhase = false;
    std::vector<Task>              serverTasks;
    std::vector<Tombstone>         serverDeletedTasks;
    std::vector<ServerNoteDelta>   serverNotes;
    std::vector<Tombstone>         serverDeletedNotes;
    std::vector<NoteFolder>        serverFolders;
    std::vector<Tombstone>         serverDeletedFolders;
    std::vector<Canvas>            serverCanvases;
    std::vector<Tombstone>         serverDeletedCanvases;
    // quick_search с сервера: применяется на главном потоке, если локально
    // нет dirty-правки (иначе pull не затирает — правка уйдёт push'ем).
    bool         serverHasQuickSearch = false;
    std::wstring serverQuickSearch;
    std::wstring serverQuickSearchModified;
    std::vector<ServerConflictInfo> serverConflicts;
    // Локально не отправленные при push элементы (сервер о них не знает):
    // подтверждать их нельзя — AppSync оставит их dirty и покажет причину.
    std::vector<std::wstring> serverSkippedTaskIds;
    std::vector<std::wstring> serverSkippedNoteMetaIds;
    std::vector<std::wstring> serverSkippedNoteTextIds;
    std::vector<std::wstring> serverSkippedFolderIds;
    std::vector<std::wstring> serverSkippedCanvasIds;
    std::wstring serverSkipReason;
    std::wstring serverRev;            // ревизия, до которой клиент синхронизирован
    bool         serverResetRequired = false;
    bool         serverNeedsFullRepull = false; // конфликт server_newer без версии
    uint64_t     serverSessionGen = 0;          // поколение конфигурации сервера
    // Владелец (URL+login), с которым запущен цикл. Успешная аутентификация
    // фиксирует его в sync_state, даже если ответ пришёл после смены реквизитов.
    std::wstring serverOwnerKey;
    std::wstring serverError;
};

int  SortRank(TaskState s);
SYSTEMTIME TodayDate();
int  DaysBetween(const SYSTEMTIME& a, const SYSTEMTIME& b);
void SortTasks();

void App_SetStatus(const std::wstring& text, bool isError);
void App_OnAutoSaveTick();
void App_ResetAutoSaveCounter();
void App_OnSyncDone(SyncDonePayload* payload);
void App_InitialSyncAsync();
// Синхронизация с собственным сервером Taskas (SyncMode::Server):
// pull в фоне → применение на главном потоке → push в фоне.
// Потоки и g_syncRunning — внутри; повторный вызов во время работы
// ставит флаг «синхронизироваться ещё раз».
void App_ServerSyncAsync();

// Если во время синка пришёл ещё один запрос серверного синка, он был
// отложен. Вызывается из обработчика WM_APP_SYNC_DONE после завершения
// текущего цикла.
void App_ServerResumeIfPending();

// Смена режима синхронизации (оффлайн <-> сервер). Запускает серверный
// цикл, если выбран сервер; при первом включении сервера помечает всё
// локальное к отправке.
void App_BroadcastModeChanged();

void App_SaveTasksAsync(bool autoSave);
void App_DoManualSync();
void App_BroadcastThemeChanged();
// Смена реквизитов сервера в настройках: старые in-flight ответы не применяются.
void App_OnServerCredentialsChanged();

// Сменить этап (только главный поток).
void App_SetSyncStage(SyncStage stage, const std::wstring& extra = L"",
    int cur = 0, int total = 0);

// Текущее локальное время — для отметок статуса синхронизации.
SYSTEMTIME App_NowTime();

int  App_ActiveSyncCount();
void App_SyncCountAcquire();
void App_SyncCountRelease();
inline bool App_IsSyncing() { return App_ActiveSyncCount() > 0; }
