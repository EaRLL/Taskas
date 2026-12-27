// AppSync.cpp — логика синхронизации с сервером Taskas, статус, автосохранение.
//
// Локальное хранилище — SQLite (SqlStore). Режимы остались два:
//   0 — оффлайн: данные пишутся в БД сразу при каждом изменении, сети нет;
//   2 — сервер Taskas: pull (дельты по base_rev) → применение на главном
//       потоке → push накопленных dirty-сущностей (outbox).
//
// Всё, что касается g_tasks/g_notes/g_deleted*, — только главный поток.
// Сеть (ServerSync::Pull/Push) выполняется в фоновом потоке.
#define NOMINMAX
#include "AppSync.h"
#include "Lang.h"
#include "AppSettings.h"
#include "NotesStore.h"
#include "SyncMode.h"
#include "ServerSync.h"
#include "SqlStore.h"
#include "UtfConv.h"
#include "IpcHandlers.h"
#include "NoteSnapshotMerge.h"
#include "SnapshotOverlayPolicy.h"

#include <thread>
#include <algorithm>
#include <chrono>
#include <map>
#include <set>

std::atomic<bool> g_syncRunning{ false };
std::atomic<bool> g_appBusy{ false };

// =============================================================
// Надгробия синхронизации (tombstones)
// =============================================================
std::vector<Tombstone> g_deletedTasks;
std::vector<Tombstone> g_deletedNotes;
std::vector<Tombstone> g_deletedNoteFolders;

namespace {

    // Разбор "YYYY_MM_DD_HH_MM_SS[_mmm]" (миллисекунды опциональны).
    bool ParseTombstoneTs(const std::wstring& s, SYSTEMTIME& out) {
        int Y = 0, M = 0, D = 0, h = 0, m = 0, sec = 0, ms = 0;
        int n = swscanf_s(s.c_str(), L"%d_%d_%d_%d_%d_%d_%d",
            &Y, &M, &D, &h, &m, &sec, &ms);
        if (n < 6) return false;
        out = {};
        out.wYear = (WORD)Y;
        out.wMonth = (WORD)M;
        out.wDay = (WORD)D;
        out.wHour = (WORD)h;
        out.wMinute = (WORD)m;
        out.wSecond = (WORD)sec;
        out.wMilliseconds = (n >= 7) ? (WORD)ms : 0;
        return true;
    }

    void UpsertTombstone(std::vector<Tombstone>& list, const std::wstring& id) {
        if (id.empty()) return;
        const std::wstring now = NotesStore_MakeId();
        for (auto& t : list) {
            if (t.id == id) {
                t.modified = now;   // удаление повторно — обновляем время
                return;
            }
        }
        list.push_back(Tombstone{ id, now });
    }

} // namespace

bool MarkTaskDeleted(const std::wstring& id) {
    UpsertTombstone(g_deletedTasks, id);
    size_t before = g_tasks.size();
    g_tasks.erase(
        std::remove_if(g_tasks.begin(), g_tasks.end(),
            [&](const Task& t) { return t.id == id; }),
        g_tasks.end());
    return g_tasks.size() != before;
}

bool MarkNoteDeleted(const std::wstring& id) {
    UpsertTombstone(g_deletedNotes, id);
    size_t before = g_notes.size();
    g_notes.erase(
        std::remove_if(g_notes.begin(), g_notes.end(),
            [&](const Note& n) { return n.id == id; }),
        g_notes.end());
    return g_notes.size() != before;
}

bool MarkCanvasDeleted(const std::wstring& id) {
    UpsertTombstone(g_deletedCanvases, id);
    size_t before = g_canvases.size();
    g_canvases.erase(
        std::remove_if(g_canvases.begin(), g_canvases.end(),
            [&](const Canvas& c) { return c.id == id; }),
        g_canvases.end());
    return g_canvases.size() != before;
}

void PruneTombstones() {
    SYSTEMTIME now{};
    GetSystemTime(&now);
    FILETIME nowFt{};
    if (!SystemTimeToFileTime(&now, &nowFt)) return;
    ULARGE_INTEGER nowU;
    nowU.LowPart = nowFt.dwLowDateTime;
    nowU.HighPart = nowFt.dwHighDateTime;

    const uint64_t kTicks90Days =
        10000000ULL * 60ULL * 60ULL * 24ULL * 90ULL;

    auto prune = [&](std::vector<Tombstone>& list) {
        list.erase(
            std::remove_if(list.begin(), list.end(),
                [&](const Tombstone& t) {
                    SYSTEMTIME st{};
                    if (!ParseTombstoneTs(t.modified, st)) return true;
                    FILETIME ft{};
                    if (!SystemTimeToFileTime(&st, &ft)) return true;
                    ULARGE_INTEGER u;
                    u.LowPart = ft.dwLowDateTime;
                    u.HighPart = ft.dwHighDateTime;
                    return nowU.QuadPart > u.QuadPart + kTicks90Days;
                }),
            list.end());
        };
    prune(g_deletedTasks);
    prune(g_deletedNotes);
    prune(g_deletedNoteFolders);
    prune(g_deletedCanvases);
}

// Единый этап синхронизации.
std::atomic<SyncStage> g_syncStage{ SyncStage::Idle };
std::wstring g_stageExtra;
int          g_stageCurrent = 0;
int          g_stageTotal = 0;

SYSTEMTIME g_lastSyncTime{};
bool       g_haveLastSync = false;
int        g_unsentChanges = 0;

std::atomic<bool> g_initialSyncPhase{ false };

std::wstring g_statusBase;
bool         g_statusIsError = false;
std::atomic<int> g_activeSyncOps{ 0 };

// Счётчик тиков автосохранения.
static int  g_tickCounter = 0;

// =============================================================
// Сервер Taskas: состояние протокола синхронизации.
// Только главный поток (кроме atomic-флагов, которые читает фон).
// =============================================================
static std::atomic<bool> g_serverSyncAgain{ false };  // пришёл запрос во время синка
static bool g_serverConflictRetry = false;            // уже делали полную сверку
// Снимок dirty-набора, отправленного текущим push (для CommitDirty).
static ServerSync::DirtySnapshot g_serverPendingDirty;
static bool g_serverBatchHasMore = false;             // остались пакеты push
static std::atomic<uint64_t> g_serverSessionGen{ 0 }; // поколение реквизитов сервера
static bool g_serverForceSnapshot = false;            // форсированная полная сверка
// F-01: server_newer-конфликты, чьи dirty-id нельзя перекрывать серверный
// полный снимок. Набор сохраняется от needsFullRepull до успешного persist
// форсированной сверки (аналог fullRepullExcludeKeys в Android).
static SnapshotOverlayPolicy::BoundExclusions g_serverForceExclude;

SYSTEMTIME App_NowTime() {
    SYSTEMTIME st{};
    GetLocalTime(&st);
    return st;
}

int App_ActiveSyncCount() { return g_activeSyncOps.load(); }

void App_SyncCountAcquire() {
    ++g_activeSyncOps;
    g_appBusy = true;
}

void App_SyncCountRelease() {
    int prev = --g_activeSyncOps;
    if (prev <= 0) {
        g_activeSyncOps = 0;
        g_appBusy = false;
    }
}

struct SyncCountGuard {
    SyncCountGuard() { App_SyncCountAcquire(); }
    ~SyncCountGuard() { App_SyncCountRelease(); }
    SyncCountGuard(const SyncCountGuard&) = delete;
    SyncCountGuard& operator=(const SyncCountGuard&) = delete;
};

// =============================================================
// RAII-обёртка для флага «идёт синхронизация».
// Гарантированно сбрасывает флаг, если PostMessage не доставил
// сообщение или std::thread не запустился.
// Release() вызывается, когда App_OnSyncDone сам сбросит флаг
// (после успешной доставки WM_APP_SYNC_DONE).
// =============================================================
struct SyncRunningGuard {
    std::atomic<bool>& flag;
    bool released = false;
    explicit SyncRunningGuard(std::atomic<bool>& f) : flag(f) {}
    ~SyncRunningGuard() { if (!released) flag = false; }
    void Release() { released = true; }
    SyncRunningGuard(const SyncRunningGuard&) = delete;
    SyncRunningGuard& operator=(const SyncRunningGuard&) = delete;
};

int SortRank(TaskState s) { return static_cast<int>(s); }

SYSTEMTIME TodayDate() {
    SYSTEMTIME st{};
    GetLocalTime(&st);
    st.wHour = st.wMinute = st.wSecond = st.wMilliseconds = 0;
    return st;
}

int DaysBetween(const SYSTEMTIME& a, const SYSTEMTIME& b) {
    FILETIME fa{}, fb{};
    SystemTimeToFileTime(&a, &fa);
    SystemTimeToFileTime(&b, &fb);
    ULARGE_INTEGER ua{}, ub{};
    ua.LowPart = fa.dwLowDateTime;  ua.HighPart = fa.dwHighDateTime;
    ub.LowPart = fb.dwLowDateTime;  ub.HighPart = fb.dwHighDateTime;
    const ULONGLONG DAY = 864000000000ULL;
    LONGLONG diff = (LONGLONG)(ub.QuadPart - ua.QuadPart);
    return (int)(diff / (LONGLONG)DAY);
}

void SortTasks() {
    SYSTEMTIME today = TodayDate();
    auto dueRank = [&](const Task& t) -> int {
        if (!t.hasDue) return 4;
        int diff = DaysBetween(today, t.due);
        if (diff < 0) return 0;
        if (diff == 0) return 1;
        if (diff == 1) return 2;
        return 3;
        };
    std::stable_sort(g_tasks.begin(), g_tasks.end(),
        [&](const Task& a, const Task& b) {
            int ra = SortRank(a.state);
            int rb = SortRank(b.state);
            if (ra != rb) return ra < rb;
            if (a.state == TaskState::Done) return a.id > b.id;
            int da = dueRank(a);
            int db = dueRank(b);
            if (da != db) return da < db;
            if (da == 0) {
                int daysA = -DaysBetween(today, a.due);
                int daysB = -DaysBetween(today, b.due);
                if (daysA != daysB) return daysA > daysB;
                return a.id > b.id;
            }
            if (da == 3) {
                int cmp = DaysBetween(today, a.due) - DaysBetween(today, b.due);
                if (cmp != 0) return cmp < 0;
                return a.id > b.id;
            }
            return a.id > b.id;
        });
}

// =============================================================
// Статус-бар
// =============================================================
void App_SetStatus(const std::wstring& text, bool isError) {
    g_statusBase = text;
    g_statusIsError = isError;
}

void App_SetSyncStage(SyncStage stage, const std::wstring& extra,
    int cur, int total)
{
    g_syncStage = stage;
    g_stageExtra = extra;
    g_stageCurrent = cur;
    g_stageTotal = total;
}

// =============================================================
// Задачи: оффлайн-режим и совместимые точки входа.
//
// В оффлайне отдельного «сохранения» не нужно: SQLite пишется при
// каждом изменении (IpcHandlers/NativeNoteWindow). Точки входа — тонкие
// обёртки над локальным слоем; вызовы в main.cpp не меняются.
// =============================================================
void App_SaveTasksAsync(bool autoSave) {
    if (g_syncMode == SyncMode::Server) {
        App_ServerSyncAsync();
        return;
    }
    // Оффлайн: данные уже в SQLite, сети нет.
    (void)autoSave;
}

void App_InitialSyncAsync() {
    if (g_syncMode == SyncMode::Server) {
        App_ServerSyncAsync();
        return;
    }
    g_lastSyncTime = App_NowTime();
    g_haveLastSync = true;
    App_SetSyncStage(SyncStage::Done);
}

// =============================================================
// Сервер Taskas: движок синхронизации (pull → apply → push).
// =============================================================

namespace {

    // Надгробие: обновить/добавить с конкретным временем (клиентский формат).
    void UpsertTombstoneLocal(std::vector<Tombstone>& list,
        const std::wstring& id, const std::wstring& ts)
    {
        if (id.empty()) return;
        const std::wstring when = ts.empty() ? NotesStore_MakeId() : ts;
        for (auto& t : list) {
            if (t.id == id) {
                if (when > t.modified) t.modified = when;
                return;
            }
        }
        list.push_back(Tombstone{ id, when });
    }

    // Применить дельты задач с LWW: сравниваем серверный updated_at
    // (уже переведённый в клиентский формат) с локальным modified.
    // resolved — id, которые больше не нужно отправлять на сервер.
    void ApplyServerTaskDeltas(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deletedTasks,
        std::vector<std::wstring>& resolved)
    {
        for (const auto& st : tasks) {
            auto it = std::find_if(g_tasks.begin(), g_tasks.end(),
                [&](const Task& t) { return t.id == st.id; });
            if (it != g_tasks.end()) {
                // Сервер новее или равен — берём серверную версию.
                // Равенство = наш собственный push вернулся эхом — синхронно.
                if (st.modified >= it->modified) {
                    *it = st;
                    resolved.push_back(st.id);
                }
                // Иначе локальная правка новее — останется dirty и уйдёт push'ем.
                continue;
            }
            auto tomb = std::find_if(g_deletedTasks.begin(), g_deletedTasks.end(),
                [&](const Tombstone& t) { return t.id == st.id; });
            if (tomb != g_deletedTasks.end()) {
                if (tomb->modified > st.modified) {
                    continue;   // локальное удаление новее — не воскрешаем
                }
                g_deletedTasks.erase(tomb);
            }
            g_tasks.push_back(st);
            resolved.push_back(st.id);
        }
        for (const auto& dt : deletedTasks) {
            auto it = std::find_if(g_tasks.begin(), g_tasks.end(),
                [&](const Task& t) { return t.id == dt.id; });
            if (it != g_tasks.end()) {
                if (it->modified > dt.modified) {
                    continue;   // локальная правка новее удаления — уйдёт на сервер
                }
                g_tasks.erase(it);
                UpsertTombstoneLocal(g_deletedTasks, dt.id, dt.modified);
                resolved.push_back(dt.id);
                continue;
            }
            auto tomb = std::find_if(g_deletedTasks.begin(), g_deletedTasks.end(),
                [&](const Tombstone& t) { return t.id == dt.id; });
            if (tomb == g_deletedTasks.end()) {
                UpsertTombstoneLocal(g_deletedTasks, dt.id, dt.modified);
            }
            else if (dt.modified > tomb->modified) {
                tomb->modified = dt.modified;
            }
            resolved.push_back(dt.id);
        }
    }

    // Заметки: метаданные (notes) и текст (note_texts) приходят и подтверждаются
    // раздельно; у каждой части свой timestamp, dirty и presence.
    void ApplyServerNoteDeltas(const std::vector<ServerNoteDelta>& deltas,
        const std::vector<Tombstone>& deletedNotes,
        std::vector<std::wstring>& resolvedMeta,
        std::vector<std::wstring>& resolvedText)
    {
        for (const auto& d : deltas) {
            const std::wstring& id = d.note.id;
            if (id.empty() || (!d.hasMeta && !d.hasText)) continue;
            auto it = std::find_if(g_notes.begin(), g_notes.end(),
                [&](const Note& n) { return n.id == id; });
            if (it != g_notes.end()) {
                if (d.hasMeta && !d.note.modified.empty()) {
                    if (d.note.modified >= it->modified) {
                        it->title = d.note.title;   // пустой title — валидное значение
                        it->folderId = d.note.folderId;
                        it->modified = d.note.modified;
                        resolvedMeta.push_back(id);
                    }
                }
                if (d.hasText && !d.textModified.empty()) {
                    const bool localHas = it->hasText && !it->textModified.empty();
                    if (!localHas || d.textModified >= it->textModified) {
                        it->text = d.note.text;
                        it->textModified = d.textModified;
                        it->hasText = true;
                        resolvedText.push_back(id);
                    }
                }
                continue;
            }
            // Локальной живой заметки нет. Текст без метаданных не создаёт
            // заметку (осиротевшая строка note_texts).
            if (!d.hasMeta || d.note.modified.empty()) continue;
            auto tomb = std::find_if(g_deletedNotes.begin(), g_deletedNotes.end(),
                [&](const Tombstone& t) { return t.id == id; });
            if (tomb != g_deletedNotes.end()) {
                if (tomb->modified > d.note.modified) {
                    continue;   // локальное удаление новее/важнее — не воскрешаем
                }
                g_deletedNotes.erase(tomb);
            }
            Note n;
            n.id = id;
            n.title = d.note.title;
            n.folderId = d.note.folderId;
            n.modified = d.note.modified;
            n.hasText = false;
            resolvedMeta.push_back(id);
            if (d.hasText && !d.textModified.empty()) {
                n.text = d.note.text;
                n.textModified = d.textModified;
                n.hasText = true;
                resolvedText.push_back(id);
            }
            g_notes.push_back(std::move(n));
        }
        for (const auto& dt : deletedNotes) {
            auto it = std::find_if(g_notes.begin(), g_notes.end(),
                [&](const Note& n) { return n.id == dt.id; });
            if (it != g_notes.end()) {
                if (it->modified > dt.modified) {
                    continue;
                }
                const std::wstring id = it->id;
                g_notes.erase(it);
                UpsertTombstoneLocal(g_deletedNotes, id, dt.modified);
                resolvedMeta.push_back(id);
                resolvedText.push_back(id);
                continue;
            }
            auto tomb = std::find_if(g_deletedNotes.begin(), g_deletedNotes.end(),
                [&](const Tombstone& t) { return t.id == dt.id; });
            if (tomb == g_deletedNotes.end()) {
                UpsertTombstoneLocal(g_deletedNotes, dt.id, dt.modified);
            }
            else if (dt.modified > tomb->modified) {
                tomb->modified = dt.modified;
            }
            resolvedMeta.push_back(dt.id);
            resolvedText.push_back(dt.id);
        }
    }

    // Папки заметок: LWW по modified. При удалении папки заметки, которые
    // ещё ссылаются на неё, поднимаем к её родителю (если приложение удаления
    // не успело прислать их обновление отдельно).
    void ApplyServerFolderDeltas(const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedFolders,
        std::vector<std::wstring>& resolved)
    {
        for (const auto& sf : folders) {
            auto it = std::find_if(g_noteFolders.begin(), g_noteFolders.end(),
                [&](const NoteFolder& f) { return f.id == sf.id; });
            if (it != g_noteFolders.end()) {
                if (sf.modified >= it->modified) {
                    *it = sf;
                    resolved.push_back(sf.id);
                }
                continue;
            }
            auto tomb = std::find_if(g_deletedNoteFolders.begin(),
                g_deletedNoteFolders.end(),
                [&](const Tombstone& t) { return t.id == sf.id; });
            if (tomb != g_deletedNoteFolders.end()) {
                if (tomb->modified > sf.modified) continue;
                g_deletedNoteFolders.erase(tomb);
            }
            g_noteFolders.push_back(sf);
            resolved.push_back(sf.id);
        }
        for (const auto& dt : deletedFolders) {
            auto it = std::find_if(g_noteFolders.begin(), g_noteFolders.end(),
                [&](const NoteFolder& f) { return f.id == dt.id; });
            if (it != g_noteFolders.end()) {
                if (it->modified > dt.modified) continue;
                std::wstring parent = it->parentId;
                if (!parent.empty() &&
                    std::none_of(g_noteFolders.begin(), g_noteFolders.end(),
                        [&](const NoteFolder& f) { return f.id == parent; })) {
                    parent.clear();
                }
                g_noteFolders.erase(it);
                const std::wstring now = NotesStore_MakeId();
                for (auto& n : g_notes) {
                    if (n.folderId == dt.id) {
                        n.folderId = parent;
                        n.modified = now;
                        ServerSync::MarkNoteMetaDirty(n.id);
                    }
                }
                UpsertTombstoneLocal(g_deletedNoteFolders, dt.id, dt.modified);
                resolved.push_back(dt.id);
                continue;
            }
            auto tomb = std::find_if(g_deletedNoteFolders.begin(),
                g_deletedNoteFolders.end(),
                [&](const Tombstone& t) { return t.id == dt.id; });
            if (tomb == g_deletedNoteFolders.end()) {
                UpsertTombstoneLocal(g_deletedNoteFolders, dt.id, dt.modified);
            }
            else if (dt.modified > tomb->modified) {
                tomb->modified = dt.modified;
            }
            resolved.push_back(dt.id);
        }
    }

    // Холсты: документ целиком, LWW по modified.
    void ApplyServerCanvasDeltas(const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases,
        std::vector<std::wstring>& resolved)
    {
        for (const auto& sc : canvases) {
            auto it = std::find_if(g_canvases.begin(), g_canvases.end(),
                [&](const Canvas& c) { return c.id == sc.id; });
            if (it != g_canvases.end()) {
                if (sc.modified >= it->modified) {
                    *it = sc;
                    resolved.push_back(sc.id);
                }
                continue;
            }
            auto tomb = std::find_if(g_deletedCanvases.begin(),
                g_deletedCanvases.end(),
                [&](const Tombstone& t) { return t.id == sc.id; });
            if (tomb != g_deletedCanvases.end()) {
                if (tomb->modified > sc.modified) continue;
                g_deletedCanvases.erase(tomb);
            }
            g_canvases.push_back(sc);
            resolved.push_back(sc.id);
        }
        for (const auto& dt : deletedCanvases) {
            auto it = std::find_if(g_canvases.begin(), g_canvases.end(),
                [&](const Canvas& c) { return c.id == dt.id; });
            if (it != g_canvases.end()) {
                if (it->modified > dt.modified) continue;
                g_canvases.erase(it);
                UpsertTombstoneLocal(g_deletedCanvases, dt.id, dt.modified);
                resolved.push_back(dt.id);
                continue;
            }
            auto tomb = std::find_if(g_deletedCanvases.begin(),
                g_deletedCanvases.end(),
                [&](const Tombstone& t) { return t.id == dt.id; });
            if (tomb == g_deletedCanvases.end()) {
                UpsertTombstoneLocal(g_deletedCanvases, dt.id, dt.modified);
            }
            else if (dt.modified > tomb->modified) {
                tomb->modified = dt.modified;
            }
            resolved.push_back(dt.id);
        }
    }

    // id, которые можно снять с учёта (dirty/outbox) только после успешного
    // сохранения применённого состояния и ревизии в SQLite.
    struct AppliedAcks {
        std::vector<std::wstring> tasks;
        std::vector<std::wstring> noteMeta;
        std::vector<std::wstring> noteText;
        std::vector<std::wstring> folders;
        std::vector<std::wstring> canvases;
    };

    void ApplyAcks(const AppliedAcks& acks) {
        for (const auto& id : acks.tasks) ServerSync::UnmarkTaskDirty(id);
        for (const auto& id : acks.noteMeta) ServerSync::UnmarkNoteMetaDirty(id);
        for (const auto& id : acks.noteText) ServerSync::UnmarkNoteTextDirty(id);
        for (const auto& id : acks.folders) ServerSync::UnmarkFolderDirty(id);
        for (const auto& id : acks.canvases) ServerSync::UnmarkCanvasDirty(id);
    }

    // Применить все дельты (pull или ответ push) к локальному состоянию.
    // Подтверждаемые id возвращаются в acks; снимать их с учёта до успешной
    // записи нельзя.
    void ApplyServerDeltas(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deletedTasks,
        const std::vector<ServerNoteDelta>& notes,
        const std::vector<Tombstone>& deletedNotes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedFolders,
        const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases,
        AppliedAcks& acks)
    {
        ApplyServerTaskDeltas(tasks, deletedTasks, acks.tasks);
        ApplyServerFolderDeltas(folders, deletedFolders, acks.folders);
        ApplyServerNoteDeltas(notes, deletedNotes, acks.noteMeta, acks.noteText);
        ApplyServerCanvasDeltas(canvases, deletedCanvases, acks.canvases);

        SortTasks();
    }

    std::vector<SnapshotOverlayPolicy::ConflictRef> ConflictRefsFromPayload(
        const std::vector<ServerConflictInfo>& conflicts)
    {
        std::vector<SnapshotOverlayPolicy::ConflictRef> refs;
        refs.reserve(conflicts.size());
        for (const auto& c : conflicts) {
            refs.push_back(SnapshotOverlayPolicy::ConflictRef{ c.entity, c.id, c.reason });
        }
        return refs;
    }

    // F-01: server_newer-конфликты текущего push → множества id, которые при
    // полной сверке не перекрываются локальными dirty-версиями.
    SnapshotOverlayPolicy::BoundExclusions BoundExclusionsFromConflicts(
        const std::vector<ServerConflictInfo>& conflicts)
    {
        const auto refs = ConflictRefsFromPayload(conflicts);
        // W-1: поколения — из отправленного пакета g_serverPendingDirty, а не
        // из текущего состояния: правка, сделанная во время push/после
        // конфликта, имеет другое поколение и не должна исключаться.
        return SnapshotOverlayPolicy::BindFromServerNewerConflicts(refs,
            g_serverPendingDirty.taskGens, g_serverPendingDirty.noteMetaGens,
            g_serverPendingDirty.noteTextGens, g_serverPendingDirty.folderGens,
            g_serverPendingDirty.canvasGens);
    }

    // Полная сверка после reset_required: база — полный снимок сервера,
    // поверх применяются только локальные dirty-операции (они уйдут push'ем).
    // Clean-сущности, отсутствующие в снимке, удаляются; более старые
    // серверные версии заменяют clean-локальные.
    void ApplyServerFullSnapshot(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deletedTasks,
        const std::vector<ServerNoteDelta>& notes,
        const std::vector<Tombstone>& deletedNotes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedFolders,
        const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases,
        AppliedAcks& acks,
        const SnapshotOverlayPolicy::BoundExclusions& excludeBound)
    {
        const ServerSync::DirtySnapshot before = ServerSync::SnapshotDirty();
        // W-1: исключение действует только для того же поколения dirty, что
        // было на момент конфликта. Новая правка (другое поколение) перекрывает
        // серверный снимок и остаётся dirty для следующего push.
        const SnapshotOverlayPolicy::Exclusions exclude =
            SnapshotOverlayPolicy::ActiveExclusions(excludeBound,
                before.taskGens, before.noteMetaGens, before.noteTextGens,
                before.folderGens, before.canvasGens);

        // ---- Задачи ----
        {
            auto merged = SnapshotOverlayPolicy::MergeEntities<Task, Tombstone>(
                tasks, deletedTasks, g_tasks, g_deletedTasks,
                exclude.tasks,
                [](const std::wstring& id) { return ServerSync::IsTaskDirty(id); },
                before.taskGens);
            g_tasks = std::move(merged.live);
            g_deletedTasks = std::move(merged.deleted);
            acks.tasks.insert(acks.tasks.end(), merged.acks.begin(), merged.acks.end());
        }

        // ---- Заметки: метаданные и текст раздельно ----
        {
            std::vector<NoteSnapshotMerge::ServerNote> srvNotes;
            for (const auto& d : notes) {
                NoteSnapshotMerge::ServerNote sn;
                sn.id = d.note.id;
                if (d.hasMeta) {
                    sn.hasMeta = true;
                    sn.title = d.note.title;
                    sn.folderId = d.note.folderId;
                    sn.modified = d.note.modified;
                }
                if (d.hasText) {
                    sn.hasText = true;
                    sn.text = d.note.text;
                    sn.textModified = d.textModified;
                }
                srvNotes.push_back(std::move(sn));
            }
            std::vector<NoteSnapshotMerge::Tombstone> srvDel, locDel;
            for (const auto& t : deletedNotes) srvDel.push_back({ t.id, t.modified });
            std::vector<NoteSnapshotMerge::Note> locNotes;
            for (const auto& n : g_notes) {
                NoteSnapshotMerge::Note ln;
                ln.id = n.id;
                ln.title = n.title;
                ln.folderId = n.folderId;
                ln.modified = n.modified;
                ln.text = n.text;
                ln.textModified = n.textModified;
                ln.hasText = n.hasText;
                locNotes.push_back(std::move(ln));
            }
            for (const auto& t : g_deletedNotes) locDel.push_back({ t.id, t.modified });
            std::set<std::wstring> dirtyMeta, dirtyText;
            // F-01: server_newer id не перекрывают серверный снимок — исключаем
            // их из dirty-набора до Merge (метаданные и текст раздельно).
            SnapshotOverlayPolicy::FilterNoteDirty(
                before.noteMetaGens, before.noteTextGens, exclude, dirtyMeta, dirtyText);

            const NoteSnapshotMerge::Result merged =
                NoteSnapshotMerge::Merge(srvNotes, srvDel, locNotes, locDel,
                    dirtyMeta, dirtyText);

            g_notes.clear();
            for (const auto& mn : merged.notes) {
                Note n;
                n.id = mn.id;
                n.title = mn.title;
                n.folderId = mn.folderId;
                n.modified = mn.modified;
                n.text = mn.text;
                n.textModified = mn.textModified;
                n.hasText = mn.hasText;
                g_notes.push_back(std::move(n));
            }
            g_deletedNotes.clear();
            for (const auto& mt : merged.deletedNotes) {
                g_deletedNotes.push_back(Tombstone{ mt.id, mt.modified });
            }
            acks.noteMeta.insert(acks.noteMeta.end(),
                merged.clearMeta.begin(), merged.clearMeta.end());
            acks.noteText.insert(acks.noteText.end(),
                merged.clearText.begin(), merged.clearText.end());
            // Правка текста заметки, неизвестной снимку сервера: чтобы она
            // уехала, её метаданные тоже должны попасть в push.
            for (const auto& id : merged.markMeta) {
                if (!exclude.noteMeta.count(id)) ServerSync::MarkNoteMetaDirty(id);
            }
        }

        // ---- Папки заметок ----
        {
            auto merged = SnapshotOverlayPolicy::MergeEntities<NoteFolder, Tombstone>(
                folders, deletedFolders, g_noteFolders, g_deletedNoteFolders,
                exclude.folders,
                [](const std::wstring& id) { return ServerSync::IsFolderDirty(id); },
                before.folderGens);
            g_noteFolders = std::move(merged.live);
            g_deletedNoteFolders = std::move(merged.deleted);
            acks.folders.insert(acks.folders.end(), merged.acks.begin(), merged.acks.end());
        }

        // ---- Холсты ----
        {
            auto merged = SnapshotOverlayPolicy::MergeEntities<Canvas, Tombstone>(
                canvases, deletedCanvases, g_canvases, g_deletedCanvases,
                exclude.canvases,
                [](const std::wstring& id) { return ServerSync::IsCanvasDirty(id); },
                before.canvasGens);
            g_canvases = std::move(merged.live);
            g_deletedCanvases = std::move(merged.deleted);
            acks.canvases.insert(acks.canvases.end(), merged.acks.begin(), merged.acks.end());
        }
        SortTasks();
    }

    // Атомарно сохранить локальное состояние и ревизию сервера одной
    // транзакцией SQLite. false — ничего не записано, ревизия не сдвинута.
    bool PersistServerLocalState(const std::wstring& rev) {
        return SqlStore::SaveServerState(g_tasks, g_deletedTasks,
            g_notes, g_noteFolders, g_deletedNotes, g_deletedNoteFolders,
            g_canvases, g_deletedCanvases, rev);
    }

    // Разослать результат синхронизации во все открытые окна заметок.
    // Окно заметки после SAVE_NOTE_TEXT показывает «Синхронизация ...» и ждёт
    // именно NOTE_SYNCED (ui/src/components/NoteWindow.tsx: isNOTE_SYNCED);
    // сообщение глобальное (без id) — окна, которые ничего не ждут, его
    // игнорируют.
    void BroadcastNoteSynced(bool ok, const std::wstring& err) {
        struct SyncCtx { bool ok; std::wstring err; };
        SyncCtx ctx{ ok, err };
        OutputDebugStringW((ok ? L"[AppSync] NOTE_SYNCED ok\n"
            : L"[AppSync] NOTE_SYNCED fail\n"));
        EnumThreadWindows(GetCurrentThreadId(),
            [](HWND hwnd, LPARAM lp) -> BOOL {
                wchar_t cls[64] = {};
                GetClassNameW(hwnd, cls, 64);
                if (wcscmp(cls, L"NativeNoteWindowClass") == 0) {
                    SyncCtx* c = (SyncCtx*)lp;
                    auto* heap = new std::pair<bool, std::wstring>(c->ok, c->err);
                    if (!PostMessage(hwnd, WM_APP_NOTE_SYNCED,
                        c->ok ? 1 : 0, (LPARAM)heap)) {
                        delete heap;
                    }
                }
                return TRUE;
            }, (LPARAM)&ctx);
    }

    void FinishServerCycleOk() {
        g_syncRunning = false;
        g_lastSyncTime = App_NowTime();
        g_haveLastSync = true;
        g_unsentChanges = 0;
        g_serverConflictRetry = false;
        g_serverForceSnapshot = false;
        g_serverForceExclude.clear();
        PruneTombstones();
        App_SetSyncStage(SyncStage::Done);
        // Серверный цикл завершён — снимаем в окнах заметок статус
        // «Синхронизация ...». Если за время цикла заметку пометили заново
        // (её текст ещё не отправлен), НЕ рапортуем успех: следующий цикл
        // (ServerMaybeRunAgain) дошлёт её и уведомит окна — иначе окно
        // показало бы «Синхронизировано» до фактической отправки.
        ServerSync::DirtySnapshot pending = ServerSync::SnapshotDirty();
        const bool pendingNotes = !pending.ids.noteMetaIds.empty() ||
            !pending.ids.noteTextIds.empty() ||
            !pending.ids.folderIds.empty();
        if (!pendingNotes) {
            BroadcastNoteSynced(true, L"");
        }
        else {
            OutputDebugStringW(L"[AppSync] NOTE_SYNCED deferred: unsent notes exist\n");
        }
    }

    void FinishServerCycleError(const std::wstring& err) {
        g_syncRunning = false;
        g_initialSyncPhase = false;
        g_unsentChanges = 0;
        App_SetSyncStage(SyncStage::Error,
            err.empty() ? Tr(L"lng_failed_sync_taskas_server") : err);
        // Сообщаем окнам заметок, что синхронизация не удалась
        // (UI покажет «Сохранено локально (синхронизация не удалась)»).
        BroadcastNoteSynced(false,
            err.empty() ? Tr(L"lng_failed_sync_taskas_server") : err);
    }

    // Если во время синка запросили ещё один — запускаем новый цикл.
    void ServerMaybeRunAgain() {
        if (g_serverSyncAgain.exchange(false)) {
            App_ServerSyncAsync();
        }
    }

    void StartServerPush();

    // ---- Владелец локального набора: (нормализованный URL сервера, login) ----
    std::wstring TrimOwnerText(const std::wstring& s) {
        const size_t b = s.find_first_not_of(L" \t\r\n");
        if (b == std::wstring::npos) return L"";
        const size_t e = s.find_last_not_of(L" \t\r\n");
        return s.substr(b, e - b + 1);
    }

    std::wstring NormalizeOwnerUrl(std::wstring url) {
        url = TrimOwnerText(url);
        while (!url.empty() && url.back() == L'/') url.pop_back();
        const size_t scheme = url.find(L"://");
        if (scheme != std::wstring::npos) {
            size_t hostEnd = url.find_first_of(L"/?#", scheme + 3);
            if (hostEnd == std::wstring::npos) hostEnd = url.size();
            for (size_t i = 0; i < hostEnd; ++i) {
                wchar_t& c = url[i];
                if (c >= L'A' && c <= L'Z') c = (wchar_t)(c - L'A' + L'a');
            }
        }
        return url;
    }

    // login на сервере сравнивается без учёта регистра (utf8mb4_unicode_ci),
    // поэтому и владелец нормализуется так же, как хост.
    std::wstring NormalizeOwnerLogin(std::wstring login) {
        for (wchar_t& c : login) {
            if (c >= L'A' && c <= L'Z') c = (wchar_t)(c - L'A' + L'a');
        }
        return login;
    }

    std::wstring ServerOwnerKey() {
        return NormalizeOwnerUrl(g_serverUrl) + L"\n" + NormalizeOwnerLogin(g_serverLogin);
    }

    enum class OwnerBinding { Bound, Mismatch };

    OwnerBinding EnsureServerOwnerBound() {
        if (!SqlStore::IsReady()) return OwnerBinding::Bound;
        const std::wstring key = ServerOwnerKey();
        std::wstring saved;
        if (SqlStore::SyncStateGet(L"server.owner", saved) && !saved.empty())
            return saved == key ? OwnerBinding::Bound : OwnerBinding::Mismatch;
        return OwnerBinding::Bound;
    }

} // namespace

void App_ServerResumeIfPending() {
    if (g_syncMode != SyncMode::Server) return;
    if (g_syncRunning.load()) return;
    if (!g_serverSyncAgain.exchange(false)) return;
    App_ServerSyncAsync();
}

void App_OnServerCredentialsChanged() {
    // Любая смена реквизитов отсекает ответы уже запущенных циклов.
    ++g_serverSessionGen;
}

void App_ServerSyncAsync() {
    if (g_syncRunning.exchange(true)) {
        g_serverSyncAgain = true;
        return;
    }
    if (!ServerSync::IsConfigured()) {
        FinishServerCycleError(
            Tr(L"lng_taskas_server_fill_address_login_password_settings"));
        return;
    }
    if (EnsureServerOwnerBound() == OwnerBinding::Mismatch) {
        FinishServerCycleError(
            Tr(L"lng_server_account_mismatch_local_data_belongs_other_account"));
        return;
    }
    // Снимок base_rev (хранится в sync_state, читается ServerSync).
    const std::wstring baseRev = ServerSync::GetBaseRev();
    const uint64_t sessionGen = g_serverSessionGen.load();
    // Владелец, от имени которого запущен этот цикл: успешная аутентификация
    // фиксирует его, даже если ответ придёт после смены реквизитов.
    const std::wstring ownerKey = ServerOwnerKey();

    App_SetSyncStage(SyncStage::Connecting);
    HWND hwnd = g_hMainWnd;
    taskas_server::Config cfg = ServerSync::MakeConfig();

    try {
        std::thread([hwnd, cfg, baseRev, sessionGen, ownerKey]() {
            SyncCountGuard countGuard;
            SyncRunningGuard syncGuard(g_syncRunning);

            auto* payload = new SyncDonePayload();
            payload->serverMode = true;
            payload->serverPushPhase = false;
            payload->serverSessionGen = sessionGen;
            payload->serverOwnerKey = ownerKey;

            ServerSync::PullResult pr;
            bool ok = false;
            try {
                ok = ServerSync::PullFrom(cfg, baseRev, pr);
            }
            catch (...) {
                pr.error = Tr(L"lng_exception_reading_data_server");
            }

            payload->ok = ok;
            payload->serverRev = std::move(pr.rev);
            payload->serverResetRequired = pr.resetRequired;
            payload->serverError = std::move(pr.error);
            payload->serverTasks = std::move(pr.tasks);
            payload->serverDeletedTasks = std::move(pr.deletedTasks);
            payload->serverNotes = std::move(pr.noteDeltas);
            payload->serverDeletedNotes = std::move(pr.deletedNotes);
            payload->serverFolders = std::move(pr.folders);
            payload->serverDeletedFolders = std::move(pr.deletedFolders);
            payload->serverCanvases = std::move(pr.canvases);
            payload->serverDeletedCanvases = std::move(pr.deletedCanvases);
            payload->serverHasQuickSearch = pr.hasQuickSearch;
            payload->serverQuickSearch = std::move(pr.quickSearch);
            payload->serverQuickSearchModified = std::move(pr.quickSearchModified);

            if (hwnd && IsWindow(hwnd) &&
                PostMessage(hwnd, WM_APP_SYNC_DONE, 0, (LPARAM)payload))
            {
                syncGuard.Release();   // флаг сбросит главный поток
            }
            else {
                delete payload;
            }
            }).detach();
    }
    catch (...) {
        FinishServerCycleError(Tr(L"lng_failed_start_server_sync_thread"));
    }
}

namespace {

    // Push: отправляем полные объекты по dirty-id в фоне и применяем ответ.
    void StartServerPush() {
        ServerSync::DirtySnapshot snap = ServerSync::SnapshotDirty();
        if (snap.ids.taskIds.empty() && snap.ids.noteMetaIds.empty() &&
            snap.ids.noteTextIds.empty() &&
            snap.ids.folderIds.empty() && snap.ids.canvasIds.empty() &&
            !snap.ids.settings) {
            FinishServerCycleOk();
            ServerMaybeRunAgain();
            return;
        }
        if (g_syncRunning.exchange(true)) {
            g_serverSyncAgain = true;
            return;
        }

        App_SetSyncStage(SyncStage::NotesApplying);
        HWND hwnd = g_hMainWnd;
        taskas_server::Config cfg = ServerSync::MakeConfig();
        // Снимок quick_search: фон не читает g_* (только главный поток).
        const std::wstring quickSearch = g_tasksQuickSearch;
        const std::wstring quickSearchModified = g_tasksQuickSearchModified;

        // Снимки локального состояния: фон g_tasks/g_notes не читает.
        std::vector<Task>      tasks = g_tasks;
        std::vector<Tombstone> delTasks = g_deletedTasks;
        std::vector<Note>      notes = g_notes;
        std::vector<Tombstone> delNotes = g_deletedNotes;
        std::vector<NoteFolder> folders = g_noteFolders;
        std::vector<Tombstone> delFolders = g_deletedNoteFolders;
        std::vector<Canvas> canvases = g_canvases;
        std::vector<Tombstone> delCanvases = g_deletedCanvases;
        bool hasMoreBatches = false;
        ServerSync::DirtySnapshot batch = ServerSync::SelectPushBatch(snap,
            quickSearch, tasks, delTasks, notes, delNotes, folders, delFolders,
            canvases, delCanvases, hasMoreBatches);
        g_serverPendingDirty = batch;
        g_serverBatchHasMore = hasMoreBatches;
        if (batch.ids.taskIds.empty() && batch.ids.noteMetaIds.empty() &&
            batch.ids.noteTextIds.empty() && batch.ids.folderIds.empty() &&
            batch.ids.canvasIds.empty() && !batch.ids.settings) {
            g_syncRunning = false;
            FinishServerCycleOk();
            ServerMaybeRunAgain();
            return;
        }
        const uint64_t sessionGen = g_serverSessionGen.load();
        const std::wstring ownerKey = ServerOwnerKey();

        try {
            std::thread([hwnd, cfg,
                snap = std::move(batch),
                quickSearch,
                quickSearchModified,
                sessionGen,
                ownerKey,
                tasks = std::move(tasks),
                delTasks = std::move(delTasks),
                notes = std::move(notes),
                delNotes = std::move(delNotes),
                folders = std::move(folders),
                delFolders = std::move(delFolders),
                canvases = std::move(canvases),
                delCanvases = std::move(delCanvases)]()
                {
                    SyncCountGuard countGuard;
                    SyncRunningGuard syncGuard(g_syncRunning);

                    auto* payload = new SyncDonePayload();
                    payload->serverMode = true;
                    payload->serverPushPhase = true;
                    payload->serverSessionGen = sessionGen;
                    payload->serverOwnerKey = ownerKey;

                    ServerSync::PushOutcome outcome;
                    std::wstring rev, err;
                    bool ok = false;
                    try {
                        ok = ServerSync::Push(cfg, snap.ids, quickSearch, quickSearchModified, tasks,
                            delTasks, notes, delNotes, folders, delFolders,
                            canvases, delCanvases,
                            rev, err, &outcome);
                    }
                    catch (...) {
                        err = Tr(L"lng_exception_sending_changes_server");
                    }

                    payload->ok = ok;
                    payload->serverRev = std::move(rev);
                    payload->serverError = std::move(err);
                    payload->serverNeedsFullRepull = outcome.needsFullRepull;
                    // reset_required обрабатывается внутри Push: отклонённый
                    // push не подтверждается, клиент делает полный pull
                    // (base_rev=0) и повторяет push. Поле — для диагностики;
                    // при успехе дельты выше уже содержат полный снимок.
                    payload->serverResetRequired = outcome.resetRequired;
                    payload->serverConflicts = std::move(outcome.conflicts);
                    payload->serverSkippedTaskIds = std::move(outcome.skipped.taskIds);
                    payload->serverSkippedNoteMetaIds = std::move(outcome.skipped.noteMetaIds);
                    payload->serverSkippedNoteTextIds = std::move(outcome.skipped.noteTextIds);
                    payload->serverSkippedFolderIds = std::move(outcome.skipped.folderIds);
                    payload->serverSkippedCanvasIds = std::move(outcome.skipped.canvasIds);
                    payload->serverSkipReason = std::move(outcome.skipped.reason);
                    payload->serverTasks = std::move(outcome.tasks);
                    payload->serverDeletedTasks = std::move(outcome.deletedTasks);
                    payload->serverNotes = std::move(outcome.noteDeltas);
                    payload->serverDeletedNotes = std::move(outcome.deletedNotes);
                    payload->serverFolders = std::move(outcome.folders);
                    payload->serverDeletedFolders = std::move(outcome.deletedFolders);
                    payload->serverCanvases = std::move(outcome.canvases);
                    payload->serverDeletedCanvases = std::move(outcome.deletedCanvases);
                    payload->serverHasQuickSearch = outcome.hasQuickSearch;
                    payload->serverQuickSearch = std::move(outcome.quickSearch);
                    payload->serverQuickSearchModified = std::move(outcome.quickSearchModified);

                    if (hwnd && IsWindow(hwnd) &&
                        PostMessage(hwnd, WM_APP_SYNC_DONE, 0, (LPARAM)payload))
                    {
                        syncGuard.Release();
                    }
                    else {
                        delete payload;
                    }
                }).detach();
        }
        catch (...) {
            FinishServerCycleError(
                Tr(L"lng_failed_start_change_upload_thread"));
        }
    }

    // Главный поток: обработать результат фоновой фазы серверного синка.
    // Человекочитаемая причина отказа сервера.
    std::wstring ServerConflictReasonText(const std::wstring& reason) {
        if (reason == L"limit_exceeded" || reason == L"note_too_large" ||
            reason == L"text_too_large" || reason == L"too_large" ||
            reason == L"field_too_long") {
            return Tr(L"lng_size_limit_exceeded");
        }
        if (reason == L"note_missing") return Tr(L"lng_note_found_may_deleted");
        if (reason == L"invalid_folder_id") return Tr(L"lng_invalid_folder_nesting");
        if (reason == L"payload_too_large") return Tr(L"lng_payload_too_large");
        if (reason == L"folder_has_children") {
            return Tr(L"lng_folder_nested_subfolders");
        }
        if (reason == L"folder_cycle") return Tr(L"lng_invalid_folder_nesting");
        if (reason == L"invalid_id") return Tr(L"lng_invalid_identifier");
        if (reason == L"quota_exceeded") return Tr(L"lng_storage_quota_exceeded");
        if (reason == L"not_authorized" || reason == L"unauthorized") {
            return Tr(L"lng_not_authorized");
        }
        if (reason.empty()) return Tr(L"lng_rejected_server");
        return reason;
    }

    // Убрать из снимка dirty-набора id, которые сервер отклонил
    // (они должны остаться dirty и уйти следующим циклом).
    void DropFromDirtySnapshot(ServerSync::DirtySnapshot& snap,
        const std::vector<std::wstring>& taskIds,
        const std::vector<std::wstring>& noteMetaIds,
        const std::vector<std::wstring>& noteTextIds,
        const std::vector<std::wstring>& folderIds,
        const std::vector<std::wstring>& canvasIds)
    {
        auto isDropped = [](const std::wstring& id,
            const std::vector<std::wstring>& drop) {
                return std::find(drop.begin(), drop.end(), id) != drop.end();
            };
        snap.ids.taskIds.erase(std::remove_if(snap.ids.taskIds.begin(),
            snap.ids.taskIds.end(),
            [&](const std::wstring& id) { return isDropped(id, taskIds); }),
            snap.ids.taskIds.end());
        snap.taskGens.erase(std::remove_if(snap.taskGens.begin(),
            snap.taskGens.end(),
            [&](const std::pair<std::wstring, uint64_t>& kv) {
                return isDropped(kv.first, taskIds); }),
            snap.taskGens.end());
        snap.ids.noteMetaIds.erase(std::remove_if(snap.ids.noteMetaIds.begin(),
            snap.ids.noteMetaIds.end(),
            [&](const std::wstring& id) { return isDropped(id, noteMetaIds); }),
            snap.ids.noteMetaIds.end());
        snap.noteMetaGens.erase(std::remove_if(snap.noteMetaGens.begin(),
            snap.noteMetaGens.end(),
            [&](const std::pair<std::wstring, uint64_t>& kv) {
                return isDropped(kv.first, noteMetaIds); }),
            snap.noteMetaGens.end());
        snap.ids.noteTextIds.erase(std::remove_if(snap.ids.noteTextIds.begin(),
            snap.ids.noteTextIds.end(),
            [&](const std::wstring& id) { return isDropped(id, noteTextIds); }),
            snap.ids.noteTextIds.end());
        snap.noteTextGens.erase(std::remove_if(snap.noteTextGens.begin(),
            snap.noteTextGens.end(),
            [&](const std::pair<std::wstring, uint64_t>& kv) {
                return isDropped(kv.first, noteTextIds); }),
            snap.noteTextGens.end());
        snap.ids.folderIds.erase(std::remove_if(snap.ids.folderIds.begin(),
            snap.ids.folderIds.end(),
            [&](const std::wstring& id) { return isDropped(id, folderIds); }),
            snap.ids.folderIds.end());
        snap.folderGens.erase(std::remove_if(snap.folderGens.begin(),
            snap.folderGens.end(),
            [&](const std::pair<std::wstring, uint64_t>& kv) {
                return isDropped(kv.first, folderIds); }),
            snap.folderGens.end());
        snap.ids.canvasIds.erase(std::remove_if(snap.ids.canvasIds.begin(),
            snap.ids.canvasIds.end(),
            [&](const std::wstring& id) { return isDropped(id, canvasIds); }),
            snap.ids.canvasIds.end());
        snap.canvasGens.erase(std::remove_if(snap.canvasGens.begin(),
            snap.canvasGens.end(),
            [&](const std::pair<std::wstring, uint64_t>& kv) {
                return isDropped(kv.first, canvasIds); }),
            snap.canvasGens.end());
    }

    void App_OnServerSyncDone(SyncDonePayload* payload) {
        if (!payload) return;

        const bool ok = payload->ok;
        const bool pushPhase = payload->serverPushPhase;
        const bool needsFullRepull = payload->serverNeedsFullRepull;
        const bool resetSnapshot = payload->serverResetRequired ||
            (g_serverForceSnapshot && !payload->serverPushPhase);
        const uint64_t payloadGen = payload->serverSessionGen;
        std::wstring payloadOwner = std::move(payload->serverOwnerKey);
        std::wstring err = std::move(payload->serverError);
        std::wstring rev = std::move(payload->serverRev);
        std::vector<Task> tasks = std::move(payload->serverTasks);
        std::vector<Tombstone> delTasks = std::move(payload->serverDeletedTasks);
        std::vector<ServerNoteDelta> notes = std::move(payload->serverNotes);
        std::vector<Tombstone> delNotes = std::move(payload->serverDeletedNotes);
        std::vector<NoteFolder> folders = std::move(payload->serverFolders);
        std::vector<Tombstone> delFolders = std::move(payload->serverDeletedFolders);
        std::vector<Canvas> canvases = std::move(payload->serverCanvases);
        std::vector<Tombstone> delCanvases = std::move(payload->serverDeletedCanvases);
        std::vector<ServerConflictInfo> conflicts =
            std::move(payload->serverConflicts);
        // F-01: при полной сверке server_newer id не перекрываются локальным
        // dirty. В push-фазе (reset_required-ретрай) берём конфликты этого же
        // payload; в pull-фазе форсированной сверки — набор, сохранённый в
        // момент needsFullRepull (аналог Android fullRepullExcludeKeys).
        SnapshotOverlayPolicy::BoundExclusions snapshotExclude;
        if (resetSnapshot) {
            snapshotExclude = pushPhase ? BoundExclusionsFromConflicts(conflicts)
                                        : g_serverForceExclude;
        }
        std::vector<std::wstring> skippedTaskIds =
            std::move(payload->serverSkippedTaskIds);
        std::vector<std::wstring> skippedNoteMetaIds =
            std::move(payload->serverSkippedNoteMetaIds);
        std::vector<std::wstring> skippedNoteTextIds =
            std::move(payload->serverSkippedNoteTextIds);
        std::vector<std::wstring> skippedFolderIds =
            std::move(payload->serverSkippedFolderIds);
        std::vector<std::wstring> skippedCanvasIds =
            std::move(payload->serverSkippedCanvasIds);
        std::wstring skipReason = std::move(payload->serverSkipReason);
        const bool hasQuickSearch = payload->serverHasQuickSearch;
        std::wstring quickSearch = std::move(payload->serverQuickSearch);
        std::wstring quickSearchModified = std::move(payload->serverQuickSearchModified);
        delete payload;

        // Фаза закончилась: освобождаем флаг (следующая фаза возьмёт заново).
        g_syncRunning = false;

        // Поздний ответ цикла, запущенного до смены реквизитов сервера,
        // не применяется и не подтверждает outbox.
        if (payloadGen != g_serverSessionGen.load()) {
            OutputDebugStringW(L"[ServerSync] stale session payload dropped\n");
            // Но успешная аутентификация уже состоялась: если владелец ещё не
            // зафиксирован, данные принадлежат аккаунту этого цикла. Иначе
            // смена реквизитов сразу после первого успешного обмена приняла
            // бы новый аккаунт за первое связывание.
            if (ok && !payloadOwner.empty()) {
                std::wstring savedOwner;
                if (!SqlStore::SyncStateGet(L"server.owner", savedOwner) || savedOwner.empty())
                    SqlStore::SyncStateSet(L"server.owner", payloadOwner);
            }
            if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured())
                App_ServerSyncAsync();
            return;
        }

        if (!ok) {
            FinishServerCycleError(err);
            ServerMaybeRunAgain();
            return;
        }
        // Владелец фиксируется после успешной аутентификации (первый sync).
        {
            std::wstring savedOwner;
            if (!SqlStore::SyncStateGet(L"server.owner", savedOwner) || savedOwner.empty())
                SqlStore::SyncStateSet(L"server.owner",
                    payloadOwner.empty() ? ServerOwnerKey() : payloadOwner);
        }

        // 1. Применить к локальному состоянию: полный снимок после reset
        // (с overlay dirty-операций) либо обычные дельты.
        AppliedAcks acks;
        if (resetSnapshot) {
            ApplyServerFullSnapshot(tasks, delTasks, notes, delNotes, folders,
                delFolders, canvases, delCanvases, acks, snapshotExclude);
        }
        else {
            ApplyServerDeltas(tasks, delTasks, notes, delNotes, folders, delFolders,
                canvases, delCanvases, acks);
        }

        // 2. Данные и ревизия — одной транзакцией. Пока она не удалась,
        // ревизия и dirty/outbox не подтверждаются.
        const bool persisted = PersistServerLocalState(rev);
        if (resetSnapshot || !canvases.empty() || !delCanvases.empty()) {
            Ipc::NotifyCanvasesChanged();
        }
        if (!persisted) {
            OutputDebugStringW((L"[AppSync] persist failed: " + SqlStore::LastError() +
                L"\n").c_str());
            FinishServerCycleError(Tr(L"lng_failed_save"));
            ServerMaybeRunAgain();
            return;
        }
        ServerSync::SetBaseRev(rev);
        ApplyAcks(acks);
        if (!pushPhase && resetSnapshot) {
            g_serverForceSnapshot = false;
            // Набор исключений действует только на одну recovery-сверку.
            g_serverForceExclude.clear();
            // W1-R1: recovery завершена и сохранена — разрешаем новый цикл
            // полной сверки, если следующая (новая) правка снова получит
            // server_newer. Иначе dirty g2 был бы снят без применения версии.
            g_serverConflictRetry = false;
        }

        // 2b. Серверный quick_search: LWW по UTC-меткам. При локальной
        // dirty-правке серверное значение применяется только если оно новее.
        if (hasQuickSearch) {
            const bool localDirty = ServerSync::IsSettingsDirty();
            const bool serverNewer = !localDirty ||
                (!quickSearchModified.empty() &&
                    (g_tasksQuickSearchModified.empty() ||
                        quickSearchModified > g_tasksQuickSearchModified));
            if (serverNewer) {
                if (localDirty) ServerSync::UnmarkSettingsDirty();
                const bool changed = (g_tasksQuickSearch != quickSearch);
                g_tasksQuickSearch = quickSearch;
                if (!quickSearchModified.empty())
                    g_tasksQuickSearchModified = quickSearchModified;
                AppSettings_Save();
                if (changed) Ipc::NotifySettingsChanged();
            }
        }

        if (!pushPhase) {
            // Pull завершён — отправляем накопленные локальные изменения.
            StartServerPush();
            return;
        }

        // 3. Push завершён.
        const int conflictCount = (int)conflicts.size();
        if (conflictCount > 0) {
            OutputDebugStringW((L"[ServerSync] conflicts: " +
                std::to_wstring(conflictCount) + L"\n").c_str());
        }
        if (SnapshotOverlayPolicy::CanStartFullRepull(needsFullRepull,
                g_serverConflictRetry)) {
            // Сервер не прислал версию конфликтного элемента: полная сверка
            // с base_rev=0 (один раз), затем обычный путь.
            g_serverConflictRetry = true;
            g_serverForceSnapshot = true;
            // F-01: конфликтные server_newer id не будут перекрыты локальной
            // dirty-версией в ближайшей форсированной полной сверке.
            g_serverForceExclude = BoundExclusionsFromConflicts(conflicts);
            ServerSync::SetBaseRev(L"0");
            SqlStore::SyncStateSet(L"server.base_rev", L"0");
            OutputDebugStringW(L"[ServerSync] conflict: full re-sync\n");
            App_SetSyncStage(SyncStage::TasksAnalyzing);
            App_ServerSyncAsync();
            return;
        }

        // Конфликты, отличные от server_newer, — отказы сервера; локально
        // не отправленные элементы — skipped. Их нельзя подтверждать.
        std::vector<std::wstring> rejectedTaskIds = std::move(skippedTaskIds);
        std::vector<std::wstring> rejectedNoteMetaIds = std::move(skippedNoteMetaIds);
        std::vector<std::wstring> rejectedNoteTextIds = std::move(skippedNoteTextIds);
        std::vector<std::wstring> rejectedFolderIds = std::move(skippedFolderIds);
        std::vector<std::wstring> rejectedCanvasIds = std::move(skippedCanvasIds);
        std::wstring rejectReason = skipReason;
        bool settingsRejected = false;
        const size_t localSkippedCount = rejectedTaskIds.size() +
            rejectedNoteMetaIds.size() + rejectedNoteTextIds.size() +
            rejectedFolderIds.size() + rejectedCanvasIds.size();
        for (const auto& ci : conflicts) {
            if (ci.reason == L"server_newer") continue;   // решается перечитыванием
            if (ci.entity == L"tasks") rejectedTaskIds.push_back(ci.id);
            else if (ci.entity == L"note_folders") rejectedFolderIds.push_back(ci.id);
            else if (ci.entity == L"canvases") rejectedCanvasIds.push_back(ci.id);
            else if (ci.entity == L"settings") settingsRejected = true;
            else if (ci.entity == L"note_texts") rejectedNoteTextIds.push_back(ci.id);
            else rejectedNoteMetaIds.push_back(ci.id);    // notes
            const std::wstring why = ServerConflictReasonText(ci.reason);
            if (rejectReason.empty()) rejectReason = why;
            else if (rejectReason.find(why) == std::wstring::npos)
                rejectReason += L"; " + why;
            OutputDebugStringW((L"[ServerSync] server rejected: entity=" +
                ci.entity + L" id=" + ci.id + L" reason=" + ci.reason + L"\n").c_str());
        }
        if (localSkippedCount > 0) {
            OutputDebugStringW((L"[ServerSync] locally not sent: " +
                std::to_wstring(localSkippedCount) + L" (reason: " +
                skipReason + L")\n").c_str());
        }

        // Подтверждаем только фактически отправленный пакет и только если
        // за время push id/generation не изменились. Отклонённые убираем из
        // снимка подтверждения — они остаются dirty.
        ServerSync::DirtySnapshot committed = g_serverPendingDirty;
        if (settingsRejected) {
            committed.ids.settings = false;
            committed.settingsGen = 0;
        }
        if (!rejectedTaskIds.empty() || !rejectedNoteMetaIds.empty() ||
            !rejectedNoteTextIds.empty() || !rejectedFolderIds.empty() ||
            !rejectedCanvasIds.empty()) {
            DropFromDirtySnapshot(committed, rejectedTaskIds, rejectedNoteMetaIds,
                rejectedNoteTextIds, rejectedFolderIds, rejectedCanvasIds);
        }
        // W1-R1: needsFullRepull при уже израсходованном retry — server_newer
        // конфликтные id нельзя подтверждать: их dirty/поколение остаётся, и
        // ниже запускается повторная полная recovery-сверка.
        const SnapshotOverlayPolicy::ConflictIds retryConflictIds =
            SnapshotOverlayPolicy::ServerNewerConflictIds(
                ConflictRefsFromPayload(conflicts));
        const bool retryExhaustedRecovery =
            SnapshotOverlayPolicy::MustRetryExhaustedRepull(needsFullRepull,
                g_serverConflictRetry, !retryConflictIds.empty());
        if (retryExhaustedRecovery) {
            DropFromDirtySnapshot(committed, retryConflictIds.tasks,
                retryConflictIds.noteMeta, retryConflictIds.noteText,
                retryConflictIds.folders, retryConflictIds.canvases);
        }
        ServerSync::CommitDirty(committed, true);

        if (retryExhaustedRecovery) {
            // Повтор recovery: подтверждены только не-конфликтные id; dirty
            // server_newer id остаётся. Флаг однократности сбрасывается —
            // после успешного persist сверки он и так будет сброшен.
            g_serverConflictRetry = false;
            g_serverForceSnapshot = true;
            g_serverForceExclude = BoundExclusionsFromConflicts(conflicts);
            ServerSync::SetBaseRev(L"0");
            SqlStore::SyncStateSet(L"server.base_rev", L"0");
            OutputDebugStringW(L"[ServerSync] conflict: retry full re-sync\n");
            App_SetSyncStage(SyncStage::TasksAnalyzing);
            App_ServerSyncAsync();
            return;
        }

        const bool hasRejected = !rejectedTaskIds.empty() ||
            !rejectedNoteMetaIds.empty() || !rejectedNoteTextIds.empty() ||
            !rejectedFolderIds.empty() || !rejectedCanvasIds.empty() ||
            settingsRejected;
        if (!hasRejected && (ServerSync::HasDirty() || g_serverBatchHasMore)) {
            // Остались следующие пакеты или правки, сделанные во время push.
            StartServerPush();
            return;
        }
        FinishServerCycleOk();
        if (hasRejected) {
            const size_t rejected = rejectedTaskIds.size() +
                rejectedNoteMetaIds.size() + rejectedNoteTextIds.size() +
                rejectedFolderIds.size() + rejectedCanvasIds.size() +
                (settingsRejected ? 1 : 0);
            if (rejectReason.empty()) rejectReason = Tr(L"lng_unknown_reason");
            const std::wstring warn = Lang_Format(
                Tr(L"lng_sent_server_changes_reason_data_saved_locally_retried"),
                {{L"count", std::to_wstring(rejected)}, {L"reason", rejectReason}});
            g_unsentChanges = (int)rejected;
            App_SetStatus(warn, true);
            App_SetSyncStage(SyncStage::Error, warn);
            OutputDebugStringW((L"[ServerSync] " + warn + L"\n").c_str());
            if (!rejectedNoteMetaIds.empty() || !rejectedNoteTextIds.empty())
                BroadcastNoteSynced(false, warn);
        }
        else {
            g_unsentChanges = 0;
            if (conflictCount > 0) {
                App_SetStatus(Lang_Format(Tr(L"lng_synced_conflicts"),
                    {{L"count", std::to_wstring(conflictCount)}}), false);
            }
        }
        ServerMaybeRunAgain();
    }

} // namespace

// =============================================================
// WM_APP_SYNC_DONE
// =============================================================
void App_OnSyncDone(SyncDonePayload* payload) {
    if (!payload) return;
    if (payload->serverMode) {
        App_OnServerSyncDone(payload);
        return;
    }
    delete payload;
    g_syncRunning = false;
}

// =============================================================
// Автосохранение
// =============================================================
void App_OnAutoSaveTick() {
    if (g_autoSaveMinutes <= 0) return;
    if (g_syncMode != SyncMode::Server) return;   // оффлайн: данные уже в SQLite
    if (!ServerSync::IsConfigured()) return;
    if (g_syncRunning.load()) return;
    ++g_tickCounter;
    if (g_tickCounter >= g_autoSaveMinutes) {
        g_tickCounter = 0;
        App_ServerSyncAsync();
    }
}
void App_ResetAutoSaveCounter() { g_tickCounter = 0; }

// =============================================================
// Действия
// =============================================================
void App_DoManualSync() {
    if (g_appBusy.load()) return;
    if (g_syncMode != SyncMode::Server) {
        // Оффлайн: синхронизировать не с чем, данные уже сохранены локально.
        g_lastSyncTime = App_NowTime();
        g_haveLastSync = true;
        App_SetSyncStage(SyncStage::Done);
        return;
    }
    if (g_syncRunning.load()) return;
    if (!ServerSync::IsConfigured()) {
        App_SetSyncStage(SyncStage::Error,
            Tr(L"lng_taskas_server_fill_address_login_password_settings"));
        return;
    }
    g_serverConflictRetry = false;
    g_initialSyncPhase = true;
    App_SetSyncStage(SyncStage::Connecting);
    App_ServerSyncAsync();
}

void App_BroadcastModeChanged() {
    g_haveLastSync = false;

    if (g_syncMode == SyncMode::Server) {
        // Серверный режим: если локальное состояние ещё ни разу не уезжало
        // (нет base_rev и нет outbox) — один раз помечаем всё к отправке,
        // чтобы сервер получил данные. Дальше отправляются только изменения:
        // пометки лежат в SQLite outbox и переживают перезапуск.
        if (ServerSync::IsConfigured() &&
            EnsureServerOwnerBound() != OwnerBinding::Mismatch &&
            ServerSync::GetBaseRev().empty() && !ServerSync::HasDirty()) {
            ServerSync::MarkAllDirty();
        }
        g_serverConflictRetry = false;
    }

    if (g_syncMode == SyncMode::Server) {
        g_initialSyncPhase = true;
        App_SetSyncStage(SyncStage::Connecting);
        if (g_hMainWnd) PostMessage(g_hMainWnd, WM_APP_SYNC_START, 0, 0);
    }
    else {
        App_SetSyncStage(SyncStage::Idle);
    }

    if (g_hMainWnd) {
        InvalidateRect(g_hMainWnd, nullptr, TRUE);
        RedrawWindow(g_hMainWnd, nullptr, nullptr,
            RDW_INVALIDATE | RDW_ALLCHILDREN | RDW_UPDATENOW);
    }
}
