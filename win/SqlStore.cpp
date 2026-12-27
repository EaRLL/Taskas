// SqlStore.cpp — локальное хранилище Taskas в SQLite (winsqlite3 из Windows SDK).
//
// Схема (без шифрования, как решил владелец):
//   settings(key,value)          — все настройки приложения
//   tasks(...)                   — задачи; надгробия = deleted=1
//   notes / note_texts           — метаданные и Markdown-текст заметок
//   note_folders                 — папки заметок
//   canvases                     — холсты целиком (data — JSON)
//   files                        — ТОЛЬКО метаданные файлов «Обмена»
//   sync_state(key,value)        — base_rev сервера и служебные флаги
//   outbox(entity,id,generation) — постоянные пометки локальных изменений
#define NOMINMAX
#include "SqlStore.h"
#include "Lang.h"

#include "AppSettings.h"
#include "NotesStore.h"
#include "ServerSync.h"
#include "UtfConv.h"

#include <winsqlite3.h>

#include <cstdio>
#include <map>
#include <mutex>

#pragma comment(lib, "winsqlite3.lib")

namespace {

    // =============================================================
    // Состояние модуля
    // =============================================================
    sqlite3* g_db = nullptr;
    // Рекурсивный мьютекс: Init() держит блокировку и вызывает публичные
    // функции (чтение теней строк, настройки) — им нужна возможность взять
    // её снова.
    std::recursive_mutex g_mutex;
    std::wstring g_lastError;
    std::wstring g_dbPath;
    bool g_ready = false;

    // Локальный счётчик записей строк ( rev ).
    long long g_rowRev = 0;

    // Тени записей БД: id -> сигнатура содержимого. Позволяют писать в БД
    // только реально изменившиеся строки.
    std::map<std::wstring, std::wstring> g_taskShadow;
    std::map<std::wstring, std::wstring> g_noteShadow;
    std::map<std::wstring, std::wstring> g_textShadow;
    std::map<std::wstring, std::wstring> g_folderShadow;
    std::map<std::wstring, std::wstring> g_canvasShadow;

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
    // только на внешнем уровне (нужно для составных записей).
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

    struct CanvasRow {
        std::wstring id, title, data, updated;
        bool deleted = false;

        std::wstring Sig() const {
            std::wstring s;
            s += deleted ? L'1' : L'0';
            s += L'\x1f'; s += updated;
            s += L'\x1f'; s += title;
            s += L'\x1f'; s += data;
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

    CanvasRow MakeCanvasRow(const Canvas& c) {
        CanvasRow r;
        r.id = c.id;
        r.title = c.title;
        r.data = c.data;
        r.updated = c.modified.empty() ? MakeUpdatedNow() : c.modified;
        r.deleted = false;
        return r;
    }

    CanvasRow MakeDeletedCanvasRow(const Tombstone& t) {
        CanvasRow r;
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
CREATE TABLE IF NOT EXISTS canvases(
    id         TEXT PRIMARY KEY,
    title      TEXT NOT NULL DEFAULT '',
    data       TEXT NOT NULL DEFAULT '',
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
CREATE INDEX IF NOT EXISTS idx_canvases_rev  ON canvases(rev);
CREATE INDEX IF NOT EXISTS idx_files_rev     ON files(rev);
CREATE INDEX IF NOT EXISTS idx_notes_folder  ON notes(folder_id);
CREATE INDEX IF NOT EXISTS idx_outbox_entity ON outbox(entity);
CREATE TABLE IF NOT EXISTS note_activity(
    note_id        TEXT PRIMARY KEY,
    last_opened_at INTEGER NOT NULL DEFAULT 0,  -- Unix ms
    view_count     INTEGER NOT NULL DEFAULT 0,
    scroll_pos     INTEGER NOT NULL DEFAULT 0,  -- px in view mode
    scroll_max     INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_note_activity_opened ON note_activity(last_opened_at);
CREATE INDEX IF NOT EXISTS idx_note_activity_views  ON note_activity(view_count);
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

    bool UpsertCanvasRow(sqlite3_stmt* st, const CanvasRow& r, long long rev) {
        sqlite3_reset(st);
        sqlite3_clear_bindings(st);
        BindText(st, 1, r.id);
        BindText(st, 2, r.title);
        BindText(st, 3, r.data);
        BindText(st, 4, r.updated);
        sqlite3_bind_int(st, 5, r.deleted ? 1 : 0);
        sqlite3_bind_int64(st, 6, rev);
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

    bool LoadCanvasShadow() {
        g_canvasShadow.clear();
        Stmt st;
        if (!st.Prepare(L"SELECT id,title,data,updated_at,deleted,rev FROM canvases"))
            return false;
        int rc;
        while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
            CanvasRow r;
            r.id = ColumnW(st.get(), 0);
            r.title = ColumnW(st.get(), 1);
            r.data = ColumnW(st.get(), 2);
            r.updated = ColumnW(st.get(), 3);
            r.deleted = ColumnLL(st.get(), 4) != 0;
            const long long rev = ColumnLL(st.get(), 5);
            if (rev > g_rowRev) g_rowRev = rev;
            g_canvasShadow[r.id] = r.Sig();
        }
        if (rc != SQLITE_DONE) {
            SetErrorDb(L"select canvases");
            return false;
        }
        return true;
    }

    // =============================================================
    // Сборка строк для атомарного сохранения серверного состояния
    // =============================================================
    std::map<std::wstring, TaskRow> BuildTaskRows(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deleted)
    {
        std::map<std::wstring, TaskRow> rows;
        for (const auto& t : tasks) {
            if (t.id.empty()) continue;
            rows[t.id] = MakeTaskRow(t);
        }
        for (const auto& t : deleted) {
            if (t.id.empty()) continue;
            if (rows.count(t.id)) continue;
            rows[t.id] = MakeDeletedTaskRow(t);
        }
        return rows;
    }

    std::map<std::wstring, NoteRow> BuildNoteRows(const std::vector<Note>& notes,
        const std::vector<Tombstone>& deletedNotes)
    {
        std::map<std::wstring, NoteRow> rows;
        for (const auto& n : notes) {
            if (n.id.empty()) continue;
            rows[n.id] = MakeNoteRow(n);
        }
        for (const auto& t : deletedNotes) {
            if (t.id.empty()) continue;
            if (rows.count(t.id)) continue;
            rows[t.id] = MakeDeletedNoteRow(t);
        }
        return rows;
    }

    std::map<std::wstring, TextRow> BuildTextRows(const std::vector<Note>& notes,
        const std::vector<Tombstone>& deletedNotes)
    {
        std::map<std::wstring, TextRow> rows;
        for (const auto& n : notes) {
            if (n.id.empty() || !n.hasText) continue;
            TextRow r;
            r.noteId = n.id;
            r.content = n.text;
            r.updated = n.textModified.empty()
                ? (n.modified.empty() ? MakeUpdatedNow() : n.modified)
                : n.textModified;
            rows[n.id] = std::move(r);
        }
        for (const auto& t : deletedNotes) rows.erase(t.id);
        return rows;
    }

    std::map<std::wstring, FolderRow> BuildFolderRows(const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedFolders)
    {
        std::map<std::wstring, FolderRow> rows;
        for (const auto& f : folders) {
            if (f.id.empty()) continue;
            rows[f.id] = MakeFolderRow(f);
        }
        for (const auto& t : deletedFolders) {
            if (t.id.empty()) continue;
            if (rows.count(t.id)) continue;
            rows[t.id] = MakeDeletedFolderRow(t);
        }
        return rows;
    }

    std::map<std::wstring, CanvasRow> BuildCanvasRows(const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases)
    {
        std::map<std::wstring, CanvasRow> rows;
        for (const auto& c : canvases) {
            if (c.id.empty()) continue;
            rows[c.id] = MakeCanvasRow(c);
        }
        for (const auto& t : deletedCanvases) {
            if (t.id.empty()) continue;
            if (rows.count(t.id)) continue;
            rows[t.id] = MakeDeletedCanvasRow(t);
        }
        return rows;
    }

    // =============================================================
    // Однократная нормализация локальных меток времени в UTC.
    // Входные метки трактуются как локальное время устройства; переводим
    // их в UTC по текущему поясу.
    // =============================================================
    bool LocalClientTsToUtc(const std::wstring& in, std::wstring& out) {
        int Y = 0, M = 0, D = 0, h = 0, m = 0, s = 0, ms = 0;
        const int n = swscanf_s(in.c_str(), L"%d_%d_%d_%d_%d_%d_%d",
            &Y, &M, &D, &h, &m, &s, &ms);
        if (n < 6) return false;
        SYSTEMTIME local{};
        local.wYear = (WORD)Y; local.wMonth = (WORD)M; local.wDay = (WORD)D;
        local.wHour = (WORD)h; local.wMinute = (WORD)m; local.wSecond = (WORD)s;
        local.wMilliseconds = (WORD)(n >= 7 && ms >= 0 && ms <= 999 ? ms : 0);
        if (Y < 2000 || Y > 2100 || M < 1 || M > 12 || D < 1 || D > 31 ||
            h > 23 || m > 59 || s > 59) return false;
        FILETIME ft{};
        if (!SystemTimeToFileTime(&local, &ft)) return false;
        SYSTEMTIME utc{};
        if (!TzSpecificLocalTimeToSystemTime(nullptr, &local, &utc)) utc = local;
        wchar_t buf[40];
        swprintf_s(buf, L"%04d_%02d_%02d_%02d_%02d_%02d_%03d",
            utc.wYear, utc.wMonth, utc.wDay,
            utc.wHour, utc.wMinute, utc.wSecond, utc.wMilliseconds);
        out = buf;
        return true;
    }

    bool NormalizeOneTableToUtc(const wchar_t* table) {
        std::wstring sql = L"SELECT rowid, updated_at FROM ";
        sql += table;
        Stmt sel;
        if (!sel.Prepare(sql.c_str())) return false;
        std::vector<std::pair<long long, std::wstring>> updates;
        int rc;
        while ((rc = sqlite3_step(sel.get())) == SQLITE_ROW) {
            const long long rowid = ColumnLL(sel.get(), 0);
            const std::wstring oldTs = ColumnW(sel.get(), 1);
            if (oldTs.empty()) continue;
            std::wstring utcTs;
            if (!LocalClientTsToUtc(oldTs, utcTs)) continue;
            if (utcTs != oldTs) updates.emplace_back(rowid, utcTs);
        }
        if (rc != SQLITE_DONE) { SetErrorDb(L"select timestamps"); return false; }
        if (updates.empty()) return true;
        std::wstring updSql = L"UPDATE ";
        updSql += table;
        updSql += L" SET updated_at = ?1 WHERE rowid = ?2";
        Stmt upd;
        if (!upd.Prepare(updSql.c_str())) return false;
        for (const auto& kv : updates) {
            sqlite3_reset(upd.get());
            sqlite3_clear_bindings(upd.get());
            BindText(upd.get(), 1, kv.second);
            sqlite3_bind_int64(upd.get(), 2, kv.first);
            if (sqlite3_step(upd.get()) != SQLITE_DONE) {
                SetErrorDb(L"update timestamp"); return false;
            }
        }
        return true;
    }

    bool MigrateTimestampsToUtcOnce() {
        {
            Stmt chk;
            if (!chk.Prepare(L"SELECT value FROM sync_state WHERE key = ?1"))
                return false;
            BindText(chk.get(), 1, L"time.utc_normalized");
            if (sqlite3_step(chk.get()) == SQLITE_ROW) {
                const std::wstring v = ColumnW(chk.get(), 0);
                if (v == L"1") return true;
            }
        }
        Transaction tx;
        if (!tx.Ok()) return false;
        if (!NormalizeOneTableToUtc(L"tasks") ||
            !NormalizeOneTableToUtc(L"notes") ||
            !NormalizeOneTableToUtc(L"note_texts") ||
            !NormalizeOneTableToUtc(L"note_folders") ||
            !NormalizeOneTableToUtc(L"canvases")) {
            return false;
        }
        Stmt flag;
        if (!flag.Prepare(L"INSERT OR REPLACE INTO sync_state(key,value) VALUES(?1,?2)"))
            return false;
        BindText(flag.get(), 1, L"time.utc_normalized");
        BindText(flag.get(), 2, L"1");
        if (sqlite3_step(flag.get()) != SQLITE_DONE) {
            SetErrorDb(L"set utc flag"); return false;
        }
        return tx.Commit();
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

        std::wstring dir = AppPaths::DataDir();
        if (!dir.empty() && dir.back() != L'\\') dir += L'\\';
        dir += L"data";
        if (!AppPaths::EnsureDir(dir)) {
            SetError(Lang_Format(Tr(L"lng_failed_create_data_folder"),
                {{L"path", dir}}));
            return false;
        }
        g_dbPath = dir + L"\\taskas.db";

        sqlite3* db = nullptr;
        const int rc = sqlite3_open16(g_dbPath.c_str(), &db);
        if (rc != SQLITE_OK || !db) {
            SetError(Lang_Format(Tr(L"lng_failed_open_database"),
                {{L"path", g_dbPath}}));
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
        OutputDebugStringW((L"[SqlStore] DB: " + g_dbPath + L"\n").c_str());

        if (!MigrateTimestampsToUtcOnce()) {
            OutputDebugStringW((L"[SqlStore] timestamp UTC normalization failed: " +
                g_lastError + L"\n").c_str());
        }

        if (!LoadTaskShadow() || !LoadNoteShadows() || !LoadCanvasShadow()) {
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
        g_canvasShadow.clear();
    }

    bool IsReady() { return g_ready; }
    std::wstring LastError() { return g_lastError; }

    // =============================================================
    // Задачи
    // =============================================================
    bool LoadTasks(std::vector<Task>& outTasks,
        std::vector<Tombstone>& outDeleted)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        outTasks.clear();
        outDeleted.clear();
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
            outTasks.push_back(std::move(t));
        }
        if (rc != SQLITE_DONE) {
            SetErrorDb(L"select tasks");
            return false;
        }
        return true;
    }

    bool LoadTasksIntoMemory() {
        std::vector<Task> tasks;
        std::vector<Tombstone> deleted;
        if (!LoadTasks(tasks, deleted)) return false;
        g_tasks = std::move(tasks);
        g_deletedTasks = std::move(deleted);
        return true;
    }

    bool SaveTasks(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deleted)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready) return false;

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
            SetError(Tr(L"lng_savetasks_empty_snapshot_non_empty_database_write_rejected"));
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

        // Тексты — во временную карту (content + собственный updated_at).
        struct LocalText { std::wstring content; std::wstring updated; };
        std::map<std::wstring, LocalText> texts;
        {
            Stmt st;
            if (!st.Prepare(L"SELECT note_id, content, updated_at FROM note_texts"))
                return false;
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                const std::wstring id = ColumnW(st.get(), 0);
                if (id.empty()) continue;
                const std::wstring upd = ColumnW(st.get(), 2);
                texts[id] = LocalText{ ColumnW(st.get(), 1), upd };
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
                n.folderId = ColumnW(st.get(), 2);
                n.modified = updated;
                auto it = texts.find(id);
                if (it != texts.end()) {
                    n.text = it->second.content;
                    n.textModified = it->second.updated;
                    n.hasText = true;
                }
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
            if (!n.hasText) continue;   // строки текста локально нет — не выдумываем её
            TextRow r;
            r.noteId = n.id;
            r.content = n.text;
            r.updated = n.textModified.empty()
                ? (n.modified.empty() ? MakeUpdatedNow() : n.modified)
                : n.textModified;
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
            SetError(Tr(L"lng_savenotes_empty_snapshot_non_empty_database_write_rejected"));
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
            for (const auto& kv : pending.noteMetaGens) {
                OutboxPut(L"note_meta", kv.first, kv.second, L"upsert");
            }
            for (const auto& kv : pending.noteTextGens) {
                OutboxPut(L"note_text", kv.first, kv.second, L"upsert");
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
    // Холсты
    // =============================================================
    bool LoadCanvases(std::vector<Canvas>& outCanvases,
        std::vector<Tombstone>& outDeletedCanvases)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        outCanvases.clear();
        outDeletedCanvases.clear();
        if (!g_ready) return false;

        Stmt st;
        if (!st.Prepare(L"SELECT id,title,data,updated_at,deleted FROM canvases"))
            return false;
        int rc;
        while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
            const std::wstring id = ColumnW(st.get(), 0);
            if (id.empty()) continue;
            const std::wstring updated = ColumnW(st.get(), 3);
            if (ColumnLL(st.get(), 4) != 0) {
                outDeletedCanvases.push_back(Tombstone{ id, updated });
                continue;
            }
            Canvas c;
            c.id = id;
            c.title = ColumnW(st.get(), 1);
            c.data = ColumnW(st.get(), 2);
            c.modified = updated;
            outCanvases.push_back(std::move(c));
        }
        if (rc != SQLITE_DONE) {
            SetErrorDb(L"select canvases");
            return false;
        }
        return true;
    }

    bool LoadCanvasesIntoMemory() {
        std::vector<Canvas> canvases;
        std::vector<Tombstone> deleted;
        if (!LoadCanvases(canvases, deleted)) return false;
        g_canvases = std::move(canvases);
        g_deletedCanvases = std::move(deleted);
        return true;
    }

    bool SaveServerState(const std::vector<Task>& tasks,
        const std::vector<Tombstone>& deletedTasks,
        const std::vector<Note>& notes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& deletedNotes,
        const std::vector<Tombstone>& deletedFolders,
        const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases,
        const std::wstring& rev)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready) return false;
        if (rev.empty()) return false;

        const std::map<std::wstring, TaskRow> taskRows = BuildTaskRows(tasks, deletedTasks);
        const std::map<std::wstring, NoteRow> noteRows = BuildNoteRows(notes, deletedNotes);
        const std::map<std::wstring, TextRow> textRows = BuildTextRows(notes, deletedNotes);
        const std::map<std::wstring, FolderRow> folderRows = BuildFolderRows(folders, deletedFolders);
        const std::map<std::wstring, CanvasRow> canvasRows = BuildCanvasRows(canvases, deletedCanvases);

        std::map<std::wstring, std::wstring> taskShadow = g_taskShadow;
        std::map<std::wstring, std::wstring> noteShadow = g_noteShadow;
        std::map<std::wstring, std::wstring> textShadow = g_textShadow;
        std::map<std::wstring, std::wstring> folderShadow = g_folderShadow;
        std::map<std::wstring, std::wstring> canvasShadow = g_canvasShadow;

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
            taskRows, taskShadow, &UpsertTaskRow, g_rowRev))
            return false;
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
        if (!SyncRows<CanvasRow>("canvases",
            L"INSERT INTO canvases"
            L"(id,title,data,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6) "
            L"ON CONFLICT(id) DO UPDATE SET title=excluded.title, "
            L"data=excluded.data, updated_at=excluded.updated_at, "
            L"deleted=excluded.deleted, rev=excluded.rev",
            canvasRows, canvasShadow, &UpsertCanvasRow, g_rowRev))
            return false;

        // Outbox-пометки неподтверждённых изменений — в той же транзакции.
        if (ServerSync::HasDirty()) {
            const ServerSync::DirtySnapshot pending = ServerSync::SnapshotDirty();
            for (const auto& kv : pending.taskGens)
                OutboxPut(L"task", kv.first, kv.second, L"upsert");
            for (const auto& kv : pending.noteMetaGens)
                OutboxPut(L"note_meta", kv.first, kv.second, L"upsert");
            for (const auto& kv : pending.noteTextGens)
                OutboxPut(L"note_text", kv.first, kv.second, L"upsert");
            for (const auto& kv : pending.folderGens)
                OutboxPut(L"folder", kv.first, kv.second, L"upsert");
            for (const auto& kv : pending.canvasGens)
                OutboxPut(L"canvas", kv.first, kv.second, L"upsert");
        }

        {
            Stmt st;
            if (!st.Prepare(L"INSERT OR REPLACE INTO sync_state(key,value) VALUES(?1,?2)"))
                return false;
            BindText(st.get(), 1, L"server.base_rev");
            BindText(st.get(), 2, rev);
            if (sqlite3_step(st.get()) != SQLITE_DONE) {
                SetErrorDb(L"upsert server.base_rev");
                return false;
            }
        }
        if (!tx.Commit()) return false;

        g_taskShadow = std::move(taskShadow);
        g_noteShadow = std::move(noteShadow);
        g_textShadow = std::move(textShadow);
        g_folderShadow = std::move(folderShadow);
        g_canvasShadow = std::move(canvasShadow);
        return true;
    }

    bool SaveCanvases(const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& deletedCanvases)
    {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready) return false;

        std::map<std::wstring, CanvasRow> rows;
        for (const auto& c : canvases) {
            if (c.id.empty()) continue;
            rows[c.id] = MakeCanvasRow(c);
        }
        for (const auto& t : deletedCanvases) {
            if (t.id.empty()) continue;
            if (rows.count(t.id)) continue;
            rows[t.id] = MakeDeletedCanvasRow(t);
        }
        if (rows.empty() && !g_canvasShadow.empty()) {
            SetError(L"save canvases: empty snapshot with non-empty database rejected");
            return false;
        }

        std::map<std::wstring, std::wstring> shadow = g_canvasShadow;
        Transaction tx;
        if (!tx.Ok()) return false;
        if (!SyncRows<CanvasRow>("canvases",
            L"INSERT INTO canvases"
            L"(id,title,data,updated_at,deleted,rev) "
            L"VALUES(?1,?2,?3,?4,?5,?6) "
            L"ON CONFLICT(id) DO UPDATE SET title=excluded.title, "
            L"data=excluded.data, updated_at=excluded.updated_at, "
            L"deleted=excluded.deleted, rev=excluded.rev",
            rows, shadow, &UpsertCanvasRow, g_rowRev))
        {
            return false;
        }
        // Outbox-пометки холстов — в той же транзакции с данными.
        if (ServerSync::HasDirty()) {
            const ServerSync::DirtySnapshot pending = ServerSync::SnapshotDirty();
            for (const auto& kv : pending.canvasGens) {
                OutboxPut(L"canvas", kv.first, kv.second, L"upsert");
            }
        }
        if (!tx.Commit()) return false;
        g_canvasShadow = std::move(shadow);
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
    // Активность заметок («Обзор»): локальная таблица, без sync/outbox
    // =============================================================
    namespace {
        constexpr int kNoteActivityLimit = 25;

        // Общий SELECT: только живые заметки (notes.deleted=0).
        const wchar_t* kActivitySelect =
            L"SELECT a.note_id, a.last_opened_at, a.view_count, "
            L"a.scroll_pos, a.scroll_max FROM note_activity a "
            L"JOIN notes n ON n.id = a.note_id AND n.deleted = 0 ";

        void ReadActivityRow(sqlite3_stmt* st, NoteActivityInfo& out) {
            out.noteId = ColumnW(st, 0);
            out.openedAt = ColumnLL(st, 1);
            out.viewCount = (int)ColumnLL(st, 2);
            out.scrollPos = (int)ColumnLL(st, 3);
            out.scrollMax = (int)ColumnLL(st, 4);
        }

        int ClampActivityLimit(int limit) {
            if (limit <= 0) return 0;
            return limit > kNoteActivityLimit ? kNoteActivityLimit : limit;
        }

        bool ReadActivityList(const std::wstring& sql, int limit,
            std::vector<NoteActivityInfo>& out)
        {
            out.clear();
            Stmt st;
            if (!st.Prepare(sql.c_str())) return false;
            sqlite3_bind_int(st.get(), 1, limit);
            int rc;
            while ((rc = sqlite3_step(st.get())) == SQLITE_ROW) {
                NoteActivityInfo r;
                ReadActivityRow(st.get(), r);
                out.push_back(std::move(r));
            }
            return rc == SQLITE_DONE;
        }
    }

    bool NoteActivity_RecordOpen(const std::wstring& noteId, long long nowMs) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || noteId.empty()) return false;
        Stmt st;
        if (!st.Prepare(L"INSERT INTO note_activity"
            L"(note_id,last_opened_at,view_count,scroll_pos,scroll_max) "
            L"VALUES(?1,?2,1,0,0) "
            L"ON CONFLICT(note_id) DO UPDATE SET "
            L"last_opened_at = excluded.last_opened_at, "
            L"view_count = note_activity.view_count + 1"))
            return false;
        BindText(st.get(), 1, noteId);
        sqlite3_bind_int64(st.get(), 2, (sqlite3_int64)nowMs);
        if (sqlite3_step(st.get()) != SQLITE_DONE) {
            SetErrorDb(L"note_activity record open");
            return false;
        }
        return true;
    }

    bool NoteActivity_UpdateScroll(const std::wstring& noteId, int pos, int maxPos) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        if (!g_ready || noteId.empty()) return false;
        const int scrollPos = pos > 0 ? pos : 0;
        const int scrollMax = maxPos > 0 ? maxPos : 0;
        Stmt st;
        if (!st.Prepare(L"INSERT INTO note_activity"
            L"(note_id,last_opened_at,view_count,scroll_pos,scroll_max) "
            L"VALUES(?1,0,0,?2,?3) "
            L"ON CONFLICT(note_id) DO UPDATE SET "
            L"scroll_pos = excluded.scroll_pos, "
            L"scroll_max = excluded.scroll_max"))
            return false;
        BindText(st.get(), 1, noteId);
        sqlite3_bind_int(st.get(), 2, scrollPos);
        sqlite3_bind_int(st.get(), 3, scrollMax);
        if (sqlite3_step(st.get()) != SQLITE_DONE) {
            SetErrorDb(L"note_activity update scroll");
            return false;
        }
        return true;
    }

    bool NoteActivity_Get(const std::wstring& noteId, NoteActivityInfo& out) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        out = NoteActivityInfo{};
        if (!g_ready || noteId.empty()) return false;
        const std::wstring sql = std::wstring(kActivitySelect) +
            L"WHERE a.note_id = ?1";
        Stmt st;
        if (!st.Prepare(sql.c_str())) return false;
        BindText(st.get(), 1, noteId);
        if (sqlite3_step(st.get()) != SQLITE_ROW) return false;
        ReadActivityRow(st.get(), out);
        return true;
    }

    bool NoteActivity_Last(NoteActivityInfo& out) {
        std::vector<NoteActivityInfo> rows;
        if (!NoteActivity_History(1, rows) || rows.empty()) {
            out = NoteActivityInfo{};
            return false;
        }
        out = rows.front();
        return true;
    }

    bool NoteActivity_History(int limit, std::vector<NoteActivityInfo>& out) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        out.clear();
        if (!g_ready) return false;
        const int lim = ClampActivityLimit(limit);
        if (lim <= 0) return false;
        const std::wstring sql = std::wstring(kActivitySelect) +
            L"WHERE a.last_opened_at > 0 "
            L"ORDER BY a.last_opened_at DESC LIMIT ?1";
        return ReadActivityList(sql, lim, out);
    }

    bool NoteActivity_Frequent(int limit, std::vector<NoteActivityInfo>& out) {
        std::lock_guard<std::recursive_mutex> lk(g_mutex);
        out.clear();
        if (!g_ready) return false;
        const int lim = ClampActivityLimit(limit);
        if (lim <= 0) return false;
        const std::wstring sql = std::wstring(kActivitySelect) +
            L"WHERE a.view_count > 0 "
            L"ORDER BY a.view_count DESC, a.last_opened_at DESC LIMIT ?1";
        return ReadActivityList(sql, lim, out);
    }

} // namespace SqlStore
