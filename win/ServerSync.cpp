// ServerSync.cpp — движок синхронизации с собственным сервером Taskas.
//
// Цикл (см. ServerSync.h):
//   1. Pull: POST /api/sync.php {"base_rev":N,"changes":{}} — цикл по
//      has_more, пока не дочитаем окно ревизий (500 за раз). Если сервер
//      говорит reset_required (наша base_rev впереди head — БД восстановили)
//      начинаем заново с base_rev = 0.
//   2. Главный поток применяет дельты по LWW (updated_at против modified).
//   3. Push: отправляем накопленные dirty-сущности полными объектами,
//      дочитываем ответ циклом has_more и применяем конфликты:
//        * сервер вернул полную версию элемента — отдаём её в outcome;
//        * только server_newer/server_updated_at — просим полную сверку
//          (needsFullRepull), т.к. версия может быть старше нашей base_rev.
//      Если сервер ответил reset_required (base_rev позади prune_before или
//      впереди head — БД восстановили), push НЕ применяется: изменения не
//      считаются отправленными (dirty/outbox сохраняются), а Push сам делает
//      полный pull с base_rev=0 и повторяет push один раз.
//
// Форматы: клиент "YYYY_MM_DD_HH_MM_SS[_mmm]" (локальное), сервер
// "YYYY-MM-DD HH:MM:SS.mmm" (UTC). Сравнение — по строкам (лексикографически
// корректно для обоих форматов), но только внутри одного формата.
#define NOMINMAX
#include "ServerSync.h"
#include "Lang.h"
#include "AppSettings.h"
#include "SqlStore.h"
#include "UtfConv.h"

#include <nlohmann/json.hpp>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cwchar>
#include <map>
#include <set>
#include <string>
#include <vector>

using json = nlohmann::json;

namespace ServerSync {

// Контракт идентификатора сущности на сервере: [A-Za-z0-9_-]{1,64}.
// Определён вне анонимного namespace, чтобы клиентский IPC-валидатор
// пользовался тем же правилом, а не своей копией.
bool IsValidEntityId(const std::wstring& id) {
    if (id.empty() || id.size() > 64) return false;
    for (wchar_t c : id) {
        bool ok = (c >= L'a' && c <= L'z') || (c >= L'A' && c <= L'Z') ||
                  (c >= L'0' && c <= L'9') || c == L'_' || c == L'-';
        if (!ok) return false;
    }
    return true;
}

namespace {

// =============================================================
// Мелкие утилиты
// =============================================================

std::wstring TrimWs(const std::wstring& s) {
    size_t b = s.find_first_not_of(L" \t\r\n");
    if (b == std::wstring::npos) return L"";
    size_t e = s.find_last_not_of(L" \t\r\n");
    return s.substr(b, e - b + 1);
}

// Число из строки: "" / "0" → 0; мусор → false.
bool ParseRevLong(const std::wstring& s, long long& out) {
    out = 0;
    if (s.empty()) return true;
    for (wchar_t c : s) {
        if (c < L'0' || c > L'9') return false;
    }
    try {
        out = (long long)std::stoull(s);
        return true;
    }
    catch (...) {
        return false;
    }
}

// =============================================================
// Время: клиент (локальное) <-> сервер (UTC)
// =============================================================

bool IsTimeFieldsValid(int Y, int M, int D, int h, int m, int s) {
    if (Y < 2000 || Y > 2100) return false;
    if (M < 1 || M > 12) return false;
    if (D < 1 || D > 31) return false;
    if (h > 23 || m > 59 || s > 59) return false;
    SYSTEMTIME t{};
    t.wYear = (WORD)Y; t.wMonth = (WORD)M; t.wDay = (WORD)D;
    t.wHour = (WORD)h; t.wMinute = (WORD)m; t.wSecond = (WORD)s;
    FILETIME ft{};
    return SystemTimeToFileTime(&t, &ft) != FALSE;
}

// "YYYY_MM_DD_HH_MM_SS[_mmm]" → SYSTEMTIME (как локальное время).
bool ParseClientTime(const std::wstring& s, SYSTEMTIME& out) {
    int Y = 0, M = 0, D = 0, h = 0, m = 0, sec = 0, ms = 0;
    int n = swscanf_s(s.c_str(), L"%d_%d_%d_%d_%d_%d_%d",
        &Y, &M, &D, &h, &m, &sec, &ms);
    if (n < 6) return false;
    if (!IsTimeFieldsValid(Y, M, D, h, m, sec)) return false;
    if (ms < 0 || ms > 999) ms = 0;
    out = {};
    out.wYear = (WORD)Y;
    out.wMonth = (WORD)M;
    out.wDay = (WORD)D;
    out.wHour = (WORD)h;
    out.wMinute = (WORD)m;
    out.wSecond = (WORD)sec;
    out.wMilliseconds = (WORD)(n >= 7 ? ms : 0);
    return true;
}

// "YYYY-MM-DD HH:MM:SS[.mmm]" (допускаем и 'T') → SYSTEMTIME (UTC).
bool ParseServerTime(const std::wstring& s, SYSTEMTIME& out) {
    int Y = 0, M = 0, D = 0, h = 0, m = 0, sec = 0, ms = 0;
    int n = swscanf_s(s.c_str(), L"%d-%d-%dT%d:%d:%d.%d",
        &Y, &M, &D, &h, &m, &sec, &ms);
    if (n < 6) {
        n = swscanf_s(s.c_str(), L"%d-%d-%d %d:%d:%d.%d",
            &Y, &M, &D, &h, &m, &sec, &ms);
    }
    if (n < 6) return false;
    if (!IsTimeFieldsValid(Y, M, D, h, m, sec)) return false;
    if (ms < 0 || ms > 999) ms = 0;
    out = {};
    out.wYear = (WORD)Y;
    out.wMonth = (WORD)M;
    out.wDay = (WORD)D;
    out.wHour = (WORD)h;
    out.wMinute = (WORD)m;
    out.wSecond = (WORD)sec;
    out.wMilliseconds = (WORD)(n >= 7 ? ms : 0);
    return true;
}

std::wstring FormatServerTime(const SYSTEMTIME& t) {
    wchar_t buf[40];
    swprintf_s(buf, L"%04d-%02d-%02d %02d:%02d:%02d.%03d",
        t.wYear, t.wMonth, t.wDay,
        t.wHour, t.wMinute, t.wSecond, t.wMilliseconds);
    return buf;
}

std::wstring FormatClientTime(const SYSTEMTIME& t) {
    wchar_t buf[40];
    swprintf_s(buf, L"%04d_%02d_%02d_%02d_%02d_%02d_%03d",
        t.wYear, t.wMonth, t.wDay,
        t.wHour, t.wMinute, t.wSecond, t.wMilliseconds);
    return buf;
}

// =============================================================
// JSON-хелперы (терпимые к number/string)
// =============================================================

std::wstring JsonToW(const json& v) {
    if (v.is_string()) return U82W(v.get<std::string>());
    if (v.is_number_integer()) return std::to_wstring(v.get<long long>());
    if (v.is_number_unsigned()) return std::to_wstring(v.get<unsigned long long>());
    if (v.is_boolean()) return v.get<bool>() ? L"1" : L"0";
    return L"";
}

std::wstring JsonStr(const json& o, const char* key,
    const std::wstring& def = L"")
{
    if (!o.is_object()) return def;
    const auto it = o.find(key);
    if (it == o.end() || it->is_null()) return def;
    return JsonToW(*it);
}

long long JsonInt(const json& o, const char* key, long long def) {
    if (!o.is_object()) return def;
    const auto it = o.find(key);
    if (it == o.end() || it->is_null()) return def;
    try {
        if (it->is_number_integer()) return it->get<long long>();
        if (it->is_number_unsigned()) return (long long)it->get<unsigned long long>();
        if (it->is_boolean()) return it->get<bool>() ? 1 : 0;
        if (it->is_string()) {
            const std::wstring w = U82W(it->get<std::string>());
            long long v = 0;
            if (ParseRevLong(w, v)) return v;
        }
    }
    catch (...) {}
    return def;
}

// Значение "rev" из ответа: число или строка цифр.
std::wstring JsonRevToW(const json& o) {
    if (!o.is_object()) return L"";
    const auto it = o.find("rev");
    if (it == o.end() || it->is_null()) return L"";
    return JsonToW(*it);
}

std::wstring JsonStrAny(const json& o, const char* k1, const char* k2,
    const std::wstring& def = L"")
{
    std::wstring v = JsonStr(o, k1, L"\x01");
    if (v != L"\x01") return v;
    return JsonStr(o, k2, def);
}

// =============================================================
// Состояние: dirty-наборы и base_rev (под одним мьютексом)
// =============================================================

std::mutex      g_mutex;
std::map<std::wstring, uint64_t> g_taskDirty;
std::map<std::wstring, uint64_t> g_noteDirty;
std::map<std::wstring, uint64_t> g_folderDirty;
std::map<std::wstring, uint64_t> g_canvasDirty;
// quick_search: одна локальная настройка (outbox: setting/quick_search).
bool            g_settingsDirty = false;
uint64_t        g_settingsGen = 0;
uint64_t        g_dirtyGen = 0;
std::wstring    g_baseRev;

// =============================================================
// Разбор одного ответа sync.php в накопитель дельт
// =============================================================

struct TextRow {
    std::wstring content;
    std::wstring ts;      // клиентский формат
};

struct Accumulator {
    std::map<std::wstring, Task>      tasks;      // живые (последняя версия)
    std::map<std::wstring, Tombstone> delTasks;   // удалённые
    std::map<std::wstring, Note>      noteMeta;   // метаданные заметок
    std::map<std::wstring, TextRow>   noteText;   // тексты заметок
    std::map<std::wstring, Tombstone> delNotes;
    std::map<std::wstring, NoteFolder> folders;   // папки заметок
    std::map<std::wstring, Tombstone> delFolders;
    std::map<std::wstring, Canvas>    canvases;   // холсты («Чертёж»)
    std::map<std::wstring, Tombstone> delCanvases;
    // quick_search (одна настройка, id="quick_search").
    bool                               hasQuickSearch = false;
    std::wstring                       quickSearch;
    std::wstring rev;
    bool resetSeen = false;
};

void ParseTaskJson(const json& item, Task& t) {
    t = Task{};
    t.id = JsonStr(item, "id");
    t.text = JsonStr(item, "text");

    long long state = JsonInt(item, "state", 1);
    if (state < 0) state = 0;
    if (state > 2) state = 2;
    t.state = (TaskState)state;

    t.wasRed = JsonInt(item, "was_red", JsonInt(item, "wasRed", 0)) != 0;
    const std::wstring dueDate = JsonStrAny(item, "due_date", "dueDate");
    if (!dueDate.empty() && ServerDueToClient(dueDate, t.due)) t.hasDue = true;

    long long pr = JsonInt(item, "priority", -1);
    if (pr < -1) pr = -1;
    if (pr > 4) pr = 4;
    t.priority = (TaskPriority)pr;

    t.extra1 = JsonStr(item, "extra1");
    t.extra2 = JsonStr(item, "extra2");
    t.extra3 = JsonStr(item, "extra3");
    t.extra4 = JsonStr(item, "extra4");
    t.extra5 = JsonStr(item, "extra5");
}

void ParseNoteMetaJson(const json& item, Note& n) {
    n = Note{};
    n.id = JsonStr(item, "id");
    n.title = JsonStr(item, "title");
    n.folderId = JsonStrAny(item, "folder_id", "folderId");
    if (!n.folderId.empty() && !NotesStore_IsValidFolderId(n.folderId)) {
        n.folderId.clear();
    }
}

void ParseNoteFolderJson(const json& item, NoteFolder& f,
    std::wstring& clientTs)
{
    f = NoteFolder{};
    f.id = JsonStr(item, "id");
    f.parentId = JsonStrAny(item, "parent_id", "parentId");
    f.name = JsonStr(item, "name");
    f.color = JsonStr(item, "color");
    clientTs.clear();
    const std::wstring upd = JsonStrAny(item, "updated_at", "updatedAt");
    if (!upd.empty()) ServerTimeToClient(upd, clientTs);
    f.modified = clientTs;
}

void ParseCanvasJson(const json& item, Canvas& c) {
    c = Canvas{};
    c.id = JsonStr(item, "id");
    c.title = JsonStr(item, "title");
    c.data = JsonStr(item, "data");
}

void ParseNoteTextJson(const json& item, std::wstring& noteId,
    std::wstring& content, std::wstring& clientTs)
{
    noteId = JsonStrAny(item, "note_id", "noteId");
    content = JsonStr(item, "content");
    clientTs.clear();
    const std::wstring upd = JsonStrAny(item, "updated_at", "updatedAt");
    if (!upd.empty()) ServerTimeToClient(upd, clientTs);
}

// Одна задача из changes.
void AccumulateTaskItem(const json& item, Accumulator& acc) {
    Task t;
    ParseTaskJson(item, t);
    if (t.id.empty()) return;
    const bool deleted = JsonInt(item, "deleted", 0) != 0;
    const std::wstring upd = JsonStrAny(item, "updated_at", "updatedAt");
    std::wstring clientTs;
    if (!upd.empty()) ServerTimeToClient(upd, clientTs);

    if (deleted) {
        acc.tasks.erase(t.id);
        acc.delTasks[t.id] = Tombstone{ t.id, clientTs };
        return;
    }
    t.modified = clientTs;
    acc.delTasks.erase(t.id);
    acc.tasks[t.id] = std::move(t);
}

void AccumulateNoteItem(const json& item, Accumulator& acc) {
    Note n;
    ParseNoteMetaJson(item, n);
    if (n.id.empty()) return;
    const bool deleted = JsonInt(item, "deleted", 0) != 0;
    const std::wstring upd = JsonStrAny(item, "updated_at", "updatedAt");
    std::wstring clientTs;
    if (!upd.empty()) ServerTimeToClient(upd, clientTs);

    if (deleted) {
        acc.noteMeta.erase(n.id);
        acc.delNotes[n.id] = Tombstone{ n.id, clientTs };
        return;
    }
    n.modified = clientTs;
    acc.delNotes.erase(n.id);
    acc.noteMeta[n.id] = std::move(n);
}

void AccumulateNoteTextItem(const json& item, Accumulator& acc) {
    std::wstring id, content, ts;
    ParseNoteTextJson(item, id, content, ts);
    if (id.empty()) return;
    acc.noteText[id] = TextRow{ content, ts };
}

void AccumulateNoteFolderItem(const json& item, Accumulator& acc) {
    NoteFolder f;
    std::wstring ts;
    ParseNoteFolderJson(item, f, ts);
    if (f.id.empty() || !NotesStore_IsValidFolderId(f.id)) return;
    if (!f.parentId.empty() && !NotesStore_IsValidFolderId(f.parentId)) {
        f.parentId.clear();
    }
    if (f.parentId == f.id) f.parentId.clear();
    const bool deleted = JsonInt(item, "deleted", 0) != 0;
    if (deleted) {
        acc.folders.erase(f.id);
        acc.delFolders[f.id] = Tombstone{ f.id, ts };
        return;
    }
    f.modified = ts.empty() ? f.id : ts;
    acc.delFolders.erase(f.id);
    acc.folders[f.id] = std::move(f);
}

void AccumulateCanvasItem(const json& item, Accumulator& acc) {
    Canvas c;
    ParseCanvasJson(item, c);
    if (c.id.empty()) return;
    const bool deleted = JsonInt(item, "deleted", 0) != 0;
    const std::wstring upd = JsonStrAny(item, "updated_at", "updatedAt");
    std::wstring clientTs;
    if (!upd.empty()) ServerTimeToClient(upd, clientTs);
    if (deleted) {
        acc.canvases.erase(c.id);
        acc.delCanvases[c.id] = Tombstone{ c.id, clientTs };
        return;
    }
    c.modified = clientTs;
    acc.delCanvases.erase(c.id);
    acc.canvases[c.id] = std::move(c);
}

// Разобрать ответ /api/sync.php. false — ошибка (error заполнен).
bool ParseSyncResponse(const std::string& body, Accumulator& acc,
    bool& hasMore, bool& resetRequired, std::wstring& error)
{
    hasMore = false;
    resetRequired = false;

    json j;
    try {
        j = json::parse(body);
    }
    catch (...) {
        error = Tr(L"lng_server_returned_invalid_json");
        return false;
    }
    if (!j.is_object()) {
        error = Tr(L"lng_server_returned_unexpected_response");
        return false;
    }

    // Ошибка прикладного уровня.
    const auto itErr = j.find("error");
    if (itErr != j.end() && itErr->is_object()) {
        const std::wstring code = JsonStr(*itErr, "code");
        const std::wstring msg = JsonStr(*itErr, "message");
        const std::wstring detail = msg.empty() ? code : msg;
        error = detail.empty()
            ? Tr(L"lng_server_returned_error")
            : Lang_Format(Tr(L"lng_server"), {{L"error", detail}});
        return false;
    }
    if (j.contains("ok") && j["ok"].is_boolean() && !j["ok"].get<bool>()) {
        const std::wstring msg = JsonStr(j, "message");
        error = msg.empty()
            ? Tr(L"lng_server_reported_error")
            : Lang_Format(Tr(L"lng_server"), {{L"error", msg}});
        return false;
    }

    acc.rev = JsonRevToW(j);
    if (j.contains("has_more") && j["has_more"].is_boolean()) {
        hasMore = j["has_more"].get<bool>();
    }
    if (j.contains("reset_required") && j["reset_required"].is_boolean()) {
        resetRequired = j["reset_required"].get<bool>();
    }
    if (resetRequired) acc.resetSeen = true;

    const auto itChanges = j.find("changes");
    if (itChanges == j.end() || !itChanges->is_object()) return true;

    const json& ch = *itChanges;
    auto section = [&](const char* name) -> const json* {
        const auto it = ch.find(name);
        if (it == ch.end() || !it->is_array()) return nullptr;
        return &(*it);
    };
    if (const json* arr = section("tasks")) {
        for (const auto& item : *arr)
            if (item.is_object()) AccumulateTaskItem(item, acc);
    }
    if (const json* arr = section("note_folders")) {
        for (const auto& item : *arr)
            if (item.is_object()) AccumulateNoteFolderItem(item, acc);
    }
    if (const json* arr = section("notes")) {
        for (const auto& item : *arr)
            if (item.is_object()) AccumulateNoteItem(item, acc);
    }
    if (const json* arr = section("note_texts")) {
        for (const auto& item : *arr)
            if (item.is_object()) AccumulateNoteTextItem(item, acc);
    }
    if (const json* arr = section("canvases")) {
        for (const auto& item : *arr)
            if (item.is_object()) AccumulateCanvasItem(item, acc);
    }
    // files на клиенте пока не синхронизируются — секцию игнорируем.
    if (const json* arr = section("settings")) {
        // quick_search: last-write-wins, цена не важна — берём последнее
        // значение (сервер возвращает не больше одной строки на id).
        for (const auto& item : *arr) {
            if (!item.is_object()) continue;
            if (JsonStr(item, "id") != L"quick_search") continue;
            acc.hasQuickSearch = true;
            acc.quickSearch = JsonStr(item, "value");
        }
    }
    return true;
}

// Материализовать накопитель в PullResult.
void BuildPullResult(Accumulator& acc, PullResult& out) {
    for (auto& kv : acc.tasks) out.tasks.push_back(std::move(kv.second));
    for (auto& kv : acc.delTasks) out.deletedTasks.push_back(std::move(kv.second));
    for (auto& kv : acc.delNotes) out.deletedNotes.push_back(std::move(kv.second));
    for (auto& kv : acc.folders) out.folders.push_back(std::move(kv.second));
    for (auto& kv : acc.delFolders) out.deletedFolders.push_back(std::move(kv.second));
    for (auto& kv : acc.canvases) out.canvases.push_back(std::move(kv.second));
    for (auto& kv : acc.delCanvases) out.deletedCanvases.push_back(std::move(kv.second));

    std::set<std::wstring> ids;
    for (const auto& kv : acc.noteMeta) ids.insert(kv.first);
    for (const auto& kv : acc.noteText) ids.insert(kv.first);

    for (const auto& id : ids) {
        if (acc.delNotes.count(id)) continue;
        ServerNoteDelta d;
        d.note.id = id;
        auto metaIt = acc.noteMeta.find(id);
        if (metaIt != acc.noteMeta.end()) {
            d.note.title = metaIt->second.title;
            d.note.folderId = metaIt->second.folderId;
            d.note.modified = metaIt->second.modified;
        }
        auto textIt = acc.noteText.find(id);
        if (textIt != acc.noteText.end()) {
            d.hasText = true;
            d.textModified = textIt->second.ts;
            d.note.text = textIt->second.content;
            if (d.textModified > d.note.modified) d.note.modified = d.textModified;
        }
        out.noteDeltas.push_back(d);
        out.notes.push_back(d.note);
    }
    out.hasQuickSearch = acc.hasQuickSearch;
    out.quickSearch = acc.quickSearch;
    out.rev = acc.rev;
    out.resetRequired = acc.resetSeen;
}

// =============================================================
// Push: сборка запроса
// =============================================================

std::wstring ClientTimeOrNow(const std::wstring& clientTs) {
    std::wstring server;
    if (!clientTs.empty() && ClientTimeToServer(clientTs, server)) return server;
    SYSTEMTIME now{};
    GetLocalTime(&now);
    now.wMilliseconds = 0;   // секунды точности достаточно
    SYSTEMTIME utc{};
    if (!TzSpecificLocalTimeToSystemTime(nullptr, &now, &utc)) utc = now;
    return FormatServerTime(utc);
}

json TaskToServerJson(const Task& t) {
    json o;
    o["id"] = W2U8(t.id);
    o["text"] = W2U8(t.text);
    o["state"] = (int)t.state;
    o["was_red"] = t.wasRed ? 1 : 0;
    o["has_due"] = t.hasDue ? 1 : 0;
    std::wstring due;
    if (t.hasDue && ClientDueToServer(t.due, due)) {
        o["due_date"] = W2U8(due);
    }
    else {
        o["due_date"] = nullptr;
    }
    o["priority"] = (int)t.priority;
    o["extra1"] = W2U8(t.extra1);
    o["extra2"] = W2U8(t.extra2);
    o["extra3"] = W2U8(t.extra3);
    o["extra4"] = W2U8(t.extra4);
    o["extra5"] = W2U8(t.extra5);
    o["updated_at"] = W2U8(ClientTimeOrNow(t.modified));
    o["deleted"] = 0;
    return o;
}

json DeletedTaskToServerJson(const Tombstone& t) {
    json o;
    o["id"] = W2U8(t.id);
    o["deleted"] = 1;
    o["updated_at"] = W2U8(ClientTimeOrNow(t.modified));
    return o;
}

json NoteToServerJson(const Note& n) {
    json o;
    o["id"] = W2U8(n.id);
    o["title"] = W2U8(n.title);
    o["folder_id"] = W2U8(n.folderId);
    o["updated_at"] = W2U8(ClientTimeOrNow(n.modified));
    o["deleted"] = 0;
    return o;
}

json NoteFolderToServerJson(const NoteFolder& f) {
    json o;
    o["id"] = W2U8(f.id);
    o["parent_id"] = W2U8(f.parentId);
    o["name"] = W2U8(f.name);
    o["color"] = W2U8(f.color);
    o["updated_at"] = W2U8(ClientTimeOrNow(f.modified));
    o["deleted"] = 0;
    return o;
}

json DeletedNoteFolderToServerJson(const Tombstone& t) {
    json o;
    o["id"] = W2U8(t.id);
    o["deleted"] = 1;
    o["updated_at"] = W2U8(ClientTimeOrNow(t.modified));
    return o;
}

json CanvasToServerJson(const Canvas& c) {
    json o;
    o["id"] = W2U8(c.id);
    o["title"] = W2U8(c.title);
    o["data"] = W2U8(c.data);
    o["updated_at"] = W2U8(ClientTimeOrNow(c.modified));
    o["deleted"] = 0;
    return o;
}

json DeletedCanvasToServerJson(const Tombstone& t) {
    json o;
    o["id"] = W2U8(t.id);
    o["deleted"] = 1;
    o["updated_at"] = W2U8(ClientTimeOrNow(t.modified));
    return o;
}

json NoteTextToServerJson(const Note& n) {
    json o;
    o["note_id"] = W2U8(n.id);
    o["content"] = W2U8(n.text);
    o["updated_at"] = W2U8(ClientTimeOrNow(n.modified));
    return o;
}

json DeletedNoteToServerJson(const Tombstone& t) {
    json o;
    o["id"] = W2U8(t.id);
    o["deleted"] = 1;
    o["updated_at"] = W2U8(ClientTimeOrNow(t.modified));
    return o;
}

// =============================================================
// Push: разбор конфликтов
// =============================================================

std::wstring ConflictClientTs(const json& item) {
    std::wstring raw = JsonStr(item, "server_updated_at");
    if (raw.empty()) raw = JsonStr(item, "updated_at");
    std::wstring client;
    if (!raw.empty() && ServerTimeToClient(raw, client)) return client;
    return L"";
}

void CollectConflicts(const std::string& body, PushOutcome& out) {
    json j;
    try { j = json::parse(body); }
    catch (...) { return; }
    if (!j.is_object()) return;
    const auto it = j.find("conflicts");
    if (it == j.end() || !it->is_array()) return;

    for (const auto& item : *it) {
        if (!item.is_object()) continue;
        ServerConflictInfo ci;
        ci.entity = JsonStr(item, "entity");
        ci.id = JsonStr(item, "id");
        ci.reason = JsonStr(item, "reason");
        ci.serverUpdatedAt = ConflictClientTs(item);

        // Сервер Taskas версию элемента не присылает, но если вдруг пришлёт
        // (полем task/note/content) — разберём.
        if (ci.entity == L"tasks") {
            const json* src = nullptr;
            if (item.contains("task") && item["task"].is_object()) src = &item["task"];
            else if (item.contains("text") || item.contains("state")) src = &item;
            if (src) {
                Task t;
                ParseTaskJson(*src, t);
                if (!t.id.empty()) {
                    if (!ci.serverUpdatedAt.empty()) t.modified = ci.serverUpdatedAt;
                    ci.hasTask = true;
                    if (JsonInt(*src, "deleted", 0) != 0) {
                        out.deletedTasks.push_back(Tombstone{ t.id, t.modified });
                    }
                    else {
                        ci.task = t;
                        out.tasks.push_back(std::move(t));
                    }
                }
            }
        }
        else if (ci.entity == L"notes") {
            const json* src = nullptr;
            if (item.contains("note") && item["note"].is_object()) src = &item["note"];
            else if (item.contains("title")) src = &item;
            if (src) {
                Note n;
                ParseNoteMetaJson(*src, n);
                if (!n.id.empty()) {
                    n.modified = ci.serverUpdatedAt;
                    ci.hasNote = true;
                    if (JsonInt(*src, "deleted", 0) != 0) {
                        out.deletedNotes.push_back(Tombstone{ n.id, n.modified });
                    }
                    else {
                        ci.note = n;
                        out.noteDeltas.push_back(ServerNoteDelta{ n, false, L"" });
                    }
                }
            }
        }
        else if (ci.entity == L"note_texts") {
            const json* src = nullptr;
            if (item.contains("note") && item["note"].is_object()) src = &item["note"];
            else if (item.contains("content")) src = &item;
            if (src) {
                Note n;
                n.id = JsonStr(*src, "note_id");
                if (n.id.empty()) n.id = ci.id;
                n.text = JsonStr(*src, "content");
                n.modified = ci.serverUpdatedAt;
                if (!n.id.empty()) {
                    ci.hasNote = true;
                    ci.note = n;
                    out.noteDeltas.push_back(ServerNoteDelta{ n, true,
                        ci.serverUpdatedAt });
                }
            }
        }

        if (ci.reason == L"server_newer" && !ci.hasTask && !ci.hasNote) {
            out.needsFullRepull = true;
        }
        out.conflicts.push_back(std::move(ci));
    }
}

} // namespace

// =============================================================
// Публичный API
// =============================================================

taskas_server::Config MakeConfig() {
    taskas_server::Config cfg;
    cfg.baseUrl = TrimWs(g_serverUrl);
    cfg.login = g_serverLogin;
    cfg.password = g_serverPassword;
    return cfg;
}

bool IsConfigured() {
    return !TrimWs(g_serverUrl).empty() &&
        !g_serverLogin.empty() &&
        !g_serverPassword.empty();
}

void SetBaseRev(const std::wstring& rev) {
    std::lock_guard<std::mutex> lk(g_mutex);
    g_baseRev = rev;
}

std::wstring GetBaseRev() {
    std::lock_guard<std::mutex> lk(g_mutex);
    return g_baseRev;
}

// ---- Dirty-наборы ----

void MarkTaskDirty(const std::wstring& id) {
    if (id.empty()) return;
    unsigned long long gen = 0;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        gen = g_taskDirty[id] = ++g_dirtyGen;
    }
    if (SqlStore::IsReady()) SqlStore::OutboxPut(L"task", id, gen, L"upsert");
}

void MarkNoteDirty(const std::wstring& id) {
    if (id.empty()) return;
    unsigned long long gen = 0;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        gen = g_noteDirty[id] = ++g_dirtyGen;
    }
    if (SqlStore::IsReady()) SqlStore::OutboxPut(L"note", id, gen, L"upsert");
}

void MarkFolderDirty(const std::wstring& id) {
    if (id.empty()) return;
    unsigned long long gen = 0;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        gen = g_folderDirty[id] = ++g_dirtyGen;
    }
    if (SqlStore::IsReady()) SqlStore::OutboxPut(L"folder", id, gen, L"upsert");
}

void MarkCanvasDirty(const std::wstring& id) {
    if (id.empty()) return;
    unsigned long long gen = 0;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        gen = g_canvasDirty[id] = ++g_dirtyGen;
    }
    if (SqlStore::IsReady()) SqlStore::OutboxPut(L"canvas", id, gen, L"upsert");
}

void MarkSettingsDirty() {
    unsigned long long gen = 0;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        gen = g_settingsGen = ++g_dirtyGen;
        g_settingsDirty = true;
    }
    if (SqlStore::IsReady())
        SqlStore::OutboxPut(L"setting", L"quick_search", gen, L"upsert");
}

void UnmarkSettingsDirty() {
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        g_settingsDirty = false;
    }
    if (SqlStore::IsReady())
        SqlStore::OutboxDelete(L"setting", L"quick_search");
}

bool IsSettingsDirty() {
    std::lock_guard<std::mutex> lk(g_mutex);
    return g_settingsDirty;
}

// Пометить всё локальное (первый синк в режиме Server).
// Настройки (quick_search) СОЗНАТЕЛЬНО не помечаются: новый ПК должен сначала
// забрать серверное значение pull'ом, иначе пустая локальная строка затрёт его
// через last-write-wins push.
void MarkAllDirty() {
    std::vector<std::pair<std::wstring, unsigned long long>> tasks;
    std::vector<std::pair<std::wstring, unsigned long long>> notes;
    std::vector<std::pair<std::wstring, unsigned long long>> folders;
    std::vector<std::pair<std::wstring, unsigned long long>> canvases;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        for (const auto& t : g_tasks) {
            if (t.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_taskDirty[t.id] = gen;
            tasks.emplace_back(t.id, gen);
        }
        for (const auto& t : g_deletedTasks) {
            if (t.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_taskDirty[t.id] = gen;
            tasks.emplace_back(t.id, gen);
        }
        for (const auto& n : g_notes) {
            if (n.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_noteDirty[n.id] = gen;
            notes.emplace_back(n.id, gen);
        }
        for (const auto& t : g_deletedNotes) {
            if (t.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_noteDirty[t.id] = gen;
            notes.emplace_back(t.id, gen);
        }
        for (const auto& f : g_noteFolders) {
            if (f.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_folderDirty[f.id] = gen;
            folders.emplace_back(f.id, gen);
        }
        for (const auto& t : g_deletedNoteFolders) {
            if (t.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_folderDirty[t.id] = gen;
            folders.emplace_back(t.id, gen);
        }
        for (const auto& c : g_canvases) {
            if (c.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_canvasDirty[c.id] = gen;
            canvases.emplace_back(c.id, gen);
        }
        for (const auto& t : g_deletedCanvases) {
            if (t.id.empty()) continue;
            const auto gen = ++g_dirtyGen;
            g_canvasDirty[t.id] = gen;
            canvases.emplace_back(t.id, gen);
        }
    }
    if (SqlStore::IsReady()) {
        for (const auto& kv : tasks)
            SqlStore::OutboxPut(L"task", kv.first, kv.second, L"upsert");
        for (const auto& kv : notes)
            SqlStore::OutboxPut(L"note", kv.first, kv.second, L"upsert");
        for (const auto& kv : folders)
            SqlStore::OutboxPut(L"folder", kv.first, kv.second, L"upsert");
        for (const auto& kv : canvases)
            SqlStore::OutboxPut(L"canvas", kv.first, kv.second, L"upsert");
    }
}

void UnmarkTaskDirty(const std::wstring& id) {
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        g_taskDirty.erase(id);
    }
    if (SqlStore::IsReady()) SqlStore::OutboxDelete(L"task", id);
}

void UnmarkNoteDirty(const std::wstring& id) {
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        g_noteDirty.erase(id);
    }
    if (SqlStore::IsReady()) SqlStore::OutboxDelete(L"note", id);
}

void UnmarkFolderDirty(const std::wstring& id) {
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        g_folderDirty.erase(id);
    }
    if (SqlStore::IsReady()) SqlStore::OutboxDelete(L"folder", id);
}

void UnmarkCanvasDirty(const std::wstring& id) {
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        g_canvasDirty.erase(id);
    }
    if (SqlStore::IsReady()) SqlStore::OutboxDelete(L"canvas", id);
}

bool HasDirty() {
    std::lock_guard<std::mutex> lk(g_mutex);
    return !g_taskDirty.empty() || !g_noteDirty.empty() ||
        !g_folderDirty.empty() || !g_canvasDirty.empty() || g_settingsDirty;
}

DirtySnapshot SnapshotDirty() {
    std::lock_guard<std::mutex> lk(g_mutex);
    DirtySnapshot s;
    s.ids.taskIds.reserve(g_taskDirty.size());
    s.taskGens.reserve(g_taskDirty.size());
    for (const auto& kv : g_taskDirty) {
        s.ids.taskIds.push_back(kv.first);
        s.taskGens.emplace_back(kv.first, kv.second);
    }
    s.ids.noteIds.reserve(g_noteDirty.size());
    s.noteGens.reserve(g_noteDirty.size());
    for (const auto& kv : g_noteDirty) {
        s.ids.noteIds.push_back(kv.first);
        s.noteGens.emplace_back(kv.first, kv.second);
    }
    s.ids.folderIds.reserve(g_folderDirty.size());
    s.folderGens.reserve(g_folderDirty.size());
    for (const auto& kv : g_folderDirty) {
        s.ids.folderIds.push_back(kv.first);
        s.folderGens.emplace_back(kv.first, kv.second);
    }
    s.ids.canvasIds.reserve(g_canvasDirty.size());
    s.canvasGens.reserve(g_canvasDirty.size());
    for (const auto& kv : g_canvasDirty) {
        s.ids.canvasIds.push_back(kv.first);
        s.canvasGens.emplace_back(kv.first, kv.second);
    }
    s.ids.settings = g_settingsDirty;
    s.settingsGen = g_settingsGen;
    return s;
}

void CommitDirty(const DirtySnapshot& snapshot) {
    std::vector<std::pair<std::wstring, uint64_t>> doneTasks;
    std::vector<std::pair<std::wstring, uint64_t>> doneNotes;
    std::vector<std::pair<std::wstring, uint64_t>> doneFolders;
    std::vector<std::pair<std::wstring, uint64_t>> doneCanvases;
    bool commitSettings = false;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        for (const auto& kv : snapshot.taskGens) {
            auto it = g_taskDirty.find(kv.first);
            if (it != g_taskDirty.end() && it->second == kv.second) {
                g_taskDirty.erase(it);   // за время push не пометили заново
                doneTasks.push_back(kv);
            }
        }
        for (const auto& kv : snapshot.noteGens) {
            auto it = g_noteDirty.find(kv.first);
            if (it != g_noteDirty.end() && it->second == kv.second) {
                g_noteDirty.erase(it);
                doneNotes.push_back(kv);
            }
        }
        for (const auto& kv : snapshot.folderGens) {
            auto it = g_folderDirty.find(kv.first);
            if (it != g_folderDirty.end() && it->second == kv.second) {
                g_folderDirty.erase(it);
                doneFolders.push_back(kv);
            }
        }
        for (const auto& kv : snapshot.canvasGens) {
            auto it = g_canvasDirty.find(kv.first);
            if (it != g_canvasDirty.end() && it->second == kv.second) {
                g_canvasDirty.erase(it);
                doneCanvases.push_back(kv);
            }
        }
        // quick_search: снимаем только если за время push не пометили заново.
        if (snapshot.ids.settings && g_settingsDirty &&
            g_settingsGen == snapshot.settingsGen) {
            g_settingsDirty = false;
            commitSettings = true;
        }
    }
    // Outbox чистим только для тех id, чьё поколение не изменилось:
    // изменённые во время push остаются и уйдут следующим циклом.
    if (SqlStore::IsReady()) {
        for (const auto& kv : doneTasks) {
            SqlStore::OutboxDeleteIfGeneration(L"task", kv.first, kv.second);
        }
        for (const auto& kv : doneNotes) {
            SqlStore::OutboxDeleteIfGeneration(L"note", kv.first, kv.second);
        }
        for (const auto& kv : doneFolders) {
            SqlStore::OutboxDeleteIfGeneration(L"folder", kv.first, kv.second);
        }
        for (const auto& kv : doneCanvases) {
            SqlStore::OutboxDeleteIfGeneration(L"canvas", kv.first, kv.second);
        }
        if (commitSettings) {
            SqlStore::OutboxDeleteIfGeneration(L"setting", L"quick_search",
                snapshot.settingsGen);
        }
    }
}

// Восстановление состояния синхронизации из SQLite после запуска:
// base_rev из sync_state, dirty-наборы — из outbox. Благодаря этому первый
// синк процесса отправляет только изменения, а не всё локальное состояние.
void RestoreFromStore() {
    std::wstring rev;
    if (SqlStore::SyncStateGet(L"server.base_rev", rev) && !rev.empty()) {
        SetBaseRev(rev);
    }
    std::vector<SqlOutboxRow> rows;
    if (!SqlStore::OutboxLoad(rows)) return;

    std::lock_guard<std::mutex> lk(g_mutex);
    g_taskDirty.clear();
    g_noteDirty.clear();
    g_folderDirty.clear();
    g_canvasDirty.clear();
    g_settingsDirty = false;
    g_settingsGen = 0;
    g_dirtyGen = 0;
    for (const auto& r : rows) {
        if (r.id.empty()) continue;
        if (r.entity == L"task") {
            g_taskDirty[r.id] = r.generation;
        }
        else if (r.entity == L"note") {
            g_noteDirty[r.id] = r.generation;
        }
        else if (r.entity == L"folder") {
            g_folderDirty[r.id] = r.generation;
        }
        else if (r.entity == L"canvas") {
            g_canvasDirty[r.id] = r.generation;
        }
        else if (r.entity == L"setting" && r.id == L"quick_search") {
            g_settingsDirty = true;
            g_settingsGen = r.generation;
        }
        else {
            continue;
        }
        if (r.generation > g_dirtyGen) g_dirtyGen = r.generation;
    }
    OutputDebugStringW((L"[ServerSync] outbox restored: tasks=" +
        std::to_wstring((int)g_taskDirty.size()) + L", notes=" +
        std::to_wstring((int)g_noteDirty.size()) + L", folders=" +
        std::to_wstring((int)g_folderDirty.size()) + L", canvases=" +
        std::to_wstring((int)g_canvasDirty.size()) + L", settings=" +
        std::to_wstring(g_settingsDirty ? 1 : 0) + L"\n").c_str());
}

// ---- Конверсия времени/дат ----

bool ClientTimeToServer(const std::wstring& clientTs, std::wstring& outServerUtc) {
    outServerUtc.clear();
    SYSTEMTIME local{};
    if (!ParseClientTime(clientTs, local)) return false;
    SYSTEMTIME utc{};
    if (!TzSpecificLocalTimeToSystemTime(nullptr, &local, &utc)) {
        // Неоднозначное/несуществующее локальное время (переход DST) —
        // отправляем как UTC, чтобы изменение не потерялось.
        utc = local;
    }
    outServerUtc = FormatServerTime(utc);
    return true;
}

bool ServerTimeToClient(const std::wstring& serverUtc, std::wstring& outClientLocal) {
    outClientLocal.clear();
    SYSTEMTIME utc{};
    if (!ParseServerTime(serverUtc, utc)) return false;
    SYSTEMTIME local{};
    if (!SystemTimeToTzSpecificLocalTime(nullptr, &utc, &local)) {
        local = utc;
    }
    outClientLocal = FormatClientTime(local);
    return true;
}

bool ClientDueToServer(const SYSTEMTIME& due, std::wstring& outDate) {
    outDate.clear();
    SYSTEMTIME t{};
    t.wYear = due.wYear;
    t.wMonth = due.wMonth;
    t.wDay = due.wDay;
    FILETIME ft{};
    if (t.wYear < 2000 || t.wYear > 2100) return false;
    if (!SystemTimeToFileTime(&t, &ft)) return false;
    wchar_t buf[16];
    swprintf_s(buf, L"%04d-%02d-%02d", t.wYear, t.wMonth, t.wDay);
    outDate = buf;
    return true;
}

bool ServerDueToClient(const std::wstring& date, SYSTEMTIME& outDue) {
    int Y = 0, M = 0, D = 0;
    if (swscanf_s(date.c_str(), L"%d-%d-%d", &Y, &M, &D) < 3) return false;
    if (Y < 2000 || Y > 2100 || M < 1 || M > 12 || D < 1 || D > 31) return false;
    SYSTEMTIME t{};
    t.wYear = (WORD)Y;
    t.wMonth = (WORD)M;
    t.wDay = (WORD)D;
    FILETIME ft{};
    if (!SystemTimeToFileTime(&t, &ft)) return false;
    outDue = t;
    return true;
}

// ---- Pull ----

bool PullFrom(const taskas_server::Config& cfg, const std::wstring& baseRev,
    PullResult& out)
{
    out = PullResult{};

    long long baseInt = 0;
    if (!ParseRevLong(TrimWs(baseRev), baseInt)) baseInt = 0;

    Accumulator acc;
    bool restarted = false;
    const int kMaxPages = 10000;

    for (int page = 0; page < kMaxPages; ++page) {
        json req;
        req["base_rev"] = baseInt;
        req["changes"] = json::object();

        std::string body;
        std::wstring err;
        if (!taskas_server::Sync(cfg, req.dump(), body, err)) {
            out.error = err.empty() ? Tr(L"lng_network_error_sync") : err;
            return false;
        }

        bool hasMore = false;
        bool reset = false;
        if (!ParseSyncResponse(body, acc, hasMore, reset, out.error)) return false;

        long long revInt = 0;
        if (!ParseRevLong(TrimWs(acc.rev), revInt)) revInt = baseInt;

        if (reset && !restarted) {
            // Наша ревизия впереди серверной (БД восстановили) — полная сверка.
            restarted = true;
            acc = Accumulator{};
            acc.resetSeen = true;
            baseInt = 0;
            continue;
        }

        if (hasMore) {
            if (revInt <= baseInt) {
                out.error = Tr(L"lng_server_returned_invalid_revision_window");
                return false;
            }
            baseInt = revInt;
            continue;
        }

        baseInt = revInt;
        break;
    }

    BuildPullResult(acc, out);
    if (out.rev.empty()) out.rev = std::to_wstring(baseInt);
    SetBaseRev(out.rev);
    return true;
}

// ---- Push ----

bool Push(const taskas_server::Config& cfg, const DirtySets& dirty,
    const std::wstring& quickSearch,
    const std::vector<Task>& tasks, const std::vector<Tombstone>& delTasks,
    const std::vector<Note>& notes, const std::vector<Tombstone>& delNotes,
    const std::vector<NoteFolder>& folders,
    const std::vector<Tombstone>& delFolders,
    const std::vector<Canvas>& canvases,
    const std::vector<Tombstone>& delCanvases,
    std::wstring& outRev, std::wstring& outError, PushOutcome* out)
{
    outRev.clear();
    outError.clear();
    if (out) *out = PushOutcome{};

    std::map<std::wstring, const Task*> taskById;
    for (const auto& t : tasks) taskById.emplace(t.id, &t);
    std::map<std::wstring, const Tombstone*> delTaskById;
    for (const auto& t : delTasks) delTaskById.emplace(t.id, &t);
    std::map<std::wstring, const Note*> noteById;
    for (const auto& n : notes) noteById.emplace(n.id, &n);
    std::map<std::wstring, const Tombstone*> delNoteById;
    for (const auto& t : delNotes) delNoteById.emplace(t.id, &t);
    std::map<std::wstring, const NoteFolder*> folderById;
    for (const auto& f : folders) folderById.emplace(f.id, &f);
    std::map<std::wstring, const Tombstone*> delFolderById;
    for (const auto& t : delFolders) delFolderById.emplace(t.id, &t);
    std::map<std::wstring, const Canvas*> canvasById;
    for (const auto& c : canvases) canvasById.emplace(c.id, &c);
    std::map<std::wstring, const Tombstone*> delCanvasById;
    for (const auto& t : delCanvases) delCanvasById.emplace(t.id, &t);

    json changes;
    changes["tasks"] = json::array();
    changes["note_folders"] = json::array();
    changes["notes"] = json::array();
    changes["note_texts"] = json::array();
    changes["canvases"] = json::array();
    changes["files"] = json::array();
    changes["settings"] = json::array();
    if (dirty.settings) {
        // quick_search: last-write-wins без конфликтов; пустое значение тоже
        // валидно (пользователь очистил чипсы).
        json setting;
        setting["id"] = "quick_search";
        setting["value"] = W2U8(quickSearch);
        changes["settings"].push_back(std::move(setting));
    }

    // Локально пропущенные элементы: сервер о них не узнает, поэтому AppSync
    // не должен подтверждать их (снимать dirty/outbox). Каждая ветка `continue`
    // ниже обязана сначала записать id сюда.
    SkippedIds skipped;
    auto skipId = [&skipped](std::vector<std::wstring>& dst, const std::wstring& id,
        const std::wstring& why) {
        dst.push_back(id);
        if (skipped.reason.empty()) skipped.reason = why;
        };

    for (const auto& id : dirty.taskIds) {
        if (!IsValidEntityId(id)) {
            skipId(skipped.taskIds, id, Tr(L"lng_invalid_identifier"));
            continue;
        }
        auto live = taskById.find(id);
        if (live != taskById.end()) {
            changes["tasks"].push_back(TaskToServerJson(*live->second));
            continue;
        }
        auto del = delTaskById.find(id);
        if (del != delTaskById.end()) {
            changes["tasks"].push_back(DeletedTaskToServerJson(*del->second));
            continue;
        }
        // Ни живой записи, ни надгробия — отправлять нечего.
        skipId(skipped.taskIds, id, Tr(L"lng_record_missing_local_snapshot"));
    }
    for (const auto& id : dirty.folderIds) {
        if (!IsValidEntityId(id)) {
            skipId(skipped.folderIds, id, Tr(L"lng_invalid_identifier"));
            continue;
        }
        auto live = folderById.find(id);
        if (live != folderById.end()) {
            changes["note_folders"].push_back(NoteFolderToServerJson(*live->second));
            continue;
        }
        auto del = delFolderById.find(id);
        if (del != delFolderById.end()) {
            changes["note_folders"].push_back(DeletedNoteFolderToServerJson(*del->second));
            continue;
        }
        skipId(skipped.folderIds, id, Tr(L"lng_record_missing_local_snapshot"));
    }
    for (const auto& id : dirty.noteIds) {
        if (!IsValidEntityId(id)) {
            skipId(skipped.noteIds, id, Tr(L"lng_invalid_identifier"));
            continue;
        }
        auto live = noteById.find(id);
        if (live != noteById.end()) {
            // Сервер отклоняет текст заметки больше 1 МиБ — локально не
            // отправляем, чтобы не терять её из dirty молча (сравнение по
            // длине wstring консервативно: не пропускает то, что сервер принял бы).
            if (live->second->text.size() > kServerMaxNoteTextBytes) {
                skipId(skipped.noteIds, id, Tr(L"lng_note_size_limit_exceeded_1_mib"));
                continue;
            }
            changes["notes"].push_back(NoteToServerJson(*live->second));
            changes["note_texts"].push_back(NoteTextToServerJson(*live->second));
            continue;
        }
        auto del = delNoteById.find(id);
        if (del != delNoteById.end()) {
            changes["notes"].push_back(DeletedNoteToServerJson(*del->second));
            continue;
        }
        skipId(skipped.noteIds, id, Tr(L"lng_record_missing_local_snapshot"));
    }
    for (const auto& id : dirty.canvasIds) {
        if (!IsValidEntityId(id)) {
            skipId(skipped.canvasIds, id, Tr(L"lng_invalid_identifier"));
            continue;
        }
        auto live = canvasById.find(id);
        if (live != canvasById.end()) {
            // Лимит сервера — 4 МиБ UTF-8 JSON. Локальная копия остаётся,
            // но неподтверждённый холст нельзя молча терять из dirty.
            if (W2U8(live->second->data).size() > kServerMaxCanvasBytes) {
                skipId(skipped.canvasIds, id,
                    Tr(L"lng_canvas_size_limit_exceeded_4_mib"));
                continue;
            }
            changes["canvases"].push_back(CanvasToServerJson(*live->second));
            continue;
        }
        auto del = delCanvasById.find(id);
        if (del != delCanvasById.end()) {
            changes["canvases"].push_back(DeletedCanvasToServerJson(*del->second));
            continue;
        }
        skipId(skipped.canvasIds, id, Tr(L"lng_record_missing_local_snapshot"));
    }
    if (out) out->skipped = std::move(skipped);

    long long baseInt = 0;
    if (!ParseRevLong(TrimWs(GetBaseRev()), baseInt)) baseInt = 0;
    const std::wstring baseRevBefore = GetBaseRev();

    json firstReq;
    firstReq["base_rev"] = baseInt;
    firstReq["changes"] = std::move(changes);

    Accumulator acc;
    std::wstring finalRev;
    // first=true — следующий запрос несёт наши изменения; после первого
    // принятого сервером ответа — false (дальше только страницы pull).
    bool first = true;
    bool conflictsCollected = false;
    const int kMaxPages = 10000;
    // reset_required означает, что сервер НЕ применил push (изменения не
    // записаны, ревизии не выделены). Разрешаем ровно один цикл
    // «полный pull с base_rev=0 + повтор push», чтобы не уйти в бесконечный
    // цикл при повторном reset.
    const int kMaxResetRetries = 1;
    int resetRetries = 0;
    bool resetSeen = false;

    for (int page = 0; page < kMaxPages; ++page) {
        std::string requestJson;
        if (first) {
            requestJson = firstReq.dump();
        }
        else {
            json r;
            r["base_rev"] = baseInt;
            r["changes"] = json::object();
            requestJson = r.dump();
        }

        std::string body;
        std::wstring err;
        if (!taskas_server::Sync(cfg, requestJson, body, err)) {
            outError = err.empty() ? Tr(L"lng_network_error_sending_changes") : err;
            if (resetSeen) SetBaseRev(baseRevBefore);
            return false;
        }

        bool hasMore = false;
        bool reset = false;
        if (!ParseSyncResponse(body, acc, hasMore, reset, outError)) {
            if (resetSeen) SetBaseRev(baseRevBefore);
            return false;
        }

        if (reset) {
            // Push отклонён. dirty/outbox НЕ подтверждаем: их снимает
            // CommitDirty только после успешного push, а локальные правки
            // остаются в outbox и уходят повтором ниже. Ответ-отказ в acc
            // не используем — перечитываем полный снимок сервера.
            if (resetRetries >= kMaxResetRetries) {
                SetBaseRev(baseRevBefore);
                outError = Tr(L"lng_server_rejected_changes_reset_required_local_edits_saved");
                return false;
            }
            ++resetRetries;
            resetSeen = true;

            acc = Accumulator{};
            PullResult full;
            if (!PullFrom(cfg, L"0", full)) {
                SetBaseRev(baseRevBefore);
                outError = full.error.empty()
                    ? Tr(L"lng_failed_reload_data_reset_required")
                    : full.error;
                return false;
            }
            for (auto& t : full.tasks) acc.tasks[t.id] = std::move(t);
            for (auto& t : full.deletedTasks) acc.delTasks[t.id] = std::move(t);
            for (const auto& d : full.noteDeltas) {
                if (d.note.title.empty() && !d.hasText) {
                    Note n;
                    n.id = d.note.id;
                    n.modified = d.note.modified;
                    acc.noteMeta[d.note.id] = std::move(n);
                }
                else {
                    acc.noteMeta[d.note.id] = d.note;
                }
                if (d.hasText) {
                    acc.noteText[d.note.id] = TextRow{ d.note.text, d.textModified };
                }
            }
            for (auto& t : full.deletedNotes) acc.delNotes[t.id] = std::move(t);
            for (auto& f : full.folders) acc.folders[f.id] = std::move(f);
            for (auto& t : full.deletedFolders) acc.delFolders[t.id] = std::move(t);
            for (auto& c : full.canvases) acc.canvases[c.id] = std::move(c);
            for (auto& t : full.deletedCanvases) acc.delCanvases[t.id] = std::move(t);
            // Настройки из полного снимка: не терять серверный quick_search
            // при reset_required (иначе локальный empty останется как есть).
            if (full.hasQuickSearch) {
                acc.hasQuickSearch = true;
                acc.quickSearch = std::move(full.quickSearch);
            }
            finalRev = full.rev;
            long long pulledRev = 0;
            if (!ParseRevLong(TrimWs(full.rev), pulledRev)) pulledRev = 0;
            baseInt = pulledRev;
            // Повторяем push: та же полезная нагрузка, но base_rev — уже из
            // полного снимка (иначе сервер снова увидит устаревшую/впереди
            // head ревизию и опять ответит reset_required).
            firstReq["base_rev"] = baseInt;
            first = true;
            continue;
        }

        if (!conflictsCollected) {
            // Конфликты собираем с ответа, который реально применял push
            // (после возможного повтора), а не с отклонённого reset-ответа.
            if (out) CollectConflicts(body, *out);
            conflictsCollected = true;
        }
        first = false;

        long long revInt = 0;
        if (!ParseRevLong(TrimWs(acc.rev), revInt)) revInt = baseInt;
        finalRev = acc.rev;
        baseInt = revInt;

        if (!hasMore) break;
    }

    PullResult materialized;
    BuildPullResult(acc, materialized);
    if (out) {
        for (auto& t : materialized.tasks) out->tasks.push_back(std::move(t));
        for (auto& t : materialized.deletedTasks) out->deletedTasks.push_back(std::move(t));
        for (auto& d : materialized.noteDeltas) out->noteDeltas.push_back(std::move(d));
        for (auto& t : materialized.deletedNotes) out->deletedNotes.push_back(std::move(t));
        for (auto& f : materialized.folders) out->folders.push_back(std::move(f));
        for (auto& t : materialized.deletedFolders) out->deletedFolders.push_back(std::move(t));
        for (auto& c : materialized.canvases) out->canvases.push_back(std::move(c));
        for (auto& t : materialized.deletedCanvases) out->deletedCanvases.push_back(std::move(t));
        out->hasQuickSearch = materialized.hasQuickSearch;
        out->quickSearch = materialized.quickSearch;
        // true — push был отклонён reset_required, но клиент перезагрузил
        // полный снимок и повторил push успешно; полный снимок уже вошёл в
        // дельты выше.
        out->resetRequired = resetSeen;

        // Полная сверка нужна только тем server_newer-конфликтам, чью
        // серверную версию мы не получили в changes этого же ответа
        // (иначе применим её как обычную дельту).
        bool needFullRepull = false;
        for (const auto& ci : out->conflicts) {
            if (ci.reason != L"server_newer") continue;
            if (ci.hasTask || ci.hasNote) continue;
            bool found = false;
            if (ci.entity == L"tasks") {
                found = out->tasks.end() != std::find_if(
                    out->tasks.begin(), out->tasks.end(),
                    [&](const Task& t) { return t.id == ci.id; }) ||
                    out->deletedTasks.end() != std::find_if(
                        out->deletedTasks.begin(), out->deletedTasks.end(),
                        [&](const Tombstone& t) { return t.id == ci.id; });
            }
            else if (ci.entity == L"notes") {
                found = out->noteDeltas.end() != std::find_if(
                    out->noteDeltas.begin(), out->noteDeltas.end(),
                    [&](const ServerNoteDelta& d) { return d.note.id == ci.id; }) ||
                    out->deletedNotes.end() != std::find_if(
                        out->deletedNotes.begin(), out->deletedNotes.end(),
                        [&](const Tombstone& t) { return t.id == ci.id; });
            }
            else if (ci.entity == L"note_texts") {
                found = out->noteDeltas.end() != std::find_if(
                    out->noteDeltas.begin(), out->noteDeltas.end(),
                    [&](const ServerNoteDelta& d) {
                        return d.note.id == ci.id && d.hasText;
                    });
            }
            else if (ci.entity == L"canvases") {
                found = out->canvases.end() != std::find_if(
                    out->canvases.begin(), out->canvases.end(),
                    [&](const Canvas& c) { return c.id == ci.id; }) ||
                    out->deletedCanvases.end() != std::find_if(
                        out->deletedCanvases.begin(), out->deletedCanvases.end(),
                        [&](const Tombstone& t) { return t.id == ci.id; });
            }
            if (!found) needFullRepull = true;
        }
        out->needsFullRepull = needFullRepull;
    }

    if (finalRev.empty()) finalRev = std::to_wstring(baseInt);
    outRev = finalRev;
    SetBaseRev(outRev);
    return true;
}
} // namespace ServerSync
