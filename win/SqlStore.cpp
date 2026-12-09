// SqlStore.cpp — локальное хранилище Taskas в SQLite (winsqlite3 из Windows SDK).
//
// Схема (без шифрования, как решил владелец):
//   settings(key,value)          — все настройки приложения (вместо settings.json)
//   tasks(...)                   — задачи; надгробия = deleted=1
//   notes / note_texts           — метаданные и Markdown-текст заметок
//   note_folders                 — папки заметок
//   files                        — ТОЛЬКО метаданные файлов «Обмена»
//   sync_state(key,value)        — base_rev сервера и служебные флаги
//   outbox(entity,id,generation) — постоянные пометки локальных изменений
//
// Миграция: tasks_local.json / notes_local.json / config\settings.json
// читаются РОВНО ОДИН РАЗ при первом запуске новой версии. После успешного
// импорта рядом остаётся резервная копия, а оригиналы не удаляются.
// Повреждённый JSON не удаляется: копия .bad-<дата> + блокировка записи
// (SAFE-01), как и в прежней версии на файлах.
#define NOMINMAX
#include "SqlStore.h"

#include "AppSettings.h"
#include "NotesStore.h"
#include "ServerSync.h"
#include "UtfConv.h"

#include <winsqlite3.h>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <map>
#include <mutex>

#pragma comment(lib, "winsqlite3.lib")

using json = nlohmann::json;

namespace {

    // =============================================================
    // Состояние модуля
    // =============================================================
    sqlite3* g_db = nullptr;
    // Рекурсивный мьютекс: Init() держит блокировку и вызывает публичные
    // функции (миграция, настройки) — им нужна возможность взять её снова.
    std::recursive_mutex g_mutex;
    std::wstring g_lastError;
    std::wstring g_dbPath;
    bool g_ready = false;
    bool g_justMigrated = false;

    // SAFE-01: JSON существовал, но не разобран — запись блокируем.
    bool g_settingsLoadFailed = false;
    bool g_tasksLoadFailed = false;
    std::wstring g_tasksLoadBackup;
    bool g_notesLoadFailed = false;
    std::wstring g_notesLoadBackup;

    // Локальный счётчик записей строк ( rev ).
    long long g_rowRev = 0;

    // Тени записей БД: id -> сигнатура содержимого. Позволяют писать в БД
    // только реально изменившиеся строки.
    std::map<std::wstring, std::wstring> g_taskShadow;
    std::map<std::wstring, std::wstring> g_noteShadow;
    std::map<std::wstring, std::wstring> g_textShadow;
    std::map<std::wstring, std::wstring> g_folderShadow;

    void SetError(const std::wstring& text) {
        g_lastError = text;
        OutputDebugStringW((L"[SqlStore] " + text + L"\n").c_str());
    }

    void SetErrorDb(const wchar_t* what) {
        std::wstring msg = what ? what : L"sqlite error";
        if (g_db) {
            const char* err = sqlite3_errmsg(g_db);
            if (err && *err) msg += L": " + U82W(err);
        }
        SetError(msg);
    }

    // =============================================================
    // Мелкие помощники SQLite
    // =============================================================
    class Stmt {
    public:
        Stmt() = default;
        ~Stmt() { if (s_) sqlite3_finalize(s_); }
        Stmt(const Stmt&) = delete;
        Stmt& operator=(const Stmt&) = delete;

        bool Prepare(const wchar_t* sql) {
            if (!g_db || !sql) return false;
            if (sqlite3_prepare16_v2(g_db, sql, -1, &s_, nullptr) != SQLITE_OK) {
                SetErrorDb(L"prepare");
                s_ = nullptr;
                return false;
            }
            return true;
        }

        sqlite3_stmt* get() const { return s_; }

    private:
        sqlite3_stmt* s_ = nullptr;
    };

    void BindText(sqlite3_stmt* st, int idx, const std::wstring& v) {
        sqlite3_bind_text16(st, idx, v.c_str(),
            (int)(v.size() * sizeof(wchar_t)), SQLITE_TRANSIENT);
    }

    void BindNull(sqlite3_stmt* st, int idx) {
        sqlite3_bind_null(st, idx);
    }

    std::wstring ColumnW(sqlite3_stmt* st, int idx) {
        const void* p = sqlite3_column_text16(st, idx);
        if (!p) return L"";
        const int bytes = sqlite3_column_bytes16(st, idx);
        return std::wstring(static_cast<const wchar_t*>(p),
            (size_t)bytes / sizeof(wchar_t));
    }

    long long ColumnLL(sqlite3_stmt* st, int idx) {
        return (long long)sqlite3_column_int64(st, idx);
    }

    // Выполнить SQL (ASCII) вне транзакции.
    bool ExecAscii(const char* sql) {
        if (!g_db) return false;
        char* err = nullptr;
        if (sqlite3_exec(g_db, sql, nullptr, nullptr, &err) != SQLITE_OK) {
            std::wstring msg = L"exec: ";
            if (err) { msg += U82W(err); sqlite3_free(err); }
            SetError(msg);
            return false;
        }
        return true;
    }

    // Транзакция: BEGIN IMMEDIATE ... COMMIT/ROLLBACK.
    // Вложенные транзакции считаются глубиной: BEGIN/COMMIT выполняются
    // только на внешнем уровне (нужно для миграции настроек).
    int g_txDepth = 0;

    class Transaction {
    public:
        Transaction() {
            if (g_txDepth == 0) ok_ = ExecAscii("BEGIN IMMEDIATE");
            else ok_ = true;
            if (ok_) ++g_txDepth;
            outer_ = (g_txDepth == 1);
        }
        ~Transaction() {
            if (!ok_) return;
            if (outer_ && !committed_) ExecAscii("ROLLBACK");
            --g_txDepth;
            if (g_txDepth < 0) g_txDepth = 0;
        }
        bool Ok() const { return ok_; }
        bool Commit() {
            if (!ok_) return false;
            if (!outer_) { committed_ = true; return true; }
            committed_ = ExecAscii("COMMIT");
            return committed_;
        }
    private:
        bool ok_ = false;
        bool committed_ = false;
        bool outer_ = false;
    };

    // =============================================================
    // Даты / идентификаторы
    // =============================================================
    bool ParseDueDate(const std::wstring& s, SYSTEMTIME& out) {
        int Y = 0, M = 0, D = 0;
        if (swscanf_s(s.c_str(), L"%d-%d-%d", &Y, &M, &D) < 3) return false;
        if (Y < 1900 || Y > 3000 || M < 1 || M > 12 || D < 1 || D > 31) return false;
        SYSTEMTIME t{};
        t.wYear = (WORD)Y; t.wMonth = (WORD)M; t.wDay = (WORD)D;
        FILETIME ft{};
        if (!SystemTimeToFileTime(&t, &ft)) return false;
        out = t;
        return true;
    }

    // Отметка времени в клиентском формате "YYYY_MM_DD_HH_MM_SS_mmm".
    std::wstring MakeUpdatedNow() { return NotesStore_MakeId(); }

    // =============================================================
    // Нормализованные строки таблиц + их сигнатуры
    // =============================================================
    struct TaskRow {
        std::wstring id, text, updated;
        int  state = 1;
        bool wasRed = false;
        bool hasDue = false;
        int  dueY = 0, dueM = 0, dueD = 0;
        int  priority = -1;
        std::wstring e1, e2, e3, e4, e5;
        bool deleted = false;

        std::wstring Sig() const {
            std::wstring s;
            s += deleted ? L'1' : L'0';
            s += L'\x1f'; s += updated;
            s += L'\x1f'; s += std::to_wstring(state);
            s += L'\x1f'; s += wasRed ? L'1' : L'0';
            s += L'\x1f'; s += hasDue ? L'1' : L'0';
            s += L'\x1f'; s += std::to_wstring(dueY);
            s += L'\x1f'; s += std::to_wstring(dueM);
            s += L'\x1f'; s += std::to_wstring(dueD);
            s += L'\x1f'; s += std::to_wstring(priority);
            s += L'\x1f'; s += e1;
            s += L'\x1f'; s += e2;
            s += L'\x1f'; s += e3;
            s += L'\x1f'; s += e4;
            s += L'\x1f'; s += e5;
            s += L'\x1f'; s += text;
            return s;
        }
    };

    struct NoteRow {
        std::wstring id, title, folder, updated;
        bool deleted = false;

        std::wstring Sig() const {
            std::wstring s;
            s += deleted ? L'1' : L'0';
            s += L'\x1f'; s += updated;
            s += L'\x1f'; s += title;
            s += L'\x1f'; s += folder;
            return s;
        }
    };

    struct TextRow {
        std::wstring noteId, content, updated;

        std::wstring Sig() const {
            std::wstring s;
            s += updated;
            s += L'\x1f'; s += content;
            return s;
        }
    };

    struct FolderRow {
        std::wstring id, parent, name, color, updated;
        bool deleted = false;

        std::wstring Sig() const {
            std::wstring s;
            s += deleted ? L'1' : L'0';
            s += L'\x1f'; s += updated;
            s += L'\x1f'; s += parent;
            s += L'\x1f'; s += name;
            s += L'\x1f'; s += color;
            return s;
        }
    };

    TaskRow MakeTaskRow(const Task& t) {
        TaskRow r;
        r.id = t.id;
        r.text = t.text;
        r.state = (int)t.state;
        r.wasRed = t.wasRed;
        r.hasDue = t.hasDue;
        if (t.hasDue) {
            r.dueY = t.due.wYear; r.dueM = t.due.wMonth; r.dueD = t.due.wDay;
        }
        r.priority = (int)t.priority;
        r.e1 = t.extra1; r.e2 = t.extra2; r.e3 = t.extra3;
        r.e4 = t.extra4; r.e5 = t.extra5;
        r.updated = t.modified.empty() ? MakeUpdatedNow() : t.modified;
        r.deleted = false;
        return r;
    }

    TaskRow MakeDeletedTaskRow(const Tombstone& t) {
        TaskRow r;
        r.id = t.id;
        r.updated = t.modified;
        r.deleted = true;
        return r;
    }

    NoteRow MakeNoteRow(const Note& n) {
        NoteRow r;
        r.id = n.id;
        r.title = n.title;
        r.folder = n.folderId;
        r.updated = n.modified.empty() ? MakeUpdatedNow() : n.modified;
        r.deleted = false;
        return r;
    }

    NoteRow MakeDeletedNoteRow(const Tombstone& t) {
        NoteRow r;
        r.id = t.id;
        r.updated = t.modified;
        r.deleted = true;
        return r;
    }

    FolderRow MakeFolderRow(const NoteFolder& f) {
        FolderRow r;
        r.id = f.id;
        r.parent = f.parentId;
        r.name = f.name;
        r.color = f.color;
        r.updated = f.modified.empty() ? MakeUpdatedNow() : f.modified;
        r.deleted = false;
        return r;
    }

    FolderRow MakeDeletedFolderRow(const Tombstone& t) {
        FolderRow r;
        r.id = t.id;
        r.updated = t.modified;
        r.deleted = true;
        return r;
    }

    // =============================================================
    // Схема БД
    // =============================================================
    const char* kSchemaSql = R"SQL(
CREATE TABLE IF NOT EXISTS settings(
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS tasks(
    id        TEXT PRIMARY KEY,
    text      TEXT NOT NULL DEFAULT '',
    state     INTEGER NOT NULL DEFAULT 1,
    was_red   INTEGER NOT NULL DEFAULT 0,
    has_due   INTEGER NOT NULL DEFAULT 0,
    due_date  TEXT NULL,
    priority  INTEGER NOT NULL DEFAULT -1,
    extra1    TEXT NOT NULL DEFAULT '',
    extra2    TEXT NOT NULL DEFAULT '',
    extra3    TEXT NOT NULL DEFAULT '',
    extra4    TEXT NOT NULL DEFAULT '',
    extra5    TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT '',
    deleted   INTEGER NOT NULL DEFAULT 0,
    rev       INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS notes(
    id         TEXT PRIMARY KEY,
    title      TEXT NOT NULL DEFAULT '',
    folder_id  TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT '',
    deleted    INTEGER NOT NULL DEFAULT 0,
    rev        INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS note_texts(
    note_id    TEXT PRIMARY KEY,
    content    TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT '',
    rev        INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS note_folders(
    id         TEXT PRIMARY KEY,
    parent_id  TEXT NOT NULL DEFAULT '',
    name       TEXT NOT NULL DEFAULT '',
    color      TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT '',
    deleted    INTEGER NOT NULL DEFAULT 0,
    rev        INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS files(
    id         TEXT PRIMARY KEY,
    code       TEXT NOT NULL DEFAULT '',
    name       TEXT NOT NULL DEFAULT '',
    mime       TEXT NOT NULL DEFAULT '',
    size       INTEGER NOT NULL DEFAULT 0,
    sha256     TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT '',
    deleted    INTEGER NOT NULL DEFAULT 0,
    rev        INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS sync_state(
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS outbox(
    entity     TEXT NOT NULL,
    id         TEXT NOT NULL,
    generation INTEGER NOT NULL,
    operation  TEXT NOT NULL DEFAULT 'upsert',
    PRIMARY KEY(entity, id)
);
CREATE INDEX IF NOT EXISTS idx_tasks_rev     ON tasks(rev);
CREATE INDEX IF NOT EXISTS idx_notes_rev     ON notes(rev);
CREATE INDEX IF NOT EXISTS idx_folders_rev   ON note_folders(rev);
CREATE INDEX IF NOT EXISTS idx_files_rev     ON files(rev);
CREATE INDEX IF NOT EXISTS idx_notes_folder  ON notes(folder_id);
CREATE INDEX IF NOT EXISTS idx_outbox_entity ON outbox(entity);
)SQL";

    bool ApplySchema() {
        if (!ExecAscii(kSchemaSql)) return false;
        if (!ExecAscii("PRAGMA journal_mode=WAL;")) return false;
        if (!ExecAscii("PRAGMA synchronous=FULL;")) return false;
        if (!ExecAscii("PRAGMA busy_timeout=5000;")) return false;
        if (!ExecAscii("PRAGMA foreign_keys=ON;")) return false;
        return true;
    }

    // =============================================================
    // JSON-миграция: файлы и резервные копии
    // =============================================================
    bool ReadWholeFile(const std::wstring& path, std::string& out) {
        std::ifstream f(std::filesystem::path(path), std::ios::binary);
        if (!f) return false;
        out.assign((std::istreambuf_iterator<char>(f)),
            std::istreambuf_iterator<char>());
        return true;
    }

    bool FileExists(const std::wstring& path) {
        return GetFileAttributesW(path.c_str()) != INVALID_FILE_ATTRIBUTES;
    }

    std::wstring TimeSuffix() {
        SYSTEMTIME st{};
        GetLocalTime(&st);
        wchar_t buf[64];
        swprintf_s(buf, L"%04d%02d%02d-%02d%02d%02d",
            st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond);
        return buf;
    }

    // Копия перед миграцией: <path>.pre-sqlite-<дата>. Оригинал не трогаем.
    bool CopyBeforeMigration(const std::wstring& path) {
        const std::wstring dest = path + L".pre-sqlite-" + TimeSuffix();
        if (CopyFileW(path.c_str(), dest.c_str(), FALSE)) {
            OutputDebugStringW((L"[SqlStore] резервная копия: " + dest + L"\n").c_str());
            return true;
        }
        OutputDebugStringW((L"[SqlStore] не удалось скопировать " + path + L"\n").c_str());
        return false;
    }

    std::wstring NormalizeFolderColor(const std::wstring& raw) {
        std::wstring c = raw;
        if (!c.empty() && c[0] == L'#') c.erase(0, 1);
        for (auto& ch : c) {
            if (ch >= L'a' && ch <= L'f') ch = (wchar_t)(ch - L'a' + L'A');
            else if ((ch >= L'A' && ch <= L'F') || (ch >= L'0' && ch <= L'9')) { /* ok */ }
            else return L"4F8C75";
        }
        return c.size() == 6 ? c : L"4F8C75";
    }

    // Разбор tasks_local.json (формат v3: tasks + deleted + lastModified).
    bool ParseTasksJson(const std::string& content,
        std::vector<TaskRow>& outRows,
        std::vector<Tombstone>& outDeleted)
    {
        outRows.clear();
        outDeleted.clear();
        json j;
        try { j = json::parse(content); }
        catch (...) { return false; }
        if (!j.is_object()) return false;
        if (!j.contains("tasks") || !j["tasks"].is_array()) return false;
        if (j.value("version", 0) < 3) return false;

        if (j.contains("deleted") && j["deleted"].is_array()) {
            for (const auto& item : j["deleted"]) {
                if (!item.is_object()) continue;
                Tombstone t;
                t.id = U82W(item.value("id", std::string{}));
                t.modified = U82W(item.value("modified", std::string{}));
                if (t.id.empty()) continue;
                outDeleted.push_back(std::move(t));
            }
        }

        int index = 0;
        for (const auto& item : j["tasks"]) {
            if (!item.is_object()) continue;
            Task t{};
            t.id = U82W(item.value("id", std::string{}));
            if (t.id.empty()) {
                SYSTEMTIME st{}; GetLocalTime(&st);
                wchar_t buf[64];
                swprintf_s(buf, L"%04d_%02d_%02d_%02d_%02d_%02d_%04d",
                    st.wYear, st.wMonth, st.wDay,
                    st.wHour, st.wMinute, st.wSecond, index & 0xFFFF);
                t.id = buf;
            }
            t.text = U82W(item.value("text", std::string{}));
            int stRaw = item.value("state", 1);
            if (stRaw < 0 || stRaw > 2) stRaw = 1;
            t.state = (TaskState)stRaw;
            t.wasRed = item.value("wasRed", false);
            t.hasDue = item.value("hasDue", false);
            if (t.hasDue) {
                t.due.wYear = (WORD)item.value("due_year", 0);
                t.due.wMonth = (WORD)item.value("due_month", 0);
                t.due.wDay = (WORD)item.value("due_day", 0);
            }
            int prRaw = item.value("priority", -1);
            if (prRaw < -1 || prRaw > 4) prRaw = -1;
            t.priority = (TaskPriority)prRaw;
            t.extra1 = U82W(item.value("extra1", std::string{}));
            t.extra2 = U82W(item.value("extra2", std::string{}));
            t.extra3 = U82W(item.value("extra3", std::string{}));
            t.extra4 = U82W(item.value("extra4", std::string{}));
            t.extra5 = U82W(item.value("extra5", std::string{}));
            t.modified = U82W(item.value("modified", std::string{}));
            outRows.push_back(MakeTaskRow(t));
            ++index;
        }
        return true;
    }

    // Разбор notes_local.json (v3 — без папок; v4 — с папками).
    bool ParseNotesJson(const std::string& content,
        std::vector<NoteRow>& outNotes,
        std::vector<TextRow>& outTexts,
        std::vector<FolderRow>& outFolders,
        std::vector<Tombstone>& outDeletedNotes,
        std::vector<Tombstone>& outDeletedFolders)
    {
        outNotes.clear();
        outTexts.clear();
        outFolders.clear();
        outDeletedNotes.clear();
        outDeletedFolders.clear();
        json j;
        try { j = json::parse(content); }
        catch (...) { return false; }
        if (!j.is_object()) return false;
        if (!j.contains("notes") || !j["notes"].is_array()) return false;
        if (j.value("version", 0) < 3) return false;

        if (j.contains("deleted") && j["deleted"].is_array()) {
            for (const auto& item : j["deleted"]) {
                if (!item.is_object()) continue;
                Tombstone t;
                t.id = U82W(item.value("id", std::string{}));
                t.modified = U82W(item.value("modified", std::string{}));
                if (t.id.empty() || !NotesStore_IsValidId(t.id)) continue;
                outDeletedNotes.push_back(std::move(t));
            }
        }
        if (j.contains("deletedFolders") && j["deletedFolders"].is_array()) {
            for (const auto& item : j["deletedFolders"]) {
                if (!item.is_object()) continue;
                Tombstone t;
                t.id = U82W(item.value("id", std::string{}));
                t.modified = U82W(item.value("modified", std::string{}));
                if (t.id.empty() || !NotesStore_IsValidFolderId(t.id)) continue;
                outDeletedFolders.push_back(std::move(t));
            }
        }

        if (j.contains("folders") && j["folders"].is_array()) {
            std::vector<std::wstring> ids;
            for (const auto& item : j["folders"]) {
                if (!item.is_object()) continue;
                NoteFolder f;
                f.id = U82W(item.value("id", std::string{}));
                if (f.id.empty() || !NotesStore_IsValidFolderId(f.id)) continue;
                if (std::find(ids.begin(), ids.end(), f.id) != ids.end()) continue;
                f.parentId = U82W(item.value("parent_id", std::string{}));
                if (!f.parentId.empty() && !NotesStore_IsValidFolderId(f.parentId)) {
                    f.parentId.clear();
                }
                if (f.parentId == f.id) f.parentId.clear();
                f.name = U82W(item.value("name", std::string{}));
                if (f.name.empty()) f.name = f.id;
                f.color = NormalizeFolderColor(U82W(item.value("color", std::string{})));
                f.modified = U82W(item.value("modified", std::string{}));
                if (f.modified.empty()) f.modified = f.id;
                ids.push_back(f.id);
                outFolders.push_back(MakeFolderRow(f));
            }
        }

        for (const auto& item : j["notes"]) {
            if (!item.is_object()) continue;
            Note n;
            n.id = U82W(item.value("id", std::string{}));
            if (n.id.empty() || !NotesStore_IsValidId(n.id)) continue;
            n.title = U82W(item.value("title", std::string{}));
            if (n.title.empty()) n.title = n.id;
            n.folderId = U82W(item.value("folder_id", std::string{}));
            if (!n.folderId.empty() && !NotesStore_IsValidFolderId(n.folderId)) {
                n.folderId.clear();
            }
            n.modified = U82W(item.value("modified", std::string{}));
            n.text = U82W(item.value("text", std::string{}));
            NoteRow row = MakeNoteRow(n);
            TextRow text;
            text.noteId = n.id;
            text.content = n.text;
            text.updated = row.updated;
            outNotes.push_back(std::move(row));
            outTexts.push_back(std::move(text));
        }
        return true;
    }

    // =============================================================
    // Запись строк в БД
    // =============================================================
    bool UpsertTaskRow(sqlite3_stmt* st, const TaskRow& r, long long rev) {
        sqlite3_reset(st);
        sqlite3_clear_bindings(st);
        BindText(st, 1, r.id);
        BindText(st, 2, r.text);
        sqlite3_bind_int(st, 3, r.state);
        sqlite3_bind_int(st, 4, r.wasRed ? 1 : 0);
        sqlite3_bind_int(st, 5, r.hasDue ? 1 : 0);
        if (r.hasDue) {
            wchar_t buf[16];
            swprintf_s(buf, L"%04d-%02d-%02d", r.dueY, r.dueM, r.dueD);
            BindText(st, 6, buf);
        }
        else {
            BindNull(st, 6);
        }
        sqlite3_bind_int(st, 7, r.priority);
        BindText(st, 8, r.e1);
        BindText(st, 9, r.e2);
        BindText(st, 10, r.e3);
        BindText(st, 11, r.e4);
        BindText(st, 12, r.e5);
        BindText(st, 13, r.updated);
        sqlite3_bind_int(st, 14, r.deleted ? 1 : 0);
        sqlite3_bind_int64(st, 15, rev);
        return sqlite3_step(st) == SQLITE_DONE;
    }

    bool UpsertNoteRow(sqlite3_stmt* st, const NoteRow& r, long long rev) {
        sqlite3_reset(st);
        sqlite3_clear_bindings(st);
        BindText(st, 1, r.id);
        BindText(st, 2, r.title);
        BindText(st, 3, r.folder);
        BindText(st, 4, r.updated);
        sqlite3_bind_int(st, 5, r.deleted ? 1 : 0);
        sqlite3_bind_int64(st, 6, rev);
        return sqlite3_step(st) == SQLITE_DONE;
    }

    bool UpsertTextRow(sqlite3_stmt* st, const TextRow& r, long long rev) {
        sqlite3_reset(st);
        sqlite3_clear_bindings(st);
        BindText(st, 1, r.noteId);
        BindText(st, 2, r.content);
        BindText(st, 3, r.updated);
        sqlite3_bind_int64(st, 4, rev);
        return sqlite3_step(st) == SQLITE_DONE;
    }

    bool UpsertFolderRow(sqlite3_stmt* st, const FolderRow& r, long long rev) {
        sqlite3_reset(st);
        sqlite3_clear_bindings(st);
        BindText(st, 1, r.id);
        BindText(st, 2, r.parent);
        BindText(st, 3, r.name);
        BindText(st, 4, r.color);
        BindText(st, 5, r.updated);
        sqlite3_bind_int(st, 6, r.deleted ? 1 : 0);
        sqlite3_bind_int64(st, 7, rev);
        return sqlite3_step(st) == SQLITE_DONE;
    }

    // Перезапись множества строк с диффом по теням. newShadow — рабочая
    // копия теней: вызывающий применяет её только после COMMIT.
    template <typename Row>
    bool SyncRows(const char* table, const wchar_t* upsertSql,
        const std::map<std::wstring, Row>& rows,
        std::map<std::wstring, std::wstring>& newShadow,
        bool (*upsert)(sqlite3_stmt*, const Row&, long long),
        long long& rowRev)
    {
        Stmt up;
        if (!up.Prepare(upsertSql)) return false;

        // Удалить строки, которых больше нет в снимке.
        for (auto it = newShadow.begin(); it != newShadow.end();) {
            if (!rows.count(it->first)) {
                Stmt del;
                std::wstring sql = L"DELETE FROM ";
                sql += U82W(table);
                sql += L" WHERE id = ?1";
                if (!del.Prepare(sql.c_str())) return false;
                BindText(del.get(), 1, it->first);
                if (sqlite3_step(del.get()) != SQLITE_DONE) {
                    SetErrorDb(L"delete row");
                    return false;
                }
                it = newShadow.erase(it);
            }
            else {
                ++it;
            }
        }

        for (const auto& kv : rows) {
            const std::wstring sig = kv.second.Sig();
            auto it = newShadow.find(kv.first);
            if (it != newShadow.end() && it->second == sig) continue;
            if (!upsert(up.get(), kv.second, ++rowRev)) {
                SetErrorDb(L"upsert row");
                return false;
            }
            newShadow[kv.first] = sig;
        }
        return true;
    }

    // note_texts — ключ note_id, отдельная реализация удаления.
    bool SyncTextRows(const std::map<std::wstring, TextRow>& rows,
        std::map<std::wstring, std::wstring>& newShadow,
        long long& rowRev)
    {
        for (auto it = newShadow.begin(); it != newShadow.end();) {
            if (!rows.count(it->first)) {
                Stmt del;
                if (!del.Prepare(L"DELETE FROM note_texts WHERE note_id = ?1"))
                    return false;
                BindText(del.get(), 1, it->first);
                if (sqlite3_step(del.get()) != SQLITE_DONE) {
                    SetErrorDb(L"delete note_texts");
                    return false;
                }
                it = newShadow.erase(it);
            }
            else {
                ++it;
            }
        }

        Stmt up;
        if (!up.Prepare(L"INSERT INTO note_texts"
            L"(note_id, content, updated_at, rev) VALUES(?1,?2,?3,?4) "
            L"ON CONFLICT(note_id) DO UPDATE SET content=excluded.content, "
            L"updated_at=excluded.updated_at, rev=excluded.rev"))
            return false;
        for (const auto& kv : rows) {
            const std::wstring sig = kv.second.Sig();
            auto it = newShadow.find(kv.first);
            if (it != newShadow.end() && it->second == sig) continue;
            if (!UpsertTextRow(up.get(), kv.second, ++rowRev)) {
                SetErrorDb(L"upsert note_texts");
                return false;
            }
            newShadow[kv.first] = sig;
        }
        return true;
    }

    // =============================================================
    // Флаги миграции
    // =============================================================
    bool MigrationFlagDone(const wchar_t* key) {
        std::wstring v;
        if (!SqlStore::SyncStateGet(key, v)) return false;
        return v == L"done";
    }

    void SetMigrationFlag(const wchar_t* key) {
        SqlStore::SyncStateSet(key, L"done");
    }

    // =============================================================
    // Миграция задач из JSON
    // =============================================================
    bool ImportTasksFromJson() {
        if (MigrationFlagDone(L"migration.tasks_json")) return true;

        const std::wstring path = AppPaths::DataFile(L"tasks_local.json");
        if (!FileExists(path)) {
            SetMigrationFlag(L"migration.tasks_json");
            return true;
        }

        std::string content;
        std::vector<TaskRow> rows;
        std::vector<Tombstone> deleted;
        const bool parsed = ReadWholeFile(path, content) &&
            ParseTasksJson(content, rows, deleted);
        if (!parsed) {
            // Повреждённый файл НЕ удаляем: копия .bad-<дата> + блокировка.
            std::wstring backupName;
            AppPaths::BackupFileWithDate(path, &backupName);
            g_tasksLoadFailed = true;
            g_tasksLoadBackup = backupName;
            SetError(L"tasks_local.json не разобран — миграция пропущена, "
                L"запись задач заблокирована");
            return false;
        }

        // Данные + пометки outbox — в одной транзакции.
        Transaction tx;
        if (!tx.Ok()) return false;

        {
            Stmt delAll;
            if (!delAll.Prepare(L"DELETE FROM tasks")) return false;
            if (sqlite3_step(delAll.get()) != SQLITE_DONE) {
                SetErrorDb(L"clear tasks");
                return false;
            }
        }

        Stmt up;
        if (!up.Prepare(L"INSERT OR REPLACE INTO tasks"
            L"(id,text,state,was_red,has_due,due_date,priority,extra1,extra2,"
            L"extra3,extra4,extra5,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15)"))
            return false;

        // Порядок строк сохраняем как в JSON (живые, затем надгробия):
        // от него зависит порядок задач/заметок в списке после миграции.
        std::vector<TaskRow> ordered;
        std::map<std::wstring, bool> seen;
        for (const auto& r : rows) {
            if (r.id.empty() || seen.count(r.id)) continue;
            seen[r.id] = true;
            ordered.push_back(r);
        }
        for (const auto& t : deleted) {
            if (t.id.empty() || seen.count(t.id)) continue;   // живую не теряем
            seen[t.id] = true;
            ordered.push_back(MakeDeletedTaskRow(t));
        }

        std::map<std::wstring, std::wstring> shadow;
        for (auto& r : ordered) {
            const long long rev = ++g_rowRev;
            if (!UpsertTaskRow(up.get(), r, rev)) {
                SetErrorDb(L"migrate tasks");
                return false;
            }
            shadow[r.id] = r.Sig();
        }

        // Проверка количества: импортировано столько же, сколько прочитано.
        {
            Stmt cnt;
            if (!cnt.Prepare(L"SELECT COUNT(*) FROM tasks")) return false;
            if (sqlite3_step(cnt.get()) != SQLITE_ROW) return false;
            const long long dbCount = ColumnLL(cnt.get(), 0);
            if ((size_t)dbCount != ordered.size()) {
                SetError(L"миграция задач: количество строк не совпало");
                return false;
            }
        }

        if (!tx.Commit()) return false;

        g_taskShadow = std::move(shadow);
        CopyBeforeMigration(path);
        SetMigrationFlag(L"migration.tasks_json");
        g_justMigrated = true;
        OutputDebugStringW((L"[SqlStore] tasks_local.json импортирован: " +
            std::to_wstring((int)ordered.size()) + L" строк\n").c_str());
        return true;
    }

    // =============================================================
    // Миграция заметок из JSON
    // =============================================================
    bool ImportNotesFromJson() {
        if (MigrationFlagDone(L"migration.notes_json")) return true;

        const std::wstring path = AppPaths::DataFile(L"notes_local.json");
        if (!FileExists(path)) {
            SetMigrationFlag(L"migration.notes_json");
            return true;
        }

        std::string content;
        std::vector<NoteRow> notes;
        std::vector<TextRow> texts;
        std::vector<FolderRow> folders;
        std::vector<Tombstone> deletedNotes;
        std::vector<Tombstone> deletedFolders;
        const bool parsed = ReadWholeFile(path, content) &&
            ParseNotesJson(content, notes, texts, folders,
                deletedNotes, deletedFolders);
        if (!parsed) {
            std::wstring backupName;
            AppPaths::BackupFileWithDate(path, &backupName);
            g_notesLoadFailed = true;
            g_notesLoadBackup = backupName;
            SetError(L"notes_local.json не разобран — миграция пропущена, "
                L"запись заметок заблокирована");
            return false;
        }

        Transaction tx;
        if (!tx.Ok()) return false;

        for (const wchar_t* sql : { L"DELETE FROM notes",
                                    L"DELETE FROM note_texts",
                                    L"DELETE FROM note_folders" }) {
            Stmt st;
            if (!st.Prepare(sql)) return false;
            if (sqlite3_step(st.get()) != SQLITE_DONE) {
                SetErrorDb(L"clear notes");
                return false;
            }
        }

        Stmt upNote;
        if (!upNote.Prepare(L"INSERT OR REPLACE INTO notes"
            L"(id,title,folder_id,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6)"))
            return false;
        Stmt upText;
        if (!upText.Prepare(L"INSERT OR REPLACE INTO note_texts"
            L"(note_id,content,updated_at,rev) VALUES(?1,?2,?3,?4)"))
            return false;
        Stmt upFolder;
        if (!upFolder.Prepare(L"INSERT OR REPLACE INTO note_folders"
            L"(id,parent_id,name,color,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6,?7)"))
            return false;

        // Порядок строк — как в JSON: живые заметки, затем надгробия.
        std::vector<NoteRow> orderedNotes;
        std::map<std::wstring, bool> seenNotes;
        for (const auto& r : notes) {
            if (r.id.empty() || seenNotes.count(r.id)) continue;
            seenNotes[r.id] = true;
            orderedNotes.push_back(r);
        }
        for (const auto& t : deletedNotes) {
            if (t.id.empty() || seenNotes.count(t.id)) continue;
            seenNotes[t.id] = true;
            orderedNotes.push_back(MakeDeletedNoteRow(t));
        }
        std::vector<TextRow> orderedTexts;
        std::map<std::wstring, bool> seenTexts;
        for (const auto& r : texts) {
            if (r.noteId.empty() || seenTexts.count(r.noteId)) continue;
            seenTexts[r.noteId] = true;
            orderedTexts.push_back(r);
        }
        std::vector<FolderRow> orderedFolders;
        std::map<std::wstring, bool> seenFolders;
        for (const auto& r : folders) {
            if (r.id.empty() || seenFolders.count(r.id)) continue;
            seenFolders[r.id] = true;
            orderedFolders.push_back(r);
        }
        for (const auto& t : deletedFolders) {
            if (t.id.empty() || seenFolders.count(t.id)) continue;
            seenFolders[t.id] = true;
            orderedFolders.push_back(MakeDeletedFolderRow(t));
        }

        std::map<std::wstring, std::wstring> noteShadow;
        std::map<std::wstring, std::wstring> textShadow;
        std::map<std::wstring, std::wstring> folderShadow;
        for (auto& r : orderedNotes) {
            const long long rev = ++g_rowRev;
            if (!UpsertNoteRow(upNote.get(), r, rev)) {
                SetErrorDb(L"migrate notes");
                return false;
            }
            noteShadow[r.id] = r.Sig();
        }
        for (auto& r : orderedTexts) {
            const long long rev = ++g_rowRev;
            if (!UpsertTextRow(upText.get(), r, rev)) {
                SetErrorDb(L"migrate note_texts");
                return false;
            }
            textShadow[r.noteId] = r.Sig();
        }
        for (auto& r : orderedFolders) {
            const long long rev = ++g_rowRev;
            if (!UpsertFolderRow(upFolder.get(), r, rev)) {
                SetErrorDb(L"migrate note_folders");
                return false;
            }
            folderShadow[r.id] = r.Sig();
        }

        {
            Stmt cnt;
            if (!cnt.Prepare(L"SELECT COUNT(*) FROM notes")) return false;
            if (sqlite3_step(cnt.get()) != SQLITE_ROW) return false;
            const long long dbCount = ColumnLL(cnt.get(), 0);
            if ((size_t)dbCount != orderedNotes.size()) {
                SetError(L"миграция заметок: количество строк не совпало");
                return false;
            }
        }

        if (!tx.Commit()) return false;

        g_noteShadow = std::move(noteShadow);
        g_textShadow = std::move(textShadow);
        g_folderShadow = std::move(folderShadow);
        CopyBeforeMigration(path);
        SetMigrationFlag(L"migration.notes_json");
        g_justMigrated = true;
        OutputDebugStringW((L"[SqlStore] notes_local.json импортирован: " +
            std::to_wstring((int)orderedNotes.size()) + L" заметок\n").c_str());
        return true;
    }

    // =============================================================
    // Миграция настроек (settings.json → таблица settings)
    // =============================================================
    struct JsonKv {
        std::vector<std::pair<std::wstring, std::wstring>> items;
        std::wstring serverLastRev;
        bool hasLastRev = false;
    };

    std::wstring JsonScalarToW(const json& v) {
        if (v.is_string()) return U82W(v.get<std::string>());
        if (v.is_boolean()) return v.get<bool>() ? L"true" : L"false";
        if (v.is_number_integer()) return std::to_wstring(v.get<long long>());
        if (v.is_number_unsigned())
            return std::to_wstring(v.get<unsigned long long>());
        if (v.is_number_float()) {
            char buf[64];
            snprintf(buf, sizeof(buf), "%.10g", v.get<double>());
            return U82W(buf);
        }
        return L"";
    }

    void FlattenSettings(const json& node, const std::wstring& prefix, JsonKv& out) {
        if (!node.is_object()) return;
        for (auto it = node.begin(); it != node.end(); ++it) {
            // Переносим только известные секции: служебные/удалённые ключи
            // (в т.ч. от прежнего облачного режима) не нужны.
            if (prefix.empty() && it.key() != "system" &&
                it.key() != "markdown" && it.key() != "server") {
                continue;
            }
            const std::wstring key = prefix.empty()
                ? U82W(it.key()) : (prefix + L"." + U82W(it.key()));
            if (it.value().is_object()) {
                FlattenSettings(it.value(), key, out);
                continue;
            }
            if (!it.value().is_primitive() || it.value().is_null()) continue;
            const std::wstring value = JsonScalarToW(it.value());
            if (key == L"server.lastRev") {
                out.serverLastRev = value;
                out.hasLastRev = true;
                continue;
            }
            out.items.emplace_back(key, value);
        }
    }

    bool ImportSettingsFromJson() {
        if (MigrationFlagDone(L"migration.settings_json")) return true;

        const std::wstring path = AppPaths::SettingsPath();
        if (!FileExists(path)) {
            SetMigrationFlag(L"migration.settings_json");
            return true;
        }

        std::string content;
        json j;
        bool parsed = false;
        if (ReadWholeFile(path, content)) {
            try { j = json::parse(content); parsed = j.is_object(); }
            catch (...) { parsed = false; }
        }
        if (!parsed) {
            std::wstring backupName;
            AppPaths::BackupFileWithDate(path, &backupName);
            g_settingsLoadFailed = true;
            SetError(L"settings.json не разобран — миграция настроек пропущена "
                L"(запись настроек заблокирована)");
            return false;
        }

        JsonKv kv;
        FlattenSettings(j, L"", kv);
        // Старое значение sync=1 (внешнее облако) больше не поддерживается.
        for (auto& item : kv.items) {
            if (item.first == L"system.sync") {
                item.second = (item.second == L"2") ? L"2" : L"0";
            }
        }

        Transaction tx;
        if (!tx.Ok()) return false;
        if (!SqlStore::SettingsSetMany(kv.items)) return false;
        if (kv.hasLastRev) {
            SqlStore::SyncStateSet(L"server.base_rev", kv.serverLastRev);
        }
        if (!tx.Commit()) return false;

        CopyBeforeMigration(path);
        SetMigrationFlag(L"migration.settings_json");
        g_justMigrated = true;
        OutputDebugStringW((L"[SqlStore] settings.json импортирован: " +
            std::to_wstring((int)kv.items.size()) + L" ключей\n").c_str());
        return true;
    }

    // =============================================================
    // Тени строк из БД
    // =============================================================
    bool LoadTaskShadow() {
        g_taskShadow.clear();
        Stmt st;
        if (!st.Prepare(L"SELECT id,text,state,was_red,has_due,due_date,priority,"
            L"extra1,extra2,extra3,extra4,extra5,updated_at,deleted,rev FROM tasks"))
            return false;
        int rc;
        while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
            TaskRow r;
            r.id = ColumnW(st.get(), 0);
            r.text = ColumnW(st.get(), 1);
            r.state = (int)ColumnLL(st.get(), 2);
            r.wasRed = ColumnLL(st.get(), 3) != 0;
            r.hasDue = ColumnLL(st.get(), 4) != 0;
            if (r.hasDue) {
                const std::wstring due = ColumnW(st.get(), 5);
                int Y = 0, M = 0, D = 0;
                if (swscanf_s(due.c_str(), L"%d-%d-%d", &Y, &M, &D) == 3) {
                    r.dueY = Y; r.dueM = M; r.dueD = D;
                }
            }
            r.priority = (int)ColumnLL(st.get(), 6);
            r.e1 = ColumnW(st.get(), 7);
            r.e2 = ColumnW(st.get(), 8);
            r.e3 = ColumnW(st.get(), 9);
            r.e4 = ColumnW(st.get(), 10);
            r.e5 = ColumnW(st.get(), 11);
            r.updated = ColumnW(st.get(), 12);
            r.deleted = ColumnLL(st.get(), 13) != 0;
            const long long rev = ColumnLL(st.get(), 14);
            if (rev > g_rowRev) g_rowRev = rev;
            g_taskShadow[r.id] = r.Sig();
        }
        if (rc != SQLITE_DONE) {
            SetErrorDb(L"select tasks");
            return false;
        }
        return true;
    }

    bool LoadNoteShadows() {
        g_noteShadow.clear();
        g_textShadow.clear();
        g_folderShadow.clear();

        {
            Stmt st;
            if (!st.Prepare(L"SELECT id,title,folder_id,updated_at,deleted,rev "
                L"FROM notes"))
                return false;
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                NoteRow r;
                r.id = ColumnW(st.get(), 0);
                r.title = ColumnW(st.get(), 1);
                r.folder = ColumnW(st.get(), 2);
                r.updated = ColumnW(st.get(), 3);
                r.deleted = ColumnLL(st.get(), 4) != 0;
                const long long rev = ColumnLL(st.get(), 5);
                if (rev > g_rowRev) g_rowRev = rev;
                g_noteShadow[r.id] = r.Sig();
            }
            if (rc != SQLITE_DONE) { SetErrorDb(L"select notes"); return false; }
        }
        {
            Stmt st;
            if (!st.Prepare(L"SELECT note_id,content,updated_at,rev FROM note_texts"))
                return false;
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                TextRow r;
                r.noteId = ColumnW(st.get(), 0);
                r.content = ColumnW(st.get(), 1);
                r.updated = ColumnW(st.get(), 2);
                const long long rev = ColumnLL(st.get(), 3);
                if (rev > g_rowRev) g_rowRev = rev;
                g_textShadow[r.noteId] = r.Sig();
            }
            if (rc != SQLITE_DONE) { SetErrorDb(L"select note_texts"); return false; }
        }
        {
            Stmt st;
            if (!st.Prepare(L"SELECT id,parent_id,name,color,updated_at,deleted,rev "
                L"FROM note_folders"))
                return false;
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                FolderRow r;
                r.id = ColumnW(st.get(), 0);
                r.parent = ColumnW(st.get(), 1);
                r.name = ColumnW(st.get(), 2);
                r.color = ColumnW(st.get(), 3);
                r.updated = ColumnW(st.get(), 4);
                r.deleted = ColumnLL(st.get(), 5) != 0;
                const long long rev = ColumnLL(st.get(), 6);
                if (rev > g_rowRev) g_rowRev = rev;
                g_folderShadow[r.id] = r.Sig();
            }
            if (rc != SQLITE_DONE) { SetErrorDb(L"select note_folders"); return false; }
        }
        return true;
    }

} // namespace

// =============================================================
// Публичный API
// =============================================================
namespace SqlStore {

    bool Init() {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (g_ready) return true;
        if (g_db) return false;
        g_justMigrated = false;   // флаг — про текущую инициализацию

        std::wstring dir = AppPaths::DataDir();
        if (!dir.empty() && dir.back() != L'\\') dir += L'\\';
        dir += L"data";
        if (!AppPaths::EnsureDir(dir)) {
            SetError(L"не удалось создать папку данных: " + dir);
            return false;
        }
        g_dbPath = dir + L"\\taskas.db";

        sqlite3* db = nullptr;
        const int rc = sqlite3_open16(g_dbPath.c_str(), &db);
        if (rc != SQLITE_OK || !db) {
            SetError(L"не удалось открыть БД " + g_dbPath);
            if (db) sqlite3_close(db);
            return false;
        }
        g_db = db;
        sqlite3_busy_timeout(g_db, 5000);

        if (!ApplySchema()) {
            sqlite3_close(g_db);
            g_db = nullptr;
            return false;
        }

        g_ready = true;
        OutputDebugStringW((L"[SqlStore] БД: " + g_dbPath + L"\n").c_str());

        // Разовая миграция JSON. Ошибка отдельного файла не роняет БД:
        // соответствующий раздел просто блокируется (SAFE-01).
        ImportSettingsFromJson();
        ImportTasksFromJson();
        ImportNotesFromJson();

        if (!LoadTaskShadow() || !LoadNoteShadows()) {
            g_ready = false;
            sqlite3_close(g_db);
            g_db = nullptr;
            return false;
        }
        return true;
    }

    void Shutdown() {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        g_ready = false;
        if (g_db) {
            // WAL: слить журнал в основной файл и закрыть соединение.
            sqlite3_exec(g_db, "PRAGMA wal_checkpoint(TRUNCATE)",
                nullptr, nullptr, nullptr);
            sqlite3_close(g_db);
            g_db = nullptr;
        }
        g_taskShadow.clear();
        g_noteShadow.clear();
        g_textShadow.clear();
        g_folderShadow.clear();
    }

    bool IsReady() { return g_ready; }
    std::wstring DbPath() { return g_dbPath; }
    std::wstring LastError() { return g_lastError; }
    bool JustMigrated() { return g_justMigrated; }

    bool SettingsWritable() { return g_ready && !g_settingsLoadFailed; }
    bool TasksWritable() { return g_ready && !g_tasksLoadFailed; }
    bool NotesWritable() { return g_ready && !g_notesLoadFailed; }

    // =============================================================
    // Задачи
    // =============================================================
    bool LoadTasks(std::vector<Task>& outTasks, std::wstring& outLastModified,
        std::vector<Tombstone>& outDeleted)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        outTasks.clear();
        outDeleted.clear();
        outLastModified.clear();
        if (!g_ready) return false;

        Stmt st;
        if (!st.Prepare(L"SELECT id,text,state,was_red,has_due,due_date,priority,"
            L"extra1,extra2,extra3,extra4,extra5,updated_at,deleted FROM tasks"))
            return false;

        int rc;
        while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
            const std::wstring id = ColumnW(st.get(), 0);
            if (id.empty()) continue;
            const bool deleted = ColumnLL(st.get(), 13) != 0;
            const std::wstring updated = ColumnW(st.get(), 12);
            if (deleted) {
                outDeleted.push_back(Tombstone{ id, updated });
                continue;
            }
            Task t{};
            t.id = id;
            t.text = ColumnW(st.get(), 1);
            int state = (int)ColumnLL(st.get(), 2);
            if (state < 0 || state > 2) state = 1;
            t.state = (TaskState)state;
            t.wasRed = ColumnLL(st.get(), 3) != 0;
            t.hasDue = ColumnLL(st.get(), 4) != 0;
            if (t.hasDue) {
                const std::wstring due = ColumnW(st.get(), 5);
                if (!ParseDueDate(due, t.due)) t.hasDue = false;
            }
            int pr = (int)ColumnLL(st.get(), 6);
            if (pr < -1 || pr > 4) pr = -1;
            t.priority = (TaskPriority)pr;
            t.extra1 = ColumnW(st.get(), 7);
            t.extra2 = ColumnW(st.get(), 8);
            t.extra3 = ColumnW(st.get(), 9);
            t.extra4 = ColumnW(st.get(), 10);
            t.extra5 = ColumnW(st.get(), 11);
            t.modified = updated;
            if (updated > outLastModified) outLastModified = updated;
            outTasks.push_back(std::move(t));
        }
        if (rc != SQLITE_DONE) {
            SetErrorDb(L"select tasks");
            return false;
        }
        return true;
    }

    bool LoadTasksIntoMemory(std::wstring& outLastModified) {
        std::vector<Task> tasks;
        std::vector<Tombstone> deleted;
        if (!LoadTasks(tasks, outLastModified, deleted)) return false;
        g_tasks = std::move(tasks);
        g_deletedTasks = std::move(deleted);
        return true;
    }

    bool SaveTasks(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deleted)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready) return false;
        if (!TasksWritable()) {
            OutputDebugStringW(L"[SqlStore] SaveTasks: запись заблокирована\n");
            return false;
        }

        std::map<std::wstring, TaskRow> rows;
        for (const auto& t : tasks) {
            if (t.id.empty()) continue;
            rows[t.id] = MakeTaskRow(t);
        }
        for (const auto& t : deleted) {
            if (t.id.empty()) continue;
            if (rows.count(t.id)) continue;   // живую задачу не теряем
            rows[t.id] = MakeDeletedTaskRow(t);
        }

        // Защита от затирания: «нет ни задач, ни надгробий», хотя в БД данные
        // есть — это признак сбоя загрузки, а не удаления (удаление всегда
        // оставляет надгробие). Лучше не записать, чем потерять всё.
        if (rows.empty() && !g_taskShadow.empty()) {
            SetError(L"SaveTasks: пустой снимок при непустой БД — запись отклонена");
            return false;
        }

        std::map<std::wstring, std::wstring> shadow = g_taskShadow;
        Transaction tx;
        if (!tx.Ok()) return false;
        if (!SyncRows<TaskRow>("tasks",
            L"INSERT INTO tasks"
            L"(id,text,state,was_red,has_due,due_date,priority,extra1,extra2,"
            L"extra3,extra4,extra5,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15) "
            L"ON CONFLICT(id) DO UPDATE SET "
            L"text=excluded.text, state=excluded.state, "
            L"was_red=excluded.was_red, has_due=excluded.has_due, "
            L"due_date=excluded.due_date, priority=excluded.priority, "
            L"extra1=excluded.extra1, extra2=excluded.extra2, "
            L"extra3=excluded.extra3, extra4=excluded.extra4, "
            L"extra5=excluded.extra5, updated_at=excluded.updated_at, "
            L"deleted=excluded.deleted, rev=excluded.rev",
            rows, shadow, &UpsertTaskRow, g_rowRev))
        {
            return false;
        }
        // Outbox-пометки пишем в ТОЙ ЖЕ транзакции, что и данные: после
        // перезапуска приложение не потеряет, что именно уже разошлось с
        // сервером (пометки дублируют in-memory dirty-набор ServerSync).
        if (ServerSync::HasDirty()) {
            const ServerSync::DirtySnapshot pending = ServerSync::SnapshotDirty();
            for (const auto& kv : pending.taskGens) {
                OutboxPut(L"task", kv.first, kv.second, L"upsert");
            }
        }
        if (!tx.Commit()) return false;
        g_taskShadow = std::move(shadow);
        return true;
    }

    // =============================================================
    // Заметки
    // =============================================================
    bool LoadNotes(std::vector<Note>& outNotes,
        std::vector<NoteFolder>& outFolders,
        std::vector<Tombstone>& outDeletedNotes,
        std::vector<Tombstone>& outDeletedNoteFolders,
        std::wstring& outLastModified)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        outNotes.clear();
        outFolders.clear();
        outDeletedNotes.clear();
        outDeletedNoteFolders.clear();
        outLastModified.clear();
        if (!g_ready) return false;

        // Тексты — во временную карту.
        std::map<std::wstring, std::wstring> texts;
        {
            Stmt st;
            if (!st.Prepare(L"SELECT note_id, content, updated_at FROM note_texts"))
                return false;
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                const std::wstring id = ColumnW(st.get(), 0);
                if (id.empty()) continue;
                texts[id] = ColumnW(st.get(), 1);
                const std::wstring upd = ColumnW(st.get(), 2);
                if (upd > outLastModified) outLastModified = upd;
            }
            if (rc != SQLITE_DONE) { SetErrorDb(L"select note_texts"); return false; }
        }

        {
            Stmt st;
            if (!st.Prepare(L"SELECT id,title,folder_id,updated_at,deleted FROM notes"))
                return false;
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                const std::wstring id = ColumnW(st.get(), 0);
                if (id.empty()) continue;
                const std::wstring updated = ColumnW(st.get(), 3);
                if (ColumnLL(st.get(), 4) != 0) {
                    outDeletedNotes.push_back(Tombstone{ id, updated });
                    continue;
                }
                Note n;
                n.id = id;
                n.title = ColumnW(st.get(), 1);
                if (n.title.empty()) n.title = id;
                n.folderId = ColumnW(st.get(), 2);
                n.modified = updated;
                auto it = texts.find(id);
                if (it != texts.end()) n.text = it->second;
                if (updated > outLastModified) outLastModified = updated;
                outNotes.push_back(std::move(n));
            }
            if (rc != SQLITE_DONE) { SetErrorDb(L"select notes"); return false; }
        }

        {
            Stmt st;
            if (!st.Prepare(L"SELECT id,parent_id,name,color,updated_at,deleted "
                L"FROM note_folders"))
                return false;
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                const std::wstring id = ColumnW(st.get(), 0);
                if (id.empty()) continue;
                const std::wstring updated = ColumnW(st.get(), 4);
                if (ColumnLL(st.get(), 5) != 0) {
                    outDeletedNoteFolders.push_back(Tombstone{ id, updated });
                    continue;
                }
                NoteFolder f;
                f.id = id;
                f.parentId = ColumnW(st.get(), 1);
                f.name = ColumnW(st.get(), 2);
                if (f.name.empty()) f.name = id;
                f.color = ColumnW(st.get(), 3);
                f.modified = updated;
                if (updated > outLastModified) outLastModified = updated;
                outFolders.push_back(std::move(f));
            }
            if (rc != SQLITE_DONE) { SetErrorDb(L"select note_folders"); return false; }
        }
        return true;
    }

    bool LoadNotesIntoMemory() {
        std::vector<Note> notes;
        std::vector<NoteFolder> folders;
        std::vector<Tombstone> deletedNotes;
        std::vector<Tombstone> deletedFolders;
        std::wstring ts;
        if (!LoadNotes(notes, folders, deletedNotes, deletedFolders, ts)) return false;
        g_notes = std::move(notes);
        g_noteFolders = std::move(folders);
        g_deletedNotes = std::move(deletedNotes);
        g_deletedNoteFolders = std::move(deletedFolders);
        g_notesLastModified = ts;
        return true;
    }

    bool SaveNotes(const std::vector<Note>& notes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedNotes,
        const std::vector<Tombstone>& deletedFolders,
        const std::wstring& lastModified)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        (void)lastModified;
        if (!g_ready) return false;
        if (!NotesWritable()) {
            OutputDebugStringW(L"[SqlStore] SaveNotes: запись заблокирована\n");
            return false;
        }

        std::map<std::wstring, NoteRow> noteRows;
        for (const auto& n : notes) {
            if (n.id.empty()) continue;
            noteRows[n.id] = MakeNoteRow(n);
        }
        for (const auto& t : deletedNotes) {
            if (t.id.empty()) continue;
            if (noteRows.count(t.id)) continue;
            noteRows[t.id] = MakeDeletedNoteRow(t);
        }

        std::map<std::wstring, TextRow> textRows;
        for (const auto& n : notes) {
            if (n.id.empty()) continue;
            TextRow r;
            r.noteId = n.id;
            r.content = n.text;
            r.updated = n.modified.empty() ? MakeUpdatedNow() : n.modified;
            textRows[n.id] = std::move(r);
        }
        for (const auto& t : deletedNotes) textRows.erase(t.id);

        std::map<std::wstring, FolderRow> folderRows;
        for (const auto& f : folders) {
            if (f.id.empty()) continue;
            folderRows[f.id] = MakeFolderRow(f);
        }
        for (const auto& t : deletedFolders) {
            if (t.id.empty()) continue;
            if (folderRows.count(t.id)) continue;
            folderRows[t.id] = MakeDeletedFolderRow(t);
        }

        // Та же защита, что и для задач: полностью пустой снимок при непустой
        // БД — сбой загрузки, а не «пользователь всё удалил».
        if (noteRows.empty() && textRows.empty() && folderRows.empty() &&
            (!g_noteShadow.empty() || !g_textShadow.empty() ||
                !g_folderShadow.empty())) {
            SetError(L"SaveNotes: пустой снимок при непустой БД — запись отклонена");
            return false;
        }

        std::map<std::wstring, std::wstring> noteShadow = g_noteShadow;
        std::map<std::wstring, std::wstring> textShadow = g_textShadow;
        std::map<std::wstring, std::wstring> folderShadow = g_folderShadow;

        Transaction tx;
        if (!tx.Ok()) return false;
        if (!SyncRows<NoteRow>("notes",
            L"INSERT INTO notes"
            L"(id,title,folder_id,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6) "
            L"ON CONFLICT(id) DO UPDATE SET title=excluded.title, "
            L"folder_id=excluded.folder_id, updated_at=excluded.updated_at, "
            L"deleted=excluded.deleted, rev=excluded.rev",
            noteRows, noteShadow, &UpsertNoteRow, g_rowRev))
            return false;
        if (!SyncTextRows(textRows, textShadow, g_rowRev)) return false;
        if (!SyncRows<FolderRow>("note_folders",
            L"INSERT INTO note_folders"
            L"(id,parent_id,name,color,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6,?7) "
            L"ON CONFLICT(id) DO UPDATE SET parent_id=excluded.parent_id, "
            L"name=excluded.name, color=excluded.color, "
            L"updated_at=excluded.updated_at, deleted=excluded.deleted, "
            L"rev=excluded.rev",
            folderRows, folderShadow, &UpsertFolderRow, g_rowRev))
            return false;
        // Outbox-пометки заметок и папок — в одной транзакции с данными.
        if (ServerSync::HasDirty()) {
            const ServerSync::DirtySnapshot pending = ServerSync::SnapshotDirty();
            for (const auto& kv : pending.noteGens) {
                OutboxPut(L"note", kv.first, kv.second, L"upsert");
            }
            for (const auto& kv : pending.folderGens) {
                OutboxPut(L"folder", kv.first, kv.second, L"upsert");
            }
        }
        if (!tx.Commit()) return false;

        g_noteShadow = std::move(noteShadow);
        g_textShadow = std::move(textShadow);
        g_folderShadow = std::move(folderShadow);
        return true;
    }

    // =============================================================
    // Файлы: только метаданные
    // =============================================================
    bool SaveFileMeta(const std::wstring& code, const std::wstring& name,
        const std::wstring& mime, long long size, const std::wstring& sha256)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || code.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"INSERT OR REPLACE INTO files"
            L"(id,code,name,mime,size,sha256,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6,?7,0,?8)"))
            return false;
        const std::wstring now = MakeUpdatedNow();
        BindText(st.get(), 1, code);
        BindText(st.get(), 2, code);
        BindText(st.get(), 3, name);
        BindText(st.get(), 4, mime);
        sqlite3_bind_int64(st.get(), 5, size);
        BindText(st.get(), 6, sha256);
        BindText(st.get(), 7, now);
        sqlite3_bind_int64(st.get(), 8, ++g_rowRev);
        if (sqlite3_step(st.get()) != SQLITE_DONE) {
            SetErrorDb(L"upsert files");
            return false;
        }
        return true;
    }

    // =============================================================
    // settings / sync_state
    // =============================================================
    bool SettingsGet(const std::wstring& key, std::wstring& outValue) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        outValue.clear();
        if (!g_ready || key.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"SELECT value FROM settings WHERE key = ?1")) return false;
        BindText(st.get(), 1, key);
        if (sqlite3_step(st.get()) != SQLITE_ROW) return false;
        outValue = ColumnW(st.get(), 0);
        return true;
    }

    bool SettingsSet(const std::wstring& key, const std::wstring& value) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || key.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"INSERT OR REPLACE INTO settings(key,value)"
            L" VALUES(?1,?2)"))
            return false;
        BindText(st.get(), 1, key);
        BindText(st.get(), 2, value);
        if (sqlite3_step(st.get()) != SQLITE_DONE) {
            SetErrorDb(L"upsert settings");
            return false;
        }
        return true;
    }

    bool SettingsSetMany(
        const std::vector<std::pair<std::wstring, std::wstring>>& kv)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready) return false;
        if (kv.empty()) return true;
        Stmt st;
        if (!st.Prepare(L"INSERT OR REPLACE INTO settings(key,value)"
            L" VALUES(?1,?2)"))
            return false;
        Transaction tx;
        if (!tx.Ok()) return false;
        for (const auto& item : kv) {
            if (item.first.empty()) continue;
            sqlite3_reset(st.get());
            sqlite3_clear_bindings(st.get());
            BindText(st.get(), 1, item.first);
            BindText(st.get(), 2, item.second);
            if (sqlite3_step(st.get()) != SQLITE_DONE) {
                SetErrorDb(L"upsert settings");
                return false;
            }
        }
        return tx.Commit();
    }

    bool SettingsLoadAll(
        std::vector<std::pair<std::wstring, std::wstring>>& out)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        out.clear();
        if (!g_ready) return false;
        Stmt st;
        if (!st.Prepare(L"SELECT key,value FROM settings")) return false;
        int rc;
        while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
            out.emplace_back(ColumnW(st.get(), 0), ColumnW(st.get(), 1));
        }
        return rc == SQLITE_DONE;
    }

    bool SyncStateGet(const std::wstring& key, std::wstring& outValue) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        outValue.clear();
        if (!g_ready || key.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"SELECT value FROM sync_state WHERE key = ?1")) return false;
        BindText(st.get(), 1, key);
        if (sqlite3_step(st.get()) != SQLITE_ROW) return false;
        outValue = ColumnW(st.get(), 0);
        return true;
    }

    bool SyncStateSet(const std::wstring& key, const std::wstring& value) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || key.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"INSERT OR REPLACE INTO sync_state(key,value)"
            L" VALUES(?1,?2)"))
            return false;
        BindText(st.get(), 1, key);
        BindText(st.get(), 2, value);
        if (sqlite3_step(st.get()) != SQLITE_DONE) {
            SetErrorDb(L"upsert sync_state");
            return false;
        }
        return true;
    }

    // =============================================================
    // Outbox
    // =============================================================
    bool OutboxPut(const std::wstring& entity, const std::wstring& id,
        unsigned long long generation, const std::wstring& operation)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || entity.empty() || id.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"INSERT OR REPLACE INTO outbox"
            L"(entity,id,generation,operation) VALUES(?1,?2,?3,?4)"))
            return false;
        BindText(st.get(), 1, entity);
        BindText(st.get(), 2, id);
        sqlite3_bind_int64(st.get(), 3, (sqlite3_int64)generation);
        BindText(st.get(), 4, operation.empty() ? L"upsert" : operation);
        if (sqlite3_step(st.get()) != SQLITE_DONE) {
            SetErrorDb(L"outbox put");
            return false;
        }
        return true;
    }

    bool OutboxDelete(const std::wstring& entity, const std::wstring& id) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || entity.empty() || id.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"DELETE FROM outbox WHERE entity = ?1 AND id = ?2"))
            return false;
        BindText(st.get(), 1, entity);
        BindText(st.get(), 2, id);
        return sqlite3_step(st.get()) == SQLITE_DONE;
    }

    bool OutboxDeleteIfGeneration(const std::wstring& entity,
        const std::wstring& id, unsigned long long generation)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || entity.empty() || id.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"DELETE FROM outbox WHERE entity = ?1 AND id = ?2 "
            L"AND generation = ?3"))
            return false;
        BindText(st.get(), 1, entity);
        BindText(st.get(), 2, id);
        sqlite3_bind_int64(st.get(), 3, (sqlite3_int64)generation);
        return sqlite3_step(st.get()) == SQLITE_DONE;
    }

    bool OutboxClear() {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready) return false;
        Stmt st;
        if (!st.Prepare(L"DELETE FROM outbox")) return false;
        return sqlite3_step(st.get()) == SQLITE_DONE;
    }

    bool OutboxLoad(std::vector<SqlOutboxRow>& out) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        out.clear();
        if (!g_ready) return false;
        Stmt st;
        if (!st.Prepare(L"SELECT entity,id,generation,operation FROM outbox"))
            return false;
        int rc;
        while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
            SqlOutboxRow r;
            r.entity = ColumnW(st.get(), 0);
            r.id = ColumnW(st.get(), 1);
            r.generation = (unsigned long long)ColumnLL(st.get(), 2);
            r.operation = ColumnW(st.get(), 3);
            out.push_back(std::move(r));
        }
        return rc == SQLITE_DONE;
    }

    // =============================================================
    // SAFE-01
    // =============================================================
    bool TasksLoadFailed(std::wstring& outMessage, std::wstring& outBackupName) {
        outMessage.clear();
        outBackupName.clear();
        if (!g_tasksLoadFailed) return false;
        outBackupName = g_tasksLoadBackup;
        outMessage = outBackupName.empty()
            ? L"tasks_local.json повреждён — задачи не загружены, запись заблокирована"
            : L"tasks_local.json повреждён — задачи не загружены, запись заблокирована. "
              L"Резервная копия: " + outBackupName;
        return true;
    }

    bool NotesLoadFailed(std::wstring& outMessage, std::wstring& outBackupName) {
        outMessage.clear();
        outBackupName.clear();
        if (!g_notesLoadFailed) return false;
        outBackupName = g_notesLoadBackup;
        outMessage = outBackupName.empty()
            ? L"notes_local.json повреждён — заметки не загружены, запись заблокирована"
            : L"notes_local.json повреждён — заметки не загружены, запись заблокирована. "
              L"Резервная копия: " + outBackupName;
        return true;
    }

} // namespace SqlStore
