// AppSync.h — общие объявления для логики синхронизации
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <vector>
#include <atomic>
#include "NotesStore.h"   // struct Note

// Приоритет задачи. Раньше жил в legacy-заголовке ClControls.h.
enum class TaskPriority { None = -1, Info = 0, Urgent = 1, High = 2, Medium = 3, Low = 4 };


// =============================================================
// Этапы синхронизации (ранее — отдельный SyncStage.h).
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
    // Нужно для per-item слияния при синхронизации: без него правки на двух
    // устройствах разрешались только по времени файла целиком, и изменения
    // проигравшей стороны терялись.
    std::wstring modified;
};

extern std::vector<Task> g_tasks;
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
    bool noteIsText = false;     // конфликт пришёл по note_texts
    Note note;
};

// Ставит/обновляет надгробие задачи. Возвращает true, если задача была
// удалена из g_tasks (или уже отсутствовала).
bool MarkTaskDeleted(const std::wstring& id);
// То же для заметок.
bool MarkNoteDeleted(const std::wstring& id);
// Удаляет надгробия старше 90 дней (вызывается после синка).
void PruneTombstones();

extern std::atomic<bool> g_syncRunning;
extern std::atomic<bool> g_appBusy;

// NEW: пока true — идёт первичная синхронизация.
extern std::atomic<bool> g_initialSyncPhase;

// NEW: единый этап синхронизации. Обновляется ТОЛЬКО в главном потоке.
extern std::atomic<SyncStage> g_syncStage;

// NEW: текст этапа (для NotesApplying — "N/M", для Error — текст).
extern std::wstring g_stageExtra;
extern int          g_stageCurrent;
extern int          g_stageTotal;

extern SYSTEMTIME g_lastSyncTime;
extern bool       g_haveLastSync;
extern std::wstring g_localLastModified;
extern std::wstring g_statusBase;
extern bool         g_statusIsError;
extern bool g_hadLocalCopy;
extern bool g_hideCompleted;

constexpr UINT WM_APP_SYNC_START = WM_APP + 20;
constexpr UINT WM_APP_SYNC_DONE = WM_APP + 21;


// NEW: запрос на синхронизацию заметок из окна заметки.
// Отправляется из NativeNoteWindow::SAVE_NOTE_TEXT в главное окно.
constexpr UINT WM_APP_NOTES_SYNC_AFTER_SAVE = WM_APP + 601;

// NEW: результат серверной синхронизации заметок, отправляется во все окна
// заметок (NativeNoteWindow), которые ждут подтверждения сохранения.
// wParam = 1 (ok) / 0 (fail), lParam = std::pair<bool,std::wstring>*
constexpr UINT WM_APP_NOTE_SYNCED = WM_APP + 702;

constexpr UINT_PTR kAutoSaveTimerId = 0xA17;
constexpr UINT     kAutoSaveTimerMs = 60 * 1000;
constexpr UINT_PTR kStatusTimerId = 0xA18;
constexpr UINT     kStatusTimerMs = 1000;

// Ограничение сервера Taskas на размер текста заметки (1 МиБ, UTF-8).
// Используется для предупреждения пользователю до push (CPP-04, t34).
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
    std::vector<ServerConflictInfo> serverConflicts;
    std::wstring serverRev;            // ревизия, до которой теперь синхронизированы
    bool         serverResetRequired = false;
    bool         serverNeedsFullRepull = false; // конфликт server_newer без версии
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

// NEW: сменить этап (только главный поток).
void App_SetSyncStage(SyncStage stage, const std::wstring& extra = L"",
    int cur = 0, int total = 0);

// Текущее локальное время — для отметок статуса синхронизации.
SYSTEMTIME App_NowTime();

int  App_ActiveSyncCount();
void App_SyncCountAcquire();
void App_SyncCountRelease();
inline bool App_IsSyncing() { return App_ActiveSyncCount() > 0; }