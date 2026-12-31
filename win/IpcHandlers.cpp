// IpcHandlers.cpp — реализация IPC-обработчиков.
#define NOMINMAX
#include "IpcHandlers.h"
#include "Lang.h"
#include "UiHost.h"
#include "AppSync.h"
#include "version.h"
#include "AppSettings.h"
#include "UtfConv.h"
#include "Theme.h"
#include "ThemeStore.h"
#include "SyncMode.h"
#include "NotesStore.h"
#include "CanvasStore.h"
#include "SqlStore.h"
#include "ServerFiles.h"
#include "NativeNoteWindow.h"
#include "ServerClient.h"
#include "ServerSync.h"
#include "NoteTextEdit.h"

#include <nlohmann/json.hpp>
#include <windows.h>
#include <commdlg.h>
#include <gdiplus.h>
#include <wincrypt.h>
#include <string>
#include <vector>
#include <algorithm>
#include <memory>
#include <mutex>
#include <new>
#include <cwctype>
#include <map>
#include <thread>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <filesystem>

#pragma comment(lib, "comdlg32.lib")
#pragma comment(lib, "gdiplus.lib")
#pragma comment(lib, "crypt32.lib")

using json = nlohmann::json;

namespace Ipc {

    static HWND g_hMainWnd = nullptr;
    static std::atomic<bool> g_uploadCancel{ false };
    static std::atomic<bool> g_downloadCancel{ false };

    // Длина строки в Unicode code points (суррогатная пара — один символ).
    static size_t CodePointCountW(const std::wstring& w) {
        size_t n = 0;
        for (size_t i = 0; i < w.size(); ++i) {
            const wchar_t c = w[i];
            if (c >= 0xD800 && c <= 0xDBFF && i + 1 < w.size() &&
                w[i + 1] >= 0xDC00 && w[i + 1] <= 0xDFFF) {
                ++i;
            }
            ++n;
        }
        return n;
    }

    static constexpr size_t kMaxTaskTextCodePoints = 262144;
    static constexpr size_t kMaxNoteTextCodePoints = 1048576;
    static constexpr size_t kMaxShortFieldCodePoints = 255;

    void SetMainWindow(HWND hwnd) { g_hMainWnd = hwnd; }

    // Текущее время Unix в миллисекундах — для локальной активности заметок.
    static long long NowUnixMs() {
        FILETIME ft{};
        GetSystemTimeAsFileTime(&ft);
        ULARGE_INTEGER u{};
        u.LowPart = ft.dwLowDateTime;
        u.HighPart = ft.dwHighDateTime;
        return (long long)((u.QuadPart - 116444736000000000ULL) / 10000ULL);
    }

    // 24-битный CF_DIB из HBITMAP. Paint и другие редакторы ожидают именно
    // DIB, а не только CF_BITMAP (GDI-хендл).
    static HGLOBAL CreateDibFromHBitmap(HBITMAP hBitmap) {
        BITMAP bm{};
        if (!hBitmap || GetObjectW(hBitmap, sizeof(bm), &bm) != sizeof(bm) ||
            bm.bmWidth <= 0 || bm.bmHeight <= 0) {
            return nullptr;
        }
        const DWORD width = (DWORD)bm.bmWidth;
        const DWORD height = (DWORD)bm.bmHeight;
        const DWORD rowBytes = ((width * 24u + 31u) / 32u) * 4u;
        const DWORD imageBytes = rowBytes * height;
        const DWORD totalBytes = (DWORD)sizeof(BITMAPINFOHEADER) + imageBytes;
        HGLOBAL hDib = GlobalAlloc(GMEM_MOVEABLE, totalBytes);
        if (!hDib) return nullptr;
        auto* base = static_cast<BYTE*>(GlobalLock(hDib));
        if (!base) { GlobalFree(hDib); return nullptr; }
        auto* bi = reinterpret_cast<BITMAPINFOHEADER*>(base);
        bi->biSize = sizeof(BITMAPINFOHEADER);
        bi->biWidth = (LONG)width;
        bi->biHeight = (LONG)height; // positive = bottom-up DIB
        bi->biPlanes = 1;
        bi->biBitCount = 24;
        bi->biCompression = BI_RGB;
        bi->biSizeImage = imageBytes;
        HDC hdc = GetDC(nullptr);
        bool ok = false;
        if (hdc) {
            ok = GetDIBits(hdc, hBitmap, 0, height,
                base + sizeof(BITMAPINFOHEADER),
                reinterpret_cast<BITMAPINFO*>(bi), DIB_RGB_COLORS) == (int)height;
            ReleaseDC(nullptr, hdc);
        }
        GlobalUnlock(hDib);
        if (!ok) { GlobalFree(hDib); return nullptr; }
        return hDib;
    }

    // PNG из canvas (data:image/png;base64,...) -> CF_DIB + CF_BITMAP + PNG
    // в буфере обмена. WebView2 с NavigateToString не даёт Clipboard API
    // картинок, поэтому копирование делает нативная часть. GDI+ уже
    // инициализирован в main.
    static bool CopyQrImageToClipboard(const std::string& dataUrl) {
        static const std::string kPrefix = "data:image/png;base64,";
        if (dataUrl.rfind(kPrefix, 0) != 0) return false;
        if (dataUrl.size() > 8u * 1024u * 1024u) return false;
        std::string b64 = dataUrl.substr(kPrefix.size());
        DWORD binLen = 0;
        if (!CryptStringToBinaryA(b64.c_str(), (DWORD)b64.size(),
                CRYPT_STRING_BASE64, nullptr, &binLen, nullptr, nullptr) ||
            binLen == 0 || binLen > 8u * 1024u * 1024u) {
            return false;
        }
        std::vector<BYTE> bytes(binLen);
        if (!CryptStringToBinaryA(b64.c_str(), (DWORD)b64.size(),
                CRYPT_STRING_BASE64, bytes.data(), &binLen, nullptr, nullptr)) {
            return false;
        }

        HGLOBAL mem = GlobalAlloc(GMEM_MOVEABLE, binLen);
        if (!mem) return false;
        void* dst = GlobalLock(mem);
        if (!dst) { GlobalFree(mem); return false; }
        memcpy(dst, bytes.data(), binLen);
        GlobalUnlock(mem);

        IStream* stream = nullptr;
        if (FAILED(CreateStreamOnHGlobal(mem, TRUE, &stream)) || !stream) {
            GlobalFree(mem);
            return false;
        }
        Gdiplus::Bitmap bitmap(stream);
        if (bitmap.GetLastStatus() != Gdiplus::Ok) {
            stream->Release();
            return false;
        }

        HBITMAP hBitmap = nullptr;
        Gdiplus::Status hbStatus =
            bitmap.GetHBITMAP(Gdiplus::Color(255, 255, 255), &hBitmap);
        stream->Release();
        if (hbStatus != Gdiplus::Ok || !hBitmap) return false;

        HGLOBAL hDib = CreateDibFromHBitmap(hBitmap);
        HGLOBAL hPng = nullptr;
        const UINT pngFormat = RegisterClipboardFormatW(L"PNG");
        if (pngFormat != 0) {
            hPng = GlobalAlloc(GMEM_MOVEABLE, binLen);
            if (hPng) {
                void* p = GlobalLock(hPng);
                if (p) {
                    memcpy(p, bytes.data(), binLen);
                    GlobalUnlock(hPng);
                }
                else {
                    GlobalFree(hPng);
                    hPng = nullptr;
                }
            }
        }

        bool ok = false;
        if (OpenClipboard(g_hMainWnd)) {
            EmptyClipboard();
            if (hDib) {
                if (SetClipboardData(CF_DIB, hDib)) {
                    hDib = nullptr; // теперь владелец — буфер обмена
                    ok = true;
                }
            }
            if (hPng && pngFormat != 0) {
                if (SetClipboardData(pngFormat, hPng)) hPng = nullptr;
            }
            // CF_BITMAP оставляем как дополнительный формат для старых
            // редакторов; основной — CF_DIB.
            if (SetClipboardData(CF_BITMAP, hBitmap)) {
                hBitmap = nullptr;
                ok = true;
            }
            CloseClipboard();
        }
        if (hDib) GlobalFree(hDib);
        if (hPng) GlobalFree(hPng);
        if (hBitmap) DeleteObject(hBitmap);
        return ok;
    }

    static void Reply(const json& j) {
        std::string s = j.dump();
        if (!g_hMainWnd || !IsWindow(g_hMainWnd)) {
            UiHost::PostMessageToJs(s);
            return;
        }
        DWORD mainTid = GetWindowThreadProcessId(g_hMainWnd, nullptr);
        DWORD curTid = GetCurrentThreadId();
        if (mainTid == curTid) {
            UiHost::PostMessageToJs(s);
        }
        else {
            auto* heap = new std::string(std::move(s));
            if (!PostMessageW(g_hMainWnd, WM_APP_IPC_JS_REPLY, 0, (LPARAM)heap)) {
                delete heap;
            }
        }
    }

    // ---- Task ----
    // id задачи из IPC. Ровно серверный контракт [A-Za-z0-9_-]{1,64}
    // (ServerSync::IsValidEntityId): иначе задача сохранялась бы локально, но
    // push молча её пропускал — правка терялась бы без предупреждения.
    static bool IsValidClientEntityId(const std::wstring& id) {
        return ServerSync::IsValidEntityId(id);
    }

    static json TaskToJson(const Task& t) {
        json item;
        item["id"] = W2U8(t.id);
        item["text"] = W2U8(t.text);
        item["state"] = (int)t.state;
        item["wasRed"] = t.wasRed;
        item["hasDue"] = t.hasDue;
        if (t.hasDue) {
            item["due_year"] = t.due.wYear;
            item["due_month"] = t.due.wMonth;
            item["due_day"] = t.due.wDay;
        }
        item["priority"] = (int)t.priority;
        item["extra1"] = W2U8(t.extra1);
        item["extra2"] = W2U8(t.extra2);
        item["extra3"] = W2U8(t.extra3);
        item["extra4"] = W2U8(t.extra4);
        item["extra5"] = W2U8(t.extra5);
        return item;
    }

    static json TasksToJson(const std::vector<Task>& tasks) {
        json arr = json::array();
        for (const auto& t : tasks) arr.push_back(TaskToJson(t));
        return arr;
    }

    static bool JsonToTask(const json& item, Task& out) {
        if (!item.is_object()) return false;
        out = Task{};
        out.id = U82W(item.value("id", std::string{}));
        if (out.id.empty()) return false;
        out.text = U82W(item.value("text", std::string{}));
        int stRaw = item.value("state", 1);
        if (stRaw < 0 || stRaw > 2) stRaw = 1;
        out.state = (TaskState)stRaw;
        out.wasRed = item.value("wasRed", false);
        out.hasDue = item.value("hasDue", false);
        if (out.hasDue) {
            out.due.wYear = (WORD)item.value("due_year", 0);
            out.due.wMonth = (WORD)item.value("due_month", 0);
            out.due.wDay = (WORD)item.value("due_day", 0);
        }
        int prRaw = item.value("priority", -1);
        if (prRaw < -1 || prRaw > 4) prRaw = -1;
        out.priority = (TaskPriority)prRaw;
        out.extra1 = U82W(item.value("extra1", std::string{}));
        out.extra2 = U82W(item.value("extra2", std::string{}));
        out.extra3 = U82W(item.value("extra3", std::string{}));
        out.extra4 = U82W(item.value("extra4", std::string{}));
        out.extra5 = U82W(item.value("extra5", std::string{}));
        return true;
    }

    static void ReplyTasks(const char* type) {
        json j;
        j["type"] = type;
        j["payload"]["tasks"] = TasksToJson(g_tasks);
        Reply(j);
    }

    // ---- Note ----
    static json NoteToJson(const Note& n) {
        json item;
        item["id"] = W2U8(n.id);
        item["title"] = W2U8(n.title);
        item["folderId"] = W2U8(n.folderId);
        item["modified"] = W2U8(n.modified);
        return item;
    }

    static json NotesToJson(const std::vector<Note>& notes) {
        json arr = json::array();
        for (const auto& n : notes) arr.push_back(NoteToJson(n));
        return arr;
    }

    static json FolderToJson(const NoteFolder& f) {
        json item;
        item["id"] = W2U8(f.id);
        item["parentId"] = W2U8(f.parentId);
        item["name"] = W2U8(f.name);
        item["color"] = W2U8(f.color);
        item["modified"] = W2U8(f.modified);
        return item;
    }

    static json FoldersToJson(const std::vector<NoteFolder>& folders) {
        json arr = json::array();
        for (const auto& f : folders) arr.push_back(FolderToJson(f));
        return arr;
    }

    static void ReplyNotes(const char* type) {
        json j;
        j["type"] = type;
        j["payload"]["notes"] = NotesToJson(g_notes);
        j["payload"]["folders"] = FoldersToJson(g_noteFolders);
        Reply(j);
    }

    static json CanvasToJson(const Canvas& c) {
        json item;
        item["id"] = W2U8(c.id);
        item["title"] = W2U8(c.title);
        item["data"] = W2U8(c.data);
        item["modified"] = W2U8(c.modified);
        return item;
    }

    static void ReplyCanvases(const char* type) {
        json j;
        j["type"] = type;
        json arr = json::array();
        for (const auto& c : g_canvases) arr.push_back(CanvasToJson(c));
        j["payload"]["canvases"] = std::move(arr);
        Reply(j);
    }

    void NotifyTasksChanged() { ReplyTasks("TASKS_UPDATED"); }
    void NotifyNotesChanged() { ReplyNotes("NOTES_UPDATED"); }
    void NotifyCanvasesChanged() { ReplyCanvases("CANVASES_UPDATED"); }

    // Ответ окну заметки на SAVE_NOTE_TEXT. UI (NoteWindow.tsx) ждёт именно
    // NOTE_SAVE_RESULT с payload.id, а не NOTES_UPDATED: без него окно
    // навсегда остаётся в состоянии «Сохранение...» и кнопка блокируется.
    // unchanged/modified добавлены для defense-in-depth: окно может
    // дёшево сверить поколение заметки; старые клиенты эти поля игнорируют.
    static void ReplyNoteSaveResult(const std::wstring& id, bool ok,
        bool cloudPending, const std::wstring& error,
        bool unchanged = false, const std::wstring& modified = L"")
    {
        json j;
        j["type"] = "NOTE_SAVE_RESULT";
        j["payload"]["ok"] = ok;
        j["payload"]["id"] = W2U8(id);
        j["payload"]["cloudPending"] = cloudPending;
        j["payload"]["unchanged"] = unchanged;
        if (!modified.empty()) j["payload"]["modified"] = W2U8(modified);
        if (!ok)
            j["payload"]["error"] = W2U8(error.empty() ? Tr(L"lng_failed_save") : error);
        Reply(j);
    }

    // Текущее поколение заметки (modified) из памяти — для NOTE_TEXT /
    // NOTE_SAVE_RESULT (defense-in-depth).
    static std::wstring NoteModifiedById(const std::wstring& id) {
        for (const auto& n : g_notes) {
            if (n.id == id) return n.modified;
        }
        return L"";
    }

    static void ReplyError(const std::string& msg,
        const char* op = nullptr,
        const std::wstring& id = L"")
    {
        json err;
        err["type"] = "ERROR";
        err["payload"]["message"] = msg;
        if (op) err["payload"]["op"] = op;
        if (!id.empty()) err["payload"]["id"] = W2U8(id);
        Reply(err);
    }

    // ---- Theme colors ----
    static std::string HexColor(COLORREF c) {
        char buf[8];
        snprintf(buf, sizeof(buf), "%02X%02X%02X",
            GetRValue(c), GetGValue(c), GetBValue(c));
        return std::string(buf);
    }

    // Все поля манифеста, у которых есть CSS-переменная.
    // Ключи — это CSS-имена ("--taskas-bg"), значения — "RRGGBB".
    static json ColorsJson() {
        json c = json::object();
        for (size_t i = 0; i < kThemeFieldCount; ++i) {
            const ThemeField& f = kThemeFields[i];
            if (!f.cssVar) continue;
            c[W2U8(f.cssVar)] = HexColor(*f.field);
        }
        return c;
    }

    static void ReplyTheme() {
        json j;
        j["type"] = "THEME";
        j["payload"]["colors"] = ColorsJson();
        j["payload"]["css"] = ThemeStore::CurrentCss();
        Reply(j);
    }

    // ---- Sync status ----
    static void BuildSyncStatusJson(json& payload) {
        SyncStage stage = g_syncStage.load();
        payload["stage"] = (int)stage;
        payload["errorText"] = W2U8(g_stageExtra);
        payload["offline"] = (g_syncMode.load() == SyncMode::Offline);
        payload["haveLastSync"] = g_haveLastSync;
        payload["stageCur"] = g_stageCurrent;
        payload["stageTotal"] = g_stageTotal;
        // Сколько изменений не подтверждено сервером (отклонено или локально
        // не отправлено). Пока >0, UI не должен показывать «Синхронизировано»:
        // stage при этом Error(8), а errorText содержит причину.
        payload["unsentCount"] = g_unsentChanges;

        if (g_haveLastSync) {
            // g_lastSyncTime хранится в ЛОКАЛЬНОМ времени (App_NowTime
            // → GetLocalTime), а SystemTimeToFileTime ожидает UTC. Без перевода
            // в UTC lastSyncMs уезжал на смещение TZ (+10 ч для Владивостока),
            // и UI (`Math.max(0, now - anchor)`) всегда показывал «0 сек назад».
            SYSTEMTIME local = g_lastSyncTime;
            SYSTEMTIME utc{};
            if (!TzSpecificLocalTimeToSystemTime(nullptr, &local, &utc)) {
                // Неоднозначное/несуществующее локальное время (переход DST)
                // или сбой API — безопасный fallback: текущее UTC.
                GetSystemTime(&utc);
            }
            FILETIME ft{};
            if (SystemTimeToFileTime(&utc, &ft)) {
                ULARGE_INTEGER u;
                u.LowPart = ft.dwLowDateTime;
                u.HighPart = ft.dwHighDateTime;
                const uint64_t filetime = u.QuadPart;
                const uint64_t unixMs =
                    (filetime - 116444736000000000ULL) / 10000ULL;
                payload["lastSyncMs"] = (double)unixMs;
            }
            // Время для отображения («Синхронизировано в HH:MM:SS») остаётся
            // локальным — как его и записал App_NowTime.
            char hms[16];
            snprintf(hms, sizeof(hms), "%02d:%02d:%02d",
                local.wHour, local.wMinute, local.wSecond);
            payload["lastSyncHms"] = hms;
        }
    }

    void NotifySyncStatus() {
        json j;
        j["type"] = "SYNC_STATUS";
        BuildSyncStatusJson(j["payload"]);
        Reply(j);
    }

    void NotifyWindowState() {
        if (!g_hMainWnd) return;
        json j;
        j["type"] = "WINDOW_STATE";
        j["payload"]["maximized"] = IsZoomed(g_hMainWnd) ? true : false;
        Reply(j);
    }

    void NotifyLangChanged() {
        json j;
        j["type"] = "LANG_CHANGED";
        try {
            j["payload"] = json::parse(Lang_BuildPayloadJson());
        }
        catch (...) {
            j["payload"] = json::object();
        }
        Reply(j);
        // Окна заметок живут в своих WebView2 — им нужен отдельный post.
        NativeNoteWindow_BroadcastLangChanged();
    }

    // ---- Settings ----
    static json BuildSettingsJson() {
        json s;
        s["version"] = APP_VERSION_STRING_RAW;
        json system;
        system["autoSaveMinutes"] = g_autoSaveMinutes;
        system["saveOnExit"] = g_saveOnExit;
        system["hideCompleted"] = g_hideCompleted;
        system["sync"] = (int)g_syncMode.load();
        s["system"] = system;

        json tasks;
        tasks["quickSearch"] = W2U8(g_tasksQuickSearch);
        // Локальные настройки доски и масштаба (в серверный синк не входят).
        json boardColumns;
        boardColumns["overdue"] = g_tasksBoardOverdue;
        boardColumns["today"] = g_tasksBoardToday;
        boardColumns["tomorrow"] = g_tasksBoardTomorrow;
        boardColumns["later"] = g_tasksBoardLater;
        boardColumns["none"] = g_tasksBoardNone;
        tasks["boardColumns"] = boardColumns;
        tasks["scale"] = g_tasksScalePercent;
        json boardFixedWidth;
        boardFixedWidth["enabled"] = g_tasksBoardFixedWidth;
        boardFixedWidth["width"] = g_tasksBoardFixedWidthPx;
        tasks["boardFixedWidth"] = boardFixedWidth;
        try {
            tasks["customColumns"] = json::parse(W2U8(g_tasksBoardCustomColumns));
        }
        catch (...) {
            tasks["customColumns"] = json::array();
        }
        if (!tasks["customColumns"].is_array()) tasks["customColumns"] = json::array();
        s["tasks"] = tasks;

        json md;
        md["CssFiles"] = W2U8(g_markdownCssFiles);
        md["JsFiles"] = W2U8(g_markdownJsFiles);
        // Согласованный контракт с UI: JS из markdown.JsFiles исполняется
        // только если пользователь явно разрешил это в настройках.
        md["JsEnabled"] = g_markdownJsEnabled;
        s["markdown"] = md;

        // Язык интерфейса (L10N): текущий код/имя, список доступных словарей
        // и сам словарь. Пустой strings — UI использует исходные строки.
        try {
            s["language"] = json::parse(Lang_BuildPayloadJson());
        }
        catch (...) {
            s["language"] = json::object();
        }

        // Сервер Taskas. Пароль НЕ пересекает границу native/WebView: UI
        // получает только признак «пароль задан», а новый пароль присылает
        // в SAVE_SETTINGS. Так секрет не читается через IPC или user-JS.
        json srv;
        srv["url"] = W2U8(g_serverUrl);
        srv["login"] = W2U8(g_serverLogin);
        srv["passwordSet"] = !g_serverPassword.empty();
        s["server"] = srv;

        // Hot-reload тем: при каждом GET_SETTINGS перечитываем папку и
        // применяем CSS-файл текущей темы (правки CSS подхватываются без
        // перезапуска приложения).
        {
            std::wstring err;
            ThemeStore::ReloadAndApply(ThemeStore::CurrentThemeName(), err);
            if (!err.empty())
                OutputDebugStringW((L"[ThemeStore] reload: " + err + L"\n").c_str());
        }

        json themes;
        themes["current"] = W2U8(ThemeStore::CurrentThemeName());
        json names = json::array();
        for (const auto& n : ThemeStore::ThemeNames()) names.push_back(W2U8(n));
        themes["names"] = names;
        s["themes"] = themes;

        s["colors"] = ColorsJson();
        s["css"] = ThemeStore::CurrentCss();
        return s;
    }

    static void ReplySettings() {
        json j;
        j["type"] = "SETTINGS";
        j["payload"] = BuildSettingsJson();
        Reply(j);
    }

    // Полный обновлённый SETTINGS в главный UI: используется, когда настройки
    // изменились вне SAVE_SETTINGS (например, pull quick_search с сервера),
    // чтобы чипсы обновились без перезапуска.
    void NotifySettingsChanged() {
        ReplySettings();
    }

    // ---- Дополнительные CSS/JS для Markdown ----
    // Настройки markdown.CssFiles / markdown.JsFiles: список имён файлов
    // через запятую. Файлы читаются из папки рядом с .exe (портативно) —
    // сам WebView2 не имеет доступа к диску, поэтому содержимое передаётся
    // в UI через IPC и внедряется там.

    static std::wstring TrimWs(const std::wstring& s) {
        size_t b = s.find_first_not_of(L" \t\r\n");
        if (b == std::wstring::npos) return L"";
        size_t e = s.find_last_not_of(L" \t\r\n");
        return s.substr(b, e - b + 1);
    }

    static bool EndsWithNoCase(const std::wstring& s, const std::wstring& suffix) {
        if (suffix.size() > s.size()) return false;
        std::wstring tail = s.substr(s.size() - suffix.size());
        return CompareStringOrdinal(tail.c_str(), (int)tail.size(),
            suffix.c_str(), (int)suffix.size(), TRUE) == CSTR_EQUAL;
    }

    // Фактический (канонический) путь открытого handle: раскрывает короткие
    // имена и reparse points в пути. Используется для проверки вложенности.
    static bool FinalPathOfHandle(HANDLE h, std::wstring& out) {
        out.clear();
        if (!h || h == INVALID_HANDLE_VALUE) return false;
        std::wstring buf(32768, L'\0');
        const DWORD n = GetFinalPathNameByHandleW(h, &buf[0],
            (DWORD)buf.size(), FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
        if (n == 0 || n >= buf.size()) return false;
        buf.resize(n);
        out = std::move(buf);
        return true;
    }

    // Канонический путь каталога — по handle каталога (тот же формат
    // \\?\..., что и у FinalPathOfHandle), с завершающим '\'.
    static bool CanonicalDirPath(const std::wstring& dir, std::wstring& out) {
        out.clear();
        if (dir.empty()) return false;
        HANDLE h = CreateFileW(dir.c_str(), FILE_READ_ATTRIBUTES,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
            OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, nullptr);
        if (h == INVALID_HANDLE_VALUE) return false;
        std::wstring path;
        const bool ok = FinalPathOfHandle(h, path);
        CloseHandle(h);
        if (!ok) return false;
        if (path.empty() || path.back() != L'\\') path += L'\\';
        out = std::move(path);
        return true;
    }

    // Читает текстовый файл (UTF-8) с ограничением размера.
    //
    // Безопасность: имя уже проверено (ResolveAssetPath — простое имя внутри
    // ExeDir), но между проверкой пути и открытием файл могли подменить на
    // symlink/junction. Поэтому проверяется САМ ОТКРЫТЫЙ handle, и данные
    // читаются из него же:
    //   * FILE_FLAG_OPEN_REPARSE_POINT — не переходим по ссылке;
    //   * объект обязан быть обычным дисковым файлом (не reparse point,
    //     не каталог, не устройство);
    //   * фактический путь handle (GetFinalPathNameByHandleW) обязан лежать
    //     в каноническом пути каталога приложения.
    static bool ReadAssetText(const std::wstring& path, std::string& out,
        std::wstring& outError)
    {
        out.clear();
        outError.clear();
        HANDLE h = CreateFileW(path.c_str(), GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
            OPEN_EXISTING,
            FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (h == INVALID_HANDLE_VALUE) {
            outError = Tr(L"lng_file_found");
            return false;
        }

        BY_HANDLE_FILE_INFORMATION info{};
        if (!GetFileInformationByHandle(h, &info)) {
            CloseHandle(h);
            outError = Tr(L"lng_failed_verify_file");
            return false;
        }
        if ((info.dwFileAttributes &
            (FILE_ATTRIBUTE_REPARSE_POINT | FILE_ATTRIBUTE_DIRECTORY)) != 0) {
            CloseHandle(h);
            outError = Tr(L"lng_invalid_object_symbolic_link_directory");
            return false;
        }
        if (GetFileType(h) != FILE_TYPE_DISK) {
            CloseHandle(h);
            outError = Tr(L"lng_invalid_object_regular_file");
            return false;
        }
        {
            std::wstring dir, actual;
            const bool contained =
                CanonicalDirPath(AppPaths::ExeDir(), dir) &&
                FinalPathOfHandle(h, actual) &&
                actual.size() > dir.size() &&
                CompareStringOrdinal(actual.c_str(), (int)dir.size(),
                    dir.c_str(), (int)dir.size(), TRUE) == CSTR_EQUAL;
            if (!contained) {
                CloseHandle(h);
                outError = Tr(L"lng_file_outside_application_directory");
                return false;
            }
        }

        LARGE_INTEGER li{};
        const uint64_t kMaxBytes = 512 * 1024;
        if (!GetFileSizeEx(h, &li) || li.QuadPart < 0 ||
            (uint64_t)li.QuadPart > kMaxBytes) {
            CloseHandle(h);
            outError = Tr(L"lng_file_too_large_limit_512_kb");
            return false;
        }
        out.resize((size_t)li.QuadPart);
        DWORD read = 0;
        if (li.QuadPart > 0 &&
            (!ReadFile(h, out.data(), (DWORD)out.size(), &read, nullptr) ||
             read != (DWORD)out.size())) {
            DWORD err = GetLastError();
            CloseHandle(h);
            outError = Lang_Format(Tr(L"lng_read_error_win32"),
                {{L"code", std::to_wstring(err)}});
            return false;
        }
        CloseHandle(h);
        if (out.size() >= 3 &&
            (unsigned char)out[0] == 0xEF &&
            (unsigned char)out[1] == 0xBB &&
            (unsigned char)out[2] == 0xBF) {
            out.erase(0, 3);   // BOM не нужен внутри страницы
        }
        return true;
    }

    // Простое имя файла для markdown.CssFiles/JsFiles: разрешено только имя
    // внутри каталога .exe — без каталогов, абсолютных путей, альтернативных
    // потоков (":") и «..». Завершающие точки/пробелы Win32 молча срезает,
    // поэтому они тоже запрещены (иначе "secret.txt." открыл бы secret.txt).
    static bool IsSimpleAssetName(const std::wstring& name) {
        if (name.empty() || name.size() > 255) return false;
        if (name == L"." || name == L"..") return false;
        if (name.back() == L'.' || name.back() == L' ') return false;
        for (wchar_t c : name) {
            if (c < 0x20) return false;
            switch (c) {
            case L'\\': case L'/': case L':': case L'*': case L'?':
            case L'"': case L'<': case L'>': case L'|':
                return false;
            default: break;
            }
        }
        // Зарезервированные имена устройств (CON, NUL, COM1…) — не файлы.
        std::wstring stem = name.substr(0, name.find(L'.'));
        for (wchar_t& c : stem) c = (wchar_t)towlower(c);
        static const wchar_t* kReserved[] = {
            L"con", L"prn", L"aux", L"nul",
            L"com1", L"com2", L"com3", L"com4", L"com5",
            L"com6", L"com7", L"com8", L"com9",
            L"lpt1", L"lpt2", L"lpt3", L"lpt4", L"lpt5",
            L"lpt6", L"lpt7", L"lpt8", L"lpt9",
        };
        for (const wchar_t* r : kReserved) {
            if (stem == r) return false;
        }
        return true;
    }

    // Полный канонический путь к ассету: рядом с .exe или в подпапке ui.
    // false — имя недопустимо либо путь оказался вне каталога приложения.
    static bool ResolveAssetPath(const std::wstring& name, std::wstring& outFull) {
        outFull.clear();
        if (!IsSimpleAssetName(name)) return false;
        const std::wstring exeDir = AppPaths::ExeDir();
        if (exeDir.empty()) return false;

        wchar_t dirBuf[MAX_PATH] = {};
        const DWORD dirLen = GetFullPathNameW(exeDir.c_str(), MAX_PATH,
            dirBuf, nullptr);
        if (dirLen == 0 || dirLen >= MAX_PATH) return false;
        std::wstring dir(dirBuf, dirLen);
        if (dir.back() != L'\\') dir += L'\\';
        const std::wstring base = exeDir +
            (exeDir.back() == L'\\' ? L"" : L"\\");
        // Сначала файл рядом с .exe (как было), затем — в подпапке ui:
        // расширения могут лежать вместе с остальными файлами интерфейса.
        const std::wstring candidates[2] = {
            base + name,
            base + L"ui\\" + name,
        };
        std::wstring firstValid;
        for (int i = 0; i < 2; ++i) {
            wchar_t pathBuf[MAX_PATH] = {};
            const DWORD pathLen = GetFullPathNameW(candidates[i].c_str(),
                MAX_PATH, pathBuf, nullptr);
            if (pathLen == 0 || pathLen >= MAX_PATH) continue;
            std::wstring path(pathBuf, pathLen);
            if (path.size() <= dir.size()) continue;
            // Префикс каталога проверяем без учёта регистра: окончательный
            // путь обязан лежать внутри ExeDir.
            if (CompareStringOrdinal(path.c_str(), (int)dir.size(),
                dir.c_str(), (int)dir.size(), TRUE) != CSTR_EQUAL) continue;
            if (firstValid.empty()) firstValid = path;
            const DWORD attrs = GetFileAttributesW(path.c_str());
            if (attrs != INVALID_FILE_ATTRIBUTES &&
                !(attrs & FILE_ATTRIBUTE_DIRECTORY)) {
                outFull = path;
                return true;
            }
        }
        // Файла нет — пусть ReadAssetText вернёт понятную ошибку открытия.
        if (!firstValid.empty()) {
            outFull = firstValid;
            return true;
        }
        return false;
    }

    static json MarkdownAssetList(const std::wstring& names,
        const std::wstring& requiredExt)
    {
        json arr = json::array();
        if (names.empty()) return arr;

        size_t start = 0;
        while (start <= names.size()) {
            size_t comma = names.find(L',', start);
            std::wstring item = TrimWs(names.substr(start,
                comma == std::wstring::npos ? std::wstring::npos : comma - start));
            if (comma == std::wstring::npos) start = names.size() + 1;
            else start = comma + 1;
            if (item.empty()) continue;

            json entry;
            entry["name"] = W2U8(item);
            if (!EndsWithNoCase(item, requiredExt)) {
                entry["error"] = W2U8(Lang_Format(Tr(L"lng_markdown_expected_extension"),
                    { { L"ext", requiredExt } }));
                arr.push_back(entry);
                continue;
            }

            std::wstring full;
            if (!ResolveAssetPath(item, full)) {
                entry["error"] = W2U8(Tr(L"lng_markdown_invalid_asset_name"));
                arr.push_back(entry);
                continue;
            }

            std::string text;
            std::wstring err;
            if (ReadAssetText(full, text, err)) {
                entry["text"] = text;
            }
            else {
                entry["error"] = W2U8(err);
            }
            arr.push_back(entry);
        }
        return arr;
    }

    // Фильтр диалогов «Все файлы»: Win32 ждёт пары «описание\0маска\0» и
    // двойной NUL в конце. Tr переводит только описание.
    static std::wstring AllFilesFilter() {
        return Tr(L"lng_all_files") + std::wstring(1, L'\0') + L"*.*" +
               std::wstring(2, L'\0');
    }


    static json BuildMarkdownExtrasJson() {
        json j;
        j["type"] = "MARKDOWN_EXTRAS";
        j["payload"]["css"] = MarkdownAssetList(g_markdownCssFiles, L".css");
        j["payload"]["js"] = MarkdownAssetList(g_markdownJsFiles, L".js");
        return j;
    }

    static void ReplyMarkdownExtras() {
        Reply(BuildMarkdownExtrasJson());
    }

    std::string BuildMarkdownExtrasMessage() {
        return BuildMarkdownExtrasJson().dump();
    }

    // ---- Tags ----
    static json BuildTagsForDialog() {
        std::map<std::wstring, int> hashtags;
        std::map<std::wstring, int> labels;

        auto pushHashtag = [&](const std::wstring& text) {
            size_t i = 0;
            while (i < text.size()) {
                if (text[i] != L'#') { ++i; continue; }
                size_t start = i; ++i;
                size_t ws = i;
                while (i < text.size()) {
                    wchar_t c = text[i];
                    if (c == L' ' || c == L'\t' || c == L'\r' || c == L'\n') break;
                    ++i;
                }
                if (i > ws) hashtags[text.substr(start, i - start)]++;
            }
            };
        auto pushLabels = [&](const std::wstring& labelsStr) {
            size_t i = 0;
            while (i < labelsStr.size()) {
                while (i < labelsStr.size() &&
                    (labelsStr[i] == L' ' || labelsStr[i] == L'\t' ||
                        labelsStr[i] == L'\r' || labelsStr[i] == L'\n')) ++i;
                size_t ws = i;
                while (i < labelsStr.size() &&
                    !(labelsStr[i] == L' ' || labelsStr[i] == L'\t' ||
                        labelsStr[i] == L'\r' || labelsStr[i] == L'\n')) ++i;
                if (i > ws) labels[L"@" + labelsStr.substr(ws, i - ws)]++;
            }
            };
        for (const auto& t : g_tasks) {
            pushHashtag(t.text);
            pushLabels(t.extra1);
        }
        auto toArr = [](const std::map<std::wstring, int>& m) {
            std::vector<std::pair<std::wstring, int>> v(m.begin(), m.end());
            std::sort(v.begin(), v.end(), [](auto& a, auto& b) {
                if (a.second != b.second) return a.second > b.second;
                return a.first < b.first;
                });
            json arr = json::array();
            int limit = 15;
            for (auto& kv : v) {
                if (limit-- <= 0) break;
                json item;
                item["tag"] = W2U8(kv.first);
                item["count"] = kv.second;
                arr.push_back(item);
            }
            return arr;
            };
        json j;
        j["hashtags"] = toArr(hashtags);
        j["labels"] = toArr(labels);
        return j;
    }

    // ---- Notes helpers ----
    static bool ReloadNotesFromDisk() {
        std::vector<Note> local;
        std::vector<NoteFolder> folders;
        std::wstring ts;
        std::vector<Tombstone> deleted;
        std::vector<Tombstone> deletedFolders;
        if (NotesStore_LoadLocalRaw(local, ts, &deleted, &folders, &deletedFolders)) {
            g_notes = std::move(local);
            g_noteFolders = std::move(folders);
            g_deletedNotes = std::move(deleted);
            g_deletedNoteFolders = std::move(deletedFolders);
            return true;
        }
        // Ошибка чтения не должна уничтожать живую рабочую копию заметок.
        return false;
    }

    // Снимок заметок (тексты, папки и надгробия) в SQLite.
    // Возвращает результат записи (нужен для NOTE_SAVE_RESULT).
    static bool SaveNotesToDisk() {
        return NotesStore_SaveLocalRaw(g_notes, g_noteFolders,
            g_deletedNotes, g_deletedNoteFolders, NotesStore_MakeId());
    }

    static void ReplyNoteText(const std::wstring& id, const std::wstring& text,
        const std::wstring& modified = L"")
    {
        json j;
        j["type"] = "NOTE_TEXT";
        j["payload"]["id"] = W2U8(id);
        j["payload"]["text"] = W2U8(text);
        // Поколение заметки: окно может сверять без лишних сохранений.
        if (!modified.empty()) j["payload"]["modified"] = W2U8(modified);
        // Позиция прокрутки в режиме просмотра (локальная активность «Обзор»).
        int scrollPos = 0;
        int scrollMax = 0;
        NoteActivityInfo activity;
        if (SqlStore::NoteActivity_Get(id, activity)) {
            scrollPos = activity.scrollPos;
            scrollMax = activity.scrollMax;
        }
        j["payload"]["scrollPos"] = scrollPos;
        j["payload"]["scrollMax"] = scrollMax;
        Reply(j);
    }

    // ---- Note folders helpers ----
    static NoteFolder* FindNoteFolder(const std::wstring& id) {
        if (id.empty()) return nullptr;
        for (auto& f : g_noteFolders) {
            if (f.id == id) return &f;
        }
        return nullptr;
    }

    static std::wstring TrimFolderName(const std::wstring& raw) {
        const size_t b = raw.find_first_not_of(L" \t\r\n");
        if (b == std::wstring::npos) return L"";
        const size_t e = raw.find_last_not_of(L" \t\r\n");
        return raw.substr(b, e - b + 1);
    }

    static std::wstring NormalizeFolderColor(const std::wstring& raw) {
        std::wstring c = raw;
        if (!c.empty() && c[0] == L'#') c.erase(0, 1);
        for (auto& ch : c) {
            if (ch >= L'a' && ch <= L'f') ch = (wchar_t)(ch - L'a' + L'A');
            else if ((ch >= L'A' && ch <= L'F') || (ch >= L'0' && ch <= L'9')) { /* ok */ }
            else return L"4F8C75";
        }
        return c.size() == 6 ? c : L"4F8C75";
    }

    static bool IsFolderParentForbidden(const std::wstring& folderId,
        const std::wstring& newParent)
    {
        // true — newParent является самой папкой или её потомком.
        std::wstring cur = newParent;
        for (int guard = 0; guard < 256 && !cur.empty(); ++guard) {
            if (cur == folderId) return true;
            NoteFolder* f = FindNoteFolder(cur);
            if (!f) return false;
            cur = f->parentId;
        }
        return false;
    }

    static bool FolderHasChildren(const std::wstring& folderId) {
        for (const auto& f : g_noteFolders) {
            if (f.parentId == folderId) return true;
        }
        return false;
    }

    static void AddFolderTombstone(const std::wstring& id,
        const std::wstring& modified)
    {
        for (auto& t : g_deletedNoteFolders) {
            if (t.id == id) {
                if (modified > t.modified) t.modified = modified;
                return;
            }
        }
        g_deletedNoteFolders.push_back(Tombstone{ id, modified });
    }

    static void RemoveFolderLocal(const std::wstring& id) {
        g_noteFolders.erase(std::remove_if(g_noteFolders.begin(), g_noteFolders.end(),
            [&](const NoteFolder& f) { return f.id == id; }),
            g_noteFolders.end());
    }

    static std::wstring NotesSaveErrorText() {
        return Tr(L"lng_failed_save_notes_local_storage");
    }

    static void RequestNotesSyncAfterMutation(bool notesChanged) {
        if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured()) {
            App_ServerSyncAsync();
        }
        (void)notesChanged;   // оффлайн: данные уже в SQLite
    }

    static std::wstring MakeUniqueFolderId() {
        for (int i = 0; i < 100; ++i) {
            std::wstring id = NotesStore_MakeEntityId();
            if (!FindNoteFolder(id)) return id;
        }
        return NotesStore_MakeEntityId();
    }

    // Файлы «Обмена» ходят ТОЛЬКО на собственный сервер Taskas.
    // ServerSync::IsConfigured() читает глобалы настроек, поэтому вызывается
    // только на главном потоке (в обработчике IPC), а в рабочий поток
    // передаётся готовый снимок кредов.
    static bool IsServerFileMode() {
        return g_syncMode.load() == SyncMode::Server && ServerSync::IsConfigured();
    }

    static void PostProgressToJs(const char* type, uint64_t done, uint64_t total) {
        json j;
        j["type"] = type;
        j["payload"]["done"] = (double)done;
        j["payload"]["total"] = (double)total;
        Reply(j);
    }

    static void ReplyUploadDone(bool ok, const std::wstring& opId,
        const std::wstring& md5, const std::wstring& remoteName,
        const std::wstring& originalName, const std::wstring& error,
        const std::wstring& contentMd5 = L"", bool dedup = false)
    {
        json j;
        j["type"] = "UPLOAD_DONE";
        j["payload"]["ok"] = ok;
        // opId — историческое имя поля, значение — 4-значный код файла.
        j["payload"]["opId"] = W2U8(opId);
        // md5 — хеш строки имени (имя файла на сервере), НЕ содержимого.
        j["payload"]["md5"] = W2U8(md5);
        // contentMd5 — контрольная сумма содержимого (для QR/проверки).
        j["payload"]["contentMd5"] = W2U8(contentMd5);
        j["payload"]["remoteName"] = W2U8(remoteName);
        j["payload"]["originalName"] = W2U8(originalName);
        j["payload"]["error"] = W2U8(error);
        // Сервер уже имел такой файл (dedup) — UI показывает свой статус.
        j["payload"]["dedup"] = dedup;
        Reply(j);
    }

    static void ReplyDownloadDone(bool ok, const std::wstring& savedPath,
        const std::wstring& originalName, const std::wstring& error,
        bool checksumVerified = false, const std::wstring& errorCode = L"",
        const std::wstring& checksumNote = L"", bool canceled = false)
    {
        json j;
        j["type"] = "DOWNLOAD_DONE";
        j["payload"]["ok"] = ok;
        j["payload"]["savedPath"] = W2U8(savedPath);
        j["payload"]["canceled"] = canceled;
        j["payload"]["originalName"] = W2U8(originalName);
        j["payload"]["error"] = W2U8(error);
        // Файл сверен с ETag сервера (sha256). false — сверка
        // невозможна (см. checksumNote) или не совпала (тогда ok=false).
        j["payload"]["checksumVerified"] = checksumVerified;
        // Код ошибки для точных сообщений UI (file_not_found, codes_exhausted,
        // quota_exceeded, payload_too_large, storage_busy, hash_mismatch,
        // size_mismatch, file_missing, offline, not_configured, bad_code, ...).
        if (!errorCode.empty()) j["payload"]["errorCode"] = W2U8(errorCode);
        if (!checksumNote.empty())
            j["payload"]["checksumNote"] = W2U8(checksumNote);
        Reply(j);
    }

    static void ReplyPickedFile(bool ok, const std::wstring& path,
        const std::wstring& name)
    {
        json j;
        j["type"] = "PICKED_FILE";
        j["payload"]["ok"] = ok;
        j["payload"]["path"] = W2U8(path);
        j["payload"]["name"] = W2U8(name);
        Reply(j);
    }

    // ---- выбор пути сохранения на UI-потоке ----
    // Рабочий поток не может корректно показать GetSaveFileNameW: на нём нет
    // COM (нужен STA), а owner-HWND принадлежит UI-потоку. Поэтому рабочий
    // поток просит главный показать диалог и ждёт события.
    //
    // Запрос живёт в shared_ptr: рабочая нить держит свою ссылку, а главному
    // потоку в очередь кладётся копия shared_ptr. Поэтому ни таймаут, ни
    // закрытие окна не дают записи в освобождённую память: обработчик под
    // мьютексом проверяет, что запрос ещё актуален, и только потом пишет
    // результат и сигналит событие (тоже под мьютексом).
    struct SavePathRequest {
        std::wstring originalName;
        std::wstring chosenPath;
        bool         canceled = true;
        bool         abandoned = false;   // рабочий поток уже не ждёт ответа
        HANDLE       done = nullptr;      // закрывается только под mutex
        std::mutex   mutex;
    };

    void HandleDownloadPickPath(LPARAM lParam) {
        auto* holder = reinterpret_cast<std::shared_ptr<SavePathRequest>*>(lParam);
        if (!holder) return;
        std::shared_ptr<SavePathRequest> req = *holder;
        delete holder;
        if (!req) return;

        wchar_t pathBuf[MAX_PATH] = {};
        {
            std::lock_guard<std::mutex> lk(req->mutex);
            if (req->abandoned || !req->done) return;   // ждать уже некому
            wcsncpy_s(pathBuf, MAX_PATH, req->originalName.c_str(), _TRUNCATE);
        }

        OPENFILENAMEW ofn = {};
        ofn.lStructSize = sizeof(ofn);
        ofn.hwndOwner = g_hMainWnd;
        ofn.lpstrFile = pathBuf;
        ofn.nMaxFile = MAX_PATH;
        const std::wstring filter = AllFilesFilter();
        ofn.lpstrFilter = filter.c_str();
        ofn.Flags = OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;
        const std::wstring dlgTitle = Tr(L"lng_save_file");
        ofn.lpstrTitle = dlgTitle.c_str();
        const bool picked = GetSaveFileNameW(&ofn) != FALSE;

        std::lock_guard<std::mutex> lk(req->mutex);
        // Пока показывали диалог, рабочий поток мог сдаться по таймауту или
        // закрытию окна: тогда handle уже закрыт, сигналить нельзя.
        if (req->abandoned || !req->done) return;
        if (picked) {
            req->chosenPath = pathBuf;
            req->canceled = false;
        }
        else {
            req->canceled = true;
        }
        SetEvent(req->done);
    }

    static bool RequestSavePathOnMainThread(const std::wstring& originalName,
        std::wstring& outPath)
    {
        outPath.clear();
        HWND mainWnd = g_hMainWnd;
        if (!mainWnd || !IsWindow(mainWnd)) return false;

        auto req = std::make_shared<SavePathRequest>();
        req->originalName = originalName;
        req->done = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!req->done) return false;
        auto* holder = new (std::nothrow) std::shared_ptr<SavePathRequest>(req);
        if (!holder) {
            CloseHandle(req->done);
            req->done = nullptr;
            return false;
        }
        if (!PostMessageW(mainWnd, WM_APP_DOWNLOAD_PICK_PATH, 0, (LPARAM)holder)) {
            delete holder;
            CloseHandle(req->done);
            req->done = nullptr;
            return false;
        }
        // Ждём ответа главного потока, периодически проверяя, что окно живо
        // (иначе при выходе из приложения поток ждал бы вечно).
        bool answered = false;
        for (int i = 0; i < 600 && !answered; ++i) {   // ~5 минут
            DWORD w = WaitForSingleObject(req->done, 500);
            if (w == WAIT_OBJECT_0) answered = true;
            else if (!IsWindow(mainWnd)) break;
        }

        std::lock_guard<std::mutex> lk(req->mutex);
        bool ok = false;
        if (answered) {
            ok = !req->canceled && !req->chosenPath.empty();
            if (ok) outPath = req->chosenPath;
        }
        else {
            // Таймаут/окно закрыто: обработчик (если ещё не дошёл) увидит флаг
            // и не станет писать в запрос/сигналить закрытый handle.
            req->abandoned = true;
        }
        if (req->done) {
            CloseHandle(req->done);
            req->done = nullptr;
        }
        return ok;
    }

    static void HandleUploadOnBackground(std::wstring path, std::wstring originalName,
        taskas_server::Config serverCfg)
    {
        std::atomic<uint64_t> lastTick{ 0 };
        auto progressCb = [&](uint64_t done, uint64_t total) -> bool {
            if (g_uploadCancel.load()) return false;
            auto now = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
            auto prev = lastTick.load();
            if (now - prev >= 100 || (total > 0 && done >= total)) {
                lastTick = now;
                PostProgressToJs("UPLOAD_PROGRESS", done, total);
            }
            return true;
            };
        // Файл уходит на свой сервер (prepare → chunk → commit).
        // Креды — снимок, сделанный на главном потоке; фон глобалы
        // настроек не читает.
        auto r = ServerFiles::UploadFile(serverCfg, path, originalName,
            progressCb, &g_uploadCancel);
        if (r.ok) {
            // Локально храним только метаданные файла (не содержимое).
            WIN32_FILE_ATTRIBUTE_DATA fad{};
            long long size = 0;
            if (GetFileAttributesExW(path.c_str(), GetFileExInfoStandard, &fad)) {
                size = (long long)(((ULONGLONG)fad.nFileSizeHigh << 32) |
                    fad.nFileSizeLow);
            }
            SqlStore::SaveFileMeta(r.code, r.remoteName.empty()
                ? r.originalName : r.remoteName, L"", size, r.sha256);
        }
        // opId = ТОЛЬКО 4-значный код файла (32-hex ID не используется).
        ReplyUploadDone(r.ok, r.code, r.nameMd5, r.remoteName,
            r.originalName, r.error, r.contentMd5, r.dedup);
    }

    static void HandleDownloadOnBackground(std::wstring code,
        taskas_server::Config serverCfg)
    {
        std::atomic<uint64_t> lastTick{ 0 };
        auto progressCb = [&](uint64_t done, uint64_t total) -> bool {
            if (g_downloadCancel.load()) return false;
            auto now = std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now().time_since_epoch()).count();
            auto prev = lastTick.load();
            if (now - prev >= 100 || (total > 0 && done >= total)) {
                lastTick = now;
                PostProgressToJs("DOWNLOAD_PROGRESS", done, total);
            }
            return true;
            };
        auto pickPath = [](const std::wstring& suggested,
            std::wstring& outPath) -> bool {
                return RequestSavePathOnMainThread(suggested, outPath);
            };
        // Файл качается с сервера Taskas по 4-значному коду.
        auto r = ServerFiles::DownloadById(serverCfg, code, pickPath,
            progressCb, &g_downloadCancel);
        if (r.ok && !r.savedPath.empty()) {
            // Сохраняем метаданные (имя/размер/контрольная сумма), самого
            // содержимого в БД нет — оно лежит на диске пользователя.
            const ULONGLONG size = [&]() -> ULONGLONG {
                WIN32_FILE_ATTRIBUTE_DATA fad{};
                if (GetFileAttributesExW(r.savedPath.c_str(),
                    GetFileExInfoStandard, &fad)) {
                    return ((ULONGLONG)fad.nFileSizeHigh << 32) | fad.nFileSizeLow;
                }
                return 0;
                }();
            SqlStore::SaveFileMeta(code, r.originalName, L"",
                (long long)size, L"");
        }
        ReplyDownloadDone(r.ok, r.savedPath, r.originalName, r.error,
            r.checksumVerified, r.errorCode, r.checksumNote, r.canceled);
    }

    // ---- Main handler ----
    void HandleOnMainThread(std::string* pJsonUtf8) {
        if (!pJsonUtf8) return;
        std::string s = std::move(*pJsonUtf8);
        delete pJsonUtf8;

        json j;
        try { j = json::parse(s); }
        catch (...) {
            OutputDebugStringW(L"[Ipc] JSON parse error\n");
            return;
        }
        if (!j.is_object()) {
            OutputDebugStringW(L"[Ipc] JSON is not an object\n");
            ReplyError("invalid ipc message");
            return;
        }

        try {
        std::string type = j.value("type", std::string{});
        OutputDebugStringA(("[Ipc] main-thread: " + type + "\n").c_str());

        // Кастомная шапка окна: кнопки и перетаскивание.
        if (type == "WINDOW_MINIMIZE") {
            if (g_hMainWnd) ShowWindow(g_hMainWnd, SW_MINIMIZE);
            return;
        }
        if (type == "WINDOW_TOGGLE_MAXIMIZE") {
            if (g_hMainWnd) {
                ShowWindow(g_hMainWnd,
                    IsZoomed(g_hMainWnd) ? SW_RESTORE : SW_MAXIMIZE);
            }
            return;
        }
        if (type == "WINDOW_CLOSE") {
            if (g_hMainWnd) PostMessageW(g_hMainWnd, WM_CLOSE, 0, 0);
            return;
        }
        if (type == "WINDOW_DRAG") {
            if (g_hMainWnd) {
                ReleaseCapture();
                SendMessageW(g_hMainWnd, WM_NCLBUTTONDOWN, HTCAPTION, 0);
            }
            return;
        }
        if (type == "WINDOW_GET_STATE") {
            json jw;
            jw["type"] = "WINDOW_STATE";
            jw["payload"]["maximized"] =
                (g_hMainWnd && IsZoomed(g_hMainWnd)) ? true : false;
            Reply(jw);
            return;
        }

        if (type == "PING") {
            json reply;
            reply["type"] = "PONG";
            reply["payload"] = "hello";
            Reply(reply);
            return;
        }
        if (type == "COPY_QR_IMAGE") {
            std::string dataUrl;
            if (j.contains("payload") && j["payload"].contains("dataUrl") &&
                j["payload"]["dataUrl"].is_string()) {
                dataUrl = j["payload"]["dataUrl"].get<std::string>();
            }
            bool ok = CopyQrImageToClipboard(dataUrl);
            json reply;
            reply["type"] = "COPY_QR_IMAGE_RESULT";
            reply["payload"]["ok"] = ok;
            Reply(reply);
            return;
        }
        if (type == "GET_TASKS") {
            ReplyTasks("TASKS");
            return;
        }
        if (type == "SAVE_TASK") {
            if (!j.contains("payload") || !j["payload"].contains("task")) {
                ReplyError("SAVE_TASK: missing payload.task"); return;
            }
            Task incoming;
            if (!JsonToTask(j["payload"]["task"], incoming)) {
                ReplyError("SAVE_TASK: invalid task"); return;
            }
            // Валидация id (как у сервера: ≤64 симв., без path-traversal)
            // и лимит на текст. Иначе задача с id вида "..\..\x" сохранялась
            // локально, но молча отбрасывалась при push (IsValidEntityId).
            if (!IsValidClientEntityId(incoming.id)) {
                ReplyError(W2U8(Tr(L"lng_save_task_invalid_task_id_latin_letters_digits")));
                return;
            }
            // Лимиты полей — Unicode code points; сверх лимита — отказ без
            // изменения текста и без молчаливого усечения.
            if (CodePointCountW(incoming.text) > kMaxTaskTextCodePoints ||
                CodePointCountW(incoming.extra1) > kMaxShortFieldCodePoints ||
                CodePointCountW(incoming.extra2) > kMaxShortFieldCodePoints ||
                CodePointCountW(incoming.extra3) > kMaxShortFieldCodePoints ||
                CodePointCountW(incoming.extra4) > kMaxShortFieldCodePoints ||
                CodePointCountW(incoming.extra5) > kMaxShortFieldCodePoints) {
                ReplyError(W2U8(Tr(L"lng_size_limit_exceeded")));
                return;
            }
            // Отметка времени изменения: нужна для per-item слияния задач.
            // NotesStore_MakeId даёт миллисекунды — точнее, чем секундное
            // разрешение, и одинаково на всех устройствах.
            incoming.modified = NotesStore_MakeId();
            bool found = false;
            Task oldTask;
            for (auto& t : g_tasks) {
                if (t.id == incoming.id) { oldTask = t; t = incoming; found = true; break; }
            }
            if (!found) g_tasks.push_back(incoming);
            SortTasks();
            // Изменение всегда попадает в outbox (SQLite) — даже в оффлайне,
            // чтобы при включении сервера уехало только изменённое.
            const bool wasDirty = ServerSync::IsTaskDirty(incoming.id);
            ServerSync::MarkTaskDirty(incoming.id);
            if (!SqlStore::SaveTasks(g_tasks, g_deletedTasks)) {
                if (found) {
                    for (auto& t : g_tasks) if (t.id == incoming.id) { t = oldTask; break; }
                }
                else {
                    g_tasks.erase(std::remove_if(g_tasks.begin(), g_tasks.end(),
                        [&](const Task& t) { return t.id == incoming.id; }), g_tasks.end());
                }
                if (!wasDirty) ServerSync::UnmarkTaskDirty(incoming.id);
                SortTasks();
                ReplyError(W2U8(Tr(L"lng_failed_save")));
                NotifyTasksChanged();
                return;
            }
            App_ResetAutoSaveCounter();
            NotifyTasksChanged();
            if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured())
                App_ServerSyncAsync();
            return;
        }
        if (type == "DELETE_TASK") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError("DELETE_TASK: missing payload.id"); return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            if (id.empty()) { ReplyError("DELETE_TASK: empty id"); return; }
            // Ставим надгробие, чтобы удаление доехало до других устройств
            // и задача не «воскресла» из старой копии на сервере.
            const bool wasDirty = ServerSync::IsTaskDirty(id);
            MarkTaskDeleted(id);
            SortTasks();
            if (!SqlStore::SaveTasks(g_tasks, g_deletedTasks)) {
                SqlStore::LoadTasksIntoMemory();
                SortTasks();
                if (!wasDirty) ServerSync::UnmarkTaskDirty(id);
                ReplyError(W2U8(Tr(L"lng_failed_save")));
                NotifyTasksChanged();
                return;
            }
            App_ResetAutoSaveCounter();
            // Надгробие сохранено — пометка для отправки на сервер.
            ServerSync::MarkTaskDirty(id);
            NotifyTasksChanged();
            if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured())
                App_ServerSyncAsync();
            return;
        }
        if (type == "GET_SETTINGS") { ReplySettings(); return; }
        if (type == "GET_MARKDOWN_EXTRAS") { ReplyMarkdownExtras(); return; }
        if (type == "SAVE_SETTINGS") {
            if (!j.contains("payload")) { ReplyError("SAVE_SETTINGS: no payload"); return; }
            const auto& p = j["payload"];
            bool oldHide = g_hideCompleted;
            SyncMode oldSync = g_syncMode;
            std::wstring oldServerUrl = g_serverUrl;
            std::wstring oldServerLogin = g_serverLogin;
            std::wstring oldServerPassword = g_serverPassword;
            std::wstring oldThemeName = ThemeStore::CurrentThemeName();
            const std::wstring oldQuickSearch = g_tasksQuickSearch;

            if (p.contains("system") && p["system"].is_object()) {
                const auto& sys = p["system"];
                if (sys.contains("autoSaveMinutes"))
                    g_autoSaveMinutes = sys.value("autoSaveMinutes", g_autoSaveMinutes);
                if (sys.contains("saveOnExit"))
                    g_saveOnExit = sys.value("saveOnExit", g_saveOnExit);
                if (sys.contains("hideCompleted"))
                    g_hideCompleted = sys.value("hideCompleted", g_hideCompleted);
                if (sys.contains("sync")) {
                    int raw = sys.value("sync", (int)g_syncMode.load());
                    g_syncMode = (SyncMode)SyncMode_Clamp(raw);
                }
            }
            if (p.contains("tasks") && p["tasks"].is_object()) {
                const auto& tasks = p["tasks"];
                if (tasks.contains("quickSearch") && tasks["quickSearch"].is_string())
                    g_tasksQuickSearch = U82W(tasks.value("quickSearch", std::string{}));
                // Локальные настройки представления задач: только bool/int,
                // в серверной синхронизации участия не принимают.
                if (tasks.contains("boardColumns") && tasks["boardColumns"].is_object()) {
                    const auto& b = tasks["boardColumns"];
                    if (b.contains("overdue") && b["overdue"].is_boolean())
                        g_tasksBoardOverdue = b["overdue"].get<bool>();
                    if (b.contains("today") && b["today"].is_boolean())
                        g_tasksBoardToday = b["today"].get<bool>();
                    if (b.contains("tomorrow") && b["tomorrow"].is_boolean())
                        g_tasksBoardTomorrow = b["tomorrow"].get<bool>();
                    if (b.contains("later") && b["later"].is_boolean())
                        g_tasksBoardLater = b["later"].get<bool>();
                    if (b.contains("none") && b["none"].is_boolean())
                        g_tasksBoardNone = b["none"].get<bool>();
                }
                if (tasks.contains("scale") && tasks["scale"].is_number_integer()) {
                    const int scale = tasks["scale"].get<int>();
                    g_tasksScalePercent = scale < 50 ? 50 : (scale > 150 ? 150 : scale);
                }
                if (tasks.contains("boardFixedWidth") && tasks["boardFixedWidth"].is_object()) {
                    const auto& fw = tasks["boardFixedWidth"];
                    if (fw.contains("enabled") && fw["enabled"].is_boolean())
                        g_tasksBoardFixedWidth = fw["enabled"].get<bool>();
                    if (fw.contains("width") && fw["width"].is_number_integer()) {
                        const int width = fw["width"].get<int>();
                        g_tasksBoardFixedWidthPx = width < 400 ? 400 : (width > 1500 ? 1500 : width);
                    }
                }
                if (tasks.contains("customColumns") && tasks["customColumns"].is_array()) {
                    json sanitized = json::array();
                    for (const auto& item : tasks["customColumns"]) {
                        if (!item.is_object()) continue;
                        std::wstring query;
                        if (item.contains("query") && item["query"].is_string())
                            query = TrimWs(U82W(item["query"].get<std::string>()));
                        if (query.empty()) continue;
                        // Ограничиваем длину, чтобы локальные настройки не росли
                        // бесконечно; UI использует те же разумные пределы.
                        if (query.size() > 200) query.resize(200);
                        std::wstring id;
                        if (item.contains("id") && item["id"].is_string())
                            id = TrimWs(U82W(item["id"].get<std::string>()));
                        if (id.size() > 80) id.resize(80);
                        if (id.empty()) id = L"custom-" + std::to_wstring(sanitized.size() + 1);
                        std::string color = "#6E9C7F";
                        if (item.contains("color") && item["color"].is_string()) {
                            const std::string candidate = item["color"].get<std::string>();
                            bool ok = candidate.size() == 7 && candidate[0] == '#';
                            for (size_t i = 1; ok && i < candidate.size(); ++i) {
                                const char c = candidate[i];
                                ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                            }
                            if (ok) color = candidate;
                        }
                        json outItem;
                        outItem["id"] = W2U8(id);
                        outItem["query"] = W2U8(query);
                        outItem["color"] = color;
                        sanitized.push_back(outItem);
                    }
                    g_tasksBoardCustomColumns = U82W(sanitized.dump());
                }
            }
            if (p.contains("markdown") && p["markdown"].is_object()) {
                const auto& md = p["markdown"];
                if (md.contains("CssFiles"))
                    g_markdownCssFiles = U82W(md.value("CssFiles", std::string{}));
                if (md.contains("JsFiles"))
                    g_markdownJsFiles = U82W(md.value("JsFiles", std::string{}));
                // Разрешение исполнять JS-файлы: принимаем только явный bool.
                if (md.contains("JsEnabled") && md["JsEnabled"].is_boolean())
                    g_markdownJsEnabled = md["JsEnabled"].get<bool>();
            }
            // Сервер Taskas: поля принимаем только если они пришли, иначе
            // сохраняем текущие значения. base_rev сервера UI не присылает —
            // им владеет движок синхронизации (sync_state).
            if (p.contains("server") && p["server"].is_object()) {
                const auto& srv = p["server"];
                if (srv.contains("url"))
                    g_serverUrl = U82W(srv.value("url", std::string{}));
                if (srv.contains("login"))
                    g_serverLogin = U82W(srv.value("login", std::string{}));
                // Пароль: пустой или отсутствующий означает «не менять».
                // UI не знает текущий пароль (в SETTINGS уходит только
                // passwordSet), поэтому иначе он затирался бы при каждом
                // сохранении настроек.
                if (srv.contains("password") && srv["password"].is_string()) {
                    const std::wstring newPassword =
                        U82W(srv.value("password", std::string{}));
                    if (!newPassword.empty()) g_serverPassword = newPassword;
                }
            }
            if (p.contains("themes") && p["themes"].is_object()) {
                const auto& th = p["themes"];
                std::wstring newName = U82W(th.value("current", std::string{}));
                if (!newName.empty() && newName != ThemeStore::CurrentThemeName()) {
                    ThemeStore::SetCurrentTheme(newName);
                }
            }
            // Язык интерфейса: принимаем только код из списка доступных словарей.
            // При отсутствии файла Lang_Set откатывается на ru — сохраняем
            // фактический язык (Lang_CurrentCode), а не запрошенный.
            // Служебный "\debug" не сохраняется: он только переключает режим
            // показа lng_* ключей, g_language/language.current остаются прежними.
            const std::wstring oldLanguage = g_language;
            const bool oldDebug = Lang_IsDebug();
            if (p.contains("language") && p["language"].is_object()) {
                const auto& lg = p["language"];
                if (lg.contains("code") && lg["code"].is_string()) {
                    const std::wstring code =
                        TrimWs(U82W(lg.value("code", std::string{})));
                    if (code == L"debug") {
                        Lang_SetDebug(true);
                    }
                    else if (!code.empty()) {
                        if (Lang_IsDebug()) Lang_SetDebug(false);
                        if (code != g_language) {
                            std::wstring langErr;
                            if (!Lang_Set(code, langErr) && !langErr.empty()) {
                                OutputDebugStringW((L"[Ipc] language '" + code +
                                    L"': " + langErr + L"\n").c_str());
                            }
                            g_language = Lang_CurrentCode();
                        }
                    }
                }
            }

            const bool quickSearchChanged = (g_tasksQuickSearch != oldQuickSearch);
            if (quickSearchChanged) g_tasksQuickSearchModified = NotesStore_MakeId();
            const bool serverChanged =
                (oldServerUrl != g_serverUrl) ||
                (oldServerLogin != g_serverLogin) ||
                (oldServerPassword != g_serverPassword);
            AppSettings_Save();
            if (serverChanged) App_OnServerCredentialsChanged();

            // quick_search — синхронизируемая настройка (setting/quick_search).
            // При реальном изменении помечаем dirty (SQLite outbox, переживает
            // перезапуск): в серверном режиме сразу запускаем цикл sync.
            // Оффлайн-пометка уйдёт при первом серверном синке.
            if (quickSearchChanged) {
                ServerSync::MarkSettingsDirty();
                if (g_syncMode == SyncMode::Server) App_ServerSyncAsync();
            }

            bool syncChanged = (oldSync != g_syncMode);
            bool themeChanged = (oldThemeName != ThemeStore::CurrentThemeName());
            bool languageChanged = (oldLanguage != g_language) ||
                (oldDebug != Lang_IsDebug());

            if (syncChanged || (g_syncMode == SyncMode::Server && serverChanged)) {
                // Смена режима/кредов сервера: перезапускаем серверный цикл
                // (или просто сбрасываем статус в оффлайне).
                App_BroadcastModeChanged();
                NotifyTasksChanged();
            }

            if (oldHide != g_hideCompleted) {
                // Скрытие выполненных реализовано в React-сторе.
            }

            // hot-reload: перечитать папку тем (могли добавить/изменить файлы)
            {
                std::wstring err;
                ThemeStore::ReloadAndApply(ThemeStore::CurrentThemeName(), err);
            }

            ReplySettings();

            if (themeChanged) {
                App_BroadcastThemeChanged();
                ReplyTheme();
            }
            if (languageChanged) {
                // Обновляем UI и все открытые окна заметок без перезапуска.
                NotifyLangChanged();
            }
            return;
        }
        if (type == "GET_TAGS_FOR_DIALOG") {
            json reply;
            reply["type"] = "TAGS_FOR_DIALOG";
            reply["payload"] = BuildTagsForDialog();
            Reply(reply);
            return;
        }
        if (type == "GET_NOTES") {
            if (!ReloadNotesFromDisk()) {
                ReplyError(W2U8(Tr(L"lng_failed_load_notes")), "notes");
            }
            ReplyNotes("NOTES");
            return;
        }
        if (type == "GET_CANVASES") {
            ReplyCanvases("CANVASES");
            return;
        }
        if (type == "SAVE_CANVAS") {
            if (!j.contains("payload") || !j["payload"].contains("canvas") ||
                !j["payload"]["canvas"].is_object())
            {
                ReplyError("SAVE_CANVAS: missing payload.canvas", "canvas_save");
                return;
            }
            const auto& c = j["payload"]["canvas"];
            if (!c.contains("id") || !c["id"].is_string() ||
                !c.contains("data") || !c["data"].is_string())
            {
                ReplyError(W2U8(Tr(L"lng_failed_save")), "canvas_save");
                return;
            }
            const std::wstring id = U82W(c.value("id", std::string{}));
            if (!IsValidClientEntityId(id)) {
                ReplyError(W2U8(Tr(L"lng_invalid_identifier")), "canvas_save");
                return;
            }
            std::wstring title = U82W(c.value("title", std::string{}));
            if (CodePointCountW(title) > kMaxShortFieldCodePoints) {
                ReplyError(W2U8(Tr(L"lng_size_limit_exceeded")), "canvas_save", id);
                return;
            }
            const std::wstring data = U82W(c.value("data", std::string{}));

            Canvas* existing = nullptr;
            for (auto& item : g_canvases) {
                if (item.id == id) { existing = &item; break; }
            }
            if (existing && existing->title == title && existing->data == data) {
                // UI может прислать тот же снимок при переключении вкладки —
                // не двигаем modified, rev и outbox без реального изменения.
                ReplyCanvases("CANVASES_UPDATED");
                return;
            }
            Canvas old;
            const bool had = existing != nullptr;
            if (had) old = *existing;
            if (existing) {
                existing->title = title;
                existing->data = data;
                existing->modified = NotesStore_MakeId();
            }
            else {
                Canvas cnew;
                cnew.id = id;
                cnew.title = title;
                cnew.data = data;
                cnew.modified = NotesStore_MakeId();
                g_canvases.push_back(std::move(cnew));
            }
            if (!SqlStore::SaveCanvases(g_canvases, g_deletedCanvases)) {
                if (had) {
                    for (auto& item : g_canvases) {
                        if (item.id == id) { item = old; break; }
                    }
                }
                else {
                    g_canvases.erase(
                        std::remove_if(g_canvases.begin(), g_canvases.end(),
                            [&](const Canvas& item) { return item.id == id; }),
                        g_canvases.end());
                }
                ReplyError(W2U8(Tr(L"lng_failed_save")), "canvas_save", id);
                return;
            }
            if (W2U8(data).size() > kServerMaxCanvasBytes) {
                App_SetStatus(Tr(L"lng_canvas_size_limit_exceeded_4_mib"), false);
            }
            ServerSync::MarkCanvasDirty(id);
            if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured()) {
                App_ServerSyncAsync();
            }
            ReplyCanvases("CANVASES_UPDATED");
            return;
        }
        if (type == "DELETE_CANVAS") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError("DELETE_CANVAS: missing payload.id", "canvas_delete");
                return;
            }
            const std::wstring id = U82W(j["payload"].value("id", std::string{}));
            if (!IsValidClientEntityId(id)) {
                ReplyError(W2U8(Tr(L"lng_invalid_identifier")), "canvas_delete");
                return;
            }
            MarkCanvasDeleted(id);
            if (!SqlStore::SaveCanvases(g_canvases, g_deletedCanvases)) {
                CanvasStore_LoadLocal();
                ReplyError(W2U8(Tr(L"lng_failed_save")), "canvas_delete", id);
                return;
            }
            ServerSync::MarkCanvasDirty(id);
            if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured()) {
                App_ServerSyncAsync();
            }
            ReplyCanvases("CANVASES_UPDATED");
            return;
        }
        if (type == "GET_NOTE_TEXT") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError(W2U8(Tr(L"lng_failed_load_note_text")), "note_text"); return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            if (id.empty()) { ReplyError(W2U8(Tr(L"lng_invalid_note_id_2")), "note_text"); return; }
            if (!NotesStore_IsValidId(id)) {
                ReplyError(W2U8(Tr(L"lng_invalid_note_id_2")), "note_text", id); return;
            }
            // Текст хранится в памяти (SQLite), отдельных .md нет.
            std::wstring text;
            NotesStore_GetLocalText(id, text);
            ReplyNoteText(id, text, NoteModifiedById(id));
            return;
        }
        if (type == "OPEN_NOTE_WINDOW") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError("OPEN_NOTE_WINDOW: missing id", "note_window"); return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring title = U82W(j["payload"].value("title", std::string{}));
            if (id.empty()) { ReplyError("OPEN_NOTE_WINDOW: empty id", "note_window"); return; }
            if (!NotesStore_IsValidId(id)) {
                ReplyError("OPEN_NOTE_WINDOW: invalid id", "note_window", id); return;
            }
            // Окно заметки открывается и для отсутствующей в памяти заметки:
            // заголовок берётся из списка, текст приходит из SQLite.
            // Локальная активность «Обзор»: открытие увеличивает view_count;
            // ошибка записи не мешает открытию окна (только debug-лог).
            if (!SqlStore::NoteActivity_RecordOpen(id, NowUnixMs())) {
                OutputDebugStringW((L"[Ipc] note_activity open failed: " +
                    SqlStore::LastError() + L"\n").c_str());
            }
            NativeNoteWindow_Open(g_hMainWnd, id, title);
            return;
        }
        if (type == "OPEN_TAG_SEARCH") {
            if (!j.contains("payload") || !j["payload"].is_object()) return;
            const std::wstring tag = U82W(j["payload"].value("tag", std::string{}));
            NativeNoteWindow_OpenTagSearch(g_hMainWnd, tag);
            return;
        }
        if (type == "PREWARM_NOTE_WINDOW") {
            // Подсказка от UI: заранее поднять скрытое окно заметки, пока
            // пользователь выбирает заметку в списке. Ошибки не критичны.
            if (!j.contains("payload") || !j["payload"].is_object()) return;
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring title = U82W(j["payload"].value("title", std::string{}));
            if (id.empty() || !NotesStore_IsValidId(id)) return;
            NativeNoteWindow_Prewarm(g_hMainWnd, id, title);
            return;
        }
        if (type == "NOTE_SCROLL") {
            // Прокрутка в режиме просмотра: обновляем локальную активность
            // без инкремента view_count. Ответ не нужен, ошибки — в debug-лог.
            if (!j.contains("payload") || !j["payload"].is_object()) {
                ReplyError("NOTE_SCROLL: missing payload", "note_scroll"); return;
            }
            const auto& p = j["payload"];
            const std::wstring id = (p.contains("id") && p["id"].is_string())
                ? U82W(p["id"].get<std::string>()) : std::wstring();
            if (id.empty() || !NotesStore_IsValidId(id)) {
                ReplyError("NOTE_SCROLL: invalid id", "note_scroll", id); return;
            }
            int pos = 0;
            int maxPos = 0;
            if (p.contains("pos") && p["pos"].is_number_integer())
                pos = p["pos"].get<int>();
            if (p.contains("max") && p["max"].is_number_integer())
                maxPos = p["max"].get<int>();
            if (pos < 0) pos = 0;
            if (maxPos < 0) maxPos = 0;
            if (!SqlStore::NoteActivity_UpdateScroll(id, pos, maxPos)) {
                OutputDebugStringW((L"[Ipc] note_activity scroll failed: " +
                    SqlStore::LastError() + L"\n").c_str());
            }
            return;
        }
        if (type == "GET_NOTE_ACTIVITY") {
            // «Обзор» заметок: последняя открытая, история и частые.
            // UI сам сопоставляет id с живыми заметками/папками.
            auto activityJson = [](const NoteActivityInfo& a) {
                json r;
                r["id"] = W2U8(a.noteId);
                r["openedAt"] = a.openedAt;
                r["viewCount"] = a.viewCount;
                r["scrollPos"] = a.scrollPos;
                r["scrollMax"] = a.scrollMax;
                return r;
                };
            json reply;
            reply["type"] = "NOTE_ACTIVITY";
            NoteActivityInfo last;
            if (SqlStore::NoteActivity_Last(last))
                reply["payload"]["last"] = activityJson(last);
            else
                reply["payload"]["last"] = nullptr;
            std::vector<NoteActivityInfo> history, frequent;
            SqlStore::NoteActivity_History(25, history);
            SqlStore::NoteActivity_Frequent(25, frequent);
            json historyJson = json::array();
            for (const auto& a : history) historyJson.push_back(activityJson(a));
            json frequentJson = json::array();
            for (const auto& a : frequent) frequentJson.push_back(activityJson(a));
            reply["payload"]["history"] = historyJson;
            reply["payload"]["frequent"] = frequentJson;
            Reply(reply);
            return;
        }
        if (type == "SAVE_NOTE_TEXT") {
            if (!j.contains("payload") ||
                !j["payload"].contains("id") ||
                !j["payload"].contains("text"))
            {
                ReplyError(W2U8(Tr(L"lng_failed_save_note_no_text")), "note_save");
                ReplyNoteSaveResult(L"", false, false, Tr(L"lng_failed_save_note_no_text"));
                return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring title = U82W(j["payload"].value("title", std::string{}));
            std::wstring text = U82W(j["payload"].value("text", std::string{}));
            if (CodePointCountW(title) > kMaxShortFieldCodePoints) {
                ReplyError(W2U8(Tr(L"lng_size_limit_exceeded")), "note_save");
                ReplyNoteSaveResult(L"", false, false, Tr(L"lng_size_limit_exceeded"));
                return;
            }
            if (id.empty()) {
                ReplyError(W2U8(Tr(L"lng_invalid_note_id_2")), "note_save");
                ReplyNoteSaveResult(L"", false, false, Tr(L"lng_invalid_note_id_2"));
                return;
            }
            if (!NotesStore_IsValidId(id)) {
                ReplyError(W2U8(Tr(L"lng_invalid_note_id_2")), "note_save", id);
                ReplyNoteSaveResult(id, false, false, Tr(L"lng_invalid_note_id"));
                return;
            }
            // Метаданные (title/folder/удаление) и текст имеют раздельные
            // timestamp и dirty; неизменённая часть не двигается.
            Note* cur = nullptr;
            for (auto& n : g_notes) {
                if (n.id == id) { cur = &n; break; }
            }
            if (cur && !NoteTextEdit::TextChanged(*cur, text) &&
                !NoteTextEdit::TitleChanged(*cur, title)) {
                OutputDebugStringW(L"[Ipc] SAVE_NOTE_TEXT: unchanged - skipped\n");
                ReplyNoteSaveResult(id, true, false, L"", true, cur->modified);
                return;
            }
            // Снимок для отката: при ошибке записи память обязана совпадать с БД,
            // иначе повторная попытка попадёт в ветку «unchanged» и правка потеряется.
            NoteTextEdit::Backup backup;
            const std::wstring nowTs = NotesStore_MakeId();
            int changed = 0;
            if (cur) {
                backup.existed = true;
                backup.note = *cur;
                changed = NoteTextEdit::Apply(*cur, title, text, nowTs);
            }
            else {
                g_notes.push_back(NoteTextEdit::MakeNew(id, title, text, nowTs));
                changed = 3;
            }
            const std::wstring textTs = (changed & 1) ? nowTs : L"";
            const std::wstring metaTs = (changed & 2) ? nowTs : L"";
            // Сохраняем тексты + надгробия удалений.
            const bool saved = SaveNotesToDisk();
            if (!saved) {
                // Откат состояния в памяти к снимку до правки.
                if (backup.existed) {
                    for (auto& n : g_notes) {
                        if (n.id == id) { NoteTextEdit::Restore(n, backup); break; }
                    }
                }
                else {
                    g_notes.erase(std::remove_if(g_notes.begin(), g_notes.end(),
                        [&](const Note& n) { return n.id == id; }), g_notes.end());
                }
                OutputDebugStringW(L"[Ipc] SAVE_NOTE_TEXT: persist failed - rolled back\n");
            }
            // Предупреждаем, если текст больше серверного лимита (code points).
            if (saved && CodePointCountW(text) > kMaxNoteTextCodePoints) {
                App_SetStatus(Tr(L"lng_note_larger_1_mib_server_accept_text_saved"), false);
                OutputDebugStringW(L"[Ipc] SAVE_NOTE_TEXT: text exceeds server limit\n");
            }
            bool cloudPending = false;
            if (saved) {
                if (!textTs.empty()) ServerSync::MarkNoteTextDirty(id);
                if (!metaTs.empty()) ServerSync::MarkNoteMetaDirty(id);
            }
            if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured()) {
                cloudPending = saved;
                App_ServerSyncAsync();
            }
            // Ответ окну заметки: без NOTE_SAVE_RESULT UI не выходит из
            // состояния «Сохранение...» (латентный разрыв контракта). Здесь
            // unchanged=false: текст/заголовок реально изменились.
            ReplyNoteSaveResult(id, saved, cloudPending,
                saved ? L"" : Tr(L"lng_failed_save_note"),
                false, saved ? (metaTs.empty() ? textTs : metaTs) : L"");
            ReplyNotes("NOTES_UPDATED");
            return;
        }
        if (type == "CREATE_NOTE") {
            if (!j.contains("payload") || !j["payload"].contains("title")) {
                ReplyError("CREATE_NOTE: missing payload.title", "create_note"); return;
            }
            std::wstring title = U82W(j["payload"].value("title", std::string{}));
            if (title.empty()) { ReplyError("CREATE_NOTE: empty title", "create_note"); return; }
            std::wstring folderId = U82W(j["payload"].value("folderId", std::string{}));
            if (!folderId.empty() && !FindNoteFolder(folderId)) folderId.clear();
            if (CodePointCountW(title) > kMaxShortFieldCodePoints) {
                ReplyError(W2U8(Tr(L"lng_size_limit_exceeded")), "create_note");
                return;
            }
            std::wstring id = NotesStore_MakeEntityId();
            if (id.empty()) { ReplyError(W2U8(Tr(L"lng_failed_save")), "create_note"); return; }
            Note n;
            n.id = id;
            n.title = title;
            n.folderId = folderId;
            n.modified = NotesStore_MakeId();
            n.textModified = n.modified;
            n.hasText = true;
            g_notes.push_back(n);
            if (!SaveNotesToDisk()) {
                g_notes.pop_back();
                ReplyError(W2U8(Tr(L"lng_failed_save")), "create_note");
                return;
            }
            ReplyNotes("NOTES_UPDATED");
            ServerSync::MarkNoteDirty(id);
            RequestNotesSyncAfterMutation(true);
            return;
        }
        if (type == "DELETE_NOTE") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError("DELETE_NOTE: missing payload.id", "note_delete"); return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            if (id.empty()) { ReplyError("DELETE_NOTE: empty id", "note_delete"); return; }
            if (!NotesStore_IsValidId(id)) {
                ReplyError("DELETE_NOTE: invalid id", "note_delete", id); return;
            }
            // Удаление через надгробие: заметка пропадает из списка, а факт
            // удаления уезжает на другие устройства и не «воскресает».
            // Если заметка открыта в нативном окне — закрываем его БЕЗ
            // сохранения текста (иначе окно записало бы текст обратно и
            // «воскресило» только что удалённую заметку).
            NativeNoteWindow_CloseByNoteId(id, true);
            MarkNoteDeleted(id);
            if (!SaveNotesToDisk()) {
                NotesStore_LoadLocal();
                ReplyError(W2U8(NotesSaveErrorText()), "note_delete", id);
                ReplyNotes("NOTES_UPDATED");
                return;
            }
            ReplyNotes("NOTES_UPDATED");
            ServerSync::UnmarkNoteTextDirty(id);
            ServerSync::MarkNoteMetaDirty(id);
            RequestNotesSyncAfterMutation(true);
            return;
        }
        if (type == "MOVE_NOTE") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError("MOVE_NOTE: missing payload.id", "note_move"); return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring folderId = U82W(j["payload"].value("folderId", std::string{}));
            if (id.empty() || !NotesStore_IsValidId(id)) {
                ReplyError("MOVE_NOTE: invalid id", "note_move", id); return;
            }
            Note* note = nullptr;
            for (auto& n : g_notes) {
                if (n.id == id) { note = &n; break; }
            }
            if (!note) { ReplyError("MOVE_NOTE: note not found", "note_move", id); return; }
            if (!folderId.empty() && !FindNoteFolder(folderId)) {
                ReplyError("MOVE_NOTE: folder not found", "note_move", id); return;
            }
            std::wstring now = NotesStore_MakeId();
            const std::wstring oldFolder = note->folderId;
            const std::wstring oldModified = note->modified;
            const bool wasDirty = ServerSync::IsNoteMetaDirty(id);
            note->folderId = folderId;
            note->modified = now;
            if (!SaveNotesToDisk()) {
                note->folderId = oldFolder;
                note->modified = oldModified;
                if (!wasDirty) ServerSync::UnmarkNoteMetaDirty(id);
                ReplyError(W2U8(NotesSaveErrorText()), "note_move", id);
                return;
            }
            ServerSync::MarkNoteMetaDirty(id);
            ReplyNotes("NOTES_UPDATED");
            RequestNotesSyncAfterMutation(true);
            return;
        }
        if (type == "CREATE_FOLDER") {
            std::wstring name = TrimFolderName(
                U82W(j["payload"].value("name", std::string{})));
            std::wstring color = NormalizeFolderColor(
                U82W(j["payload"].value("color", std::string{})));
            std::wstring parentId = U82W(j["payload"].value("parentId", std::string{}));
            if (name.empty()) { ReplyError("CREATE_FOLDER: empty name", "folder_create"); return; }
            if (name.size() > 64) { ReplyError("CREATE_FOLDER: name too long", "folder_create"); return; }
            if (!parentId.empty() && !FindNoteFolder(parentId)) {
                ReplyError("CREATE_FOLDER: parent not found", "folder_create"); return;
            }
            NoteFolder f;
            f.id = MakeUniqueFolderId();
            if (f.id.empty()) { ReplyError(W2U8(NotesSaveErrorText()), "folder_create"); return; }
            f.parentId = parentId;
            f.name = name;
            f.color = color;
            f.modified = NotesStore_MakeId();
            g_noteFolders.push_back(f);
            if (!SaveNotesToDisk()) {
                RemoveFolderLocal(f.id);
                ReplyError(W2U8(NotesSaveErrorText()), "folder_create", f.id);
                return;
            }
            ServerSync::MarkFolderDirty(f.id);
            ReplyNotes("NOTES_UPDATED");
            RequestNotesSyncAfterMutation(false);
            return;
        }
        if (type == "RENAME_FOLDER") {
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            NoteFolder* f = FindNoteFolder(id);
            if (!f) { ReplyError("RENAME_FOLDER: folder not found", "folder_rename", id); return; }
            bool changed = false;
            const std::wstring oldName = f->name;
            const std::wstring oldColor = f->color;
            const std::wstring oldModified = f->modified;
            if (j["payload"].contains("name")) {
                std::wstring name = TrimFolderName(
                    U82W(j["payload"].value("name", std::string{})));
                if (name.empty()) { ReplyError("RENAME_FOLDER: empty name", "folder_rename", id); return; }
                if (name.size() > 64) { ReplyError("RENAME_FOLDER: name too long", "folder_rename", id); return; }
                f->name = name;
                changed = true;
            }
            if (j["payload"].contains("color")) {
                f->color = NormalizeFolderColor(
                    U82W(j["payload"].value("color", std::string{})));
                changed = true;
            }
            if (!changed) { ReplyError("RENAME_FOLDER: nothing to change", "folder_rename", id); return; }
            f->modified = NotesStore_MakeId();
            if (!SaveNotesToDisk()) {
                f->name = oldName;
                f->color = oldColor;
                f->modified = oldModified;
                ReplyError(W2U8(NotesSaveErrorText()), "folder_rename", id);
                return;
            }
            ServerSync::MarkFolderDirty(id);
            ReplyNotes("NOTES_UPDATED");
            RequestNotesSyncAfterMutation(false);
            return;
        }
        if (type == "MOVE_FOLDER") {
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring parentId = U82W(j["payload"].value("parentId", std::string{}));
            NoteFolder* f = FindNoteFolder(id);
            if (!f) { ReplyError("MOVE_FOLDER: folder not found", "folder_move", id); return; }
            if (!parentId.empty() && !FindNoteFolder(parentId)) {
                ReplyError("MOVE_FOLDER: parent not found", "folder_move", id); return;
            }
            if (IsFolderParentForbidden(id, parentId)) {
                ReplyError("MOVE_FOLDER: cannot move folder into itself", "folder_move", id);
                return;
            }
            const std::wstring oldParent = f->parentId;
            const std::wstring oldModified = f->modified;
            f->parentId = parentId;
            f->modified = NotesStore_MakeId();
            if (!SaveNotesToDisk()) {
                f->parentId = oldParent;
                f->modified = oldModified;
                ReplyError(W2U8(NotesSaveErrorText()), "folder_move", id);
                return;
            }
            ServerSync::MarkFolderDirty(id);
            ReplyNotes("NOTES_UPDATED");
            RequestNotesSyncAfterMutation(false);
            return;
        }
        if (type == "DELETE_FOLDER") {
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring mode = U82W(j["payload"].value("mode", std::string{}));
            NoteFolder* f = FindNoteFolder(id);
            if (!f) { ReplyError("DELETE_FOLDER: folder not found", "folder_delete", id); return; }
            if (FolderHasChildren(id)) {
                ReplyError(W2U8(Tr(L"lng_folder_nested_subfolders_emptied_continuing")),
                    "folder_delete", id);
                return;
            }
            if (mode != L"delete_notes" && mode != L"move_up") {
                ReplyError("DELETE_FOLDER: invalid mode", "folder_delete", id);
                return;
            }
            const std::wstring parentId = f->parentId;
            const std::wstring now = NotesStore_MakeId();
            std::vector<std::wstring> directNotes;
            for (const auto& n : g_notes) {
                if (n.folderId == id) directNotes.push_back(n.id);
            }
            if (mode == L"delete_notes") {
                for (const auto& noteId : directNotes) {
                    NativeNoteWindow_CloseByNoteId(noteId, true);
                    MarkNoteDeleted(noteId);
                }
            }
            else {
                for (auto& n : g_notes) {
                    if (n.folderId == id) {
                        n.folderId = parentId;
                        n.modified = now;
                    }
                }
            }
            RemoveFolderLocal(id);
            AddFolderTombstone(id, now);
            if (!SaveNotesToDisk()) {
                NotesStore_LoadLocal();
                ReplyError(W2U8(NotesSaveErrorText()), "folder_delete", id);
                ReplyNotes("NOTES_UPDATED");
                return;
            }
            if (mode == L"delete_notes") {
                for (const auto& noteId : directNotes) {
                    ServerSync::UnmarkNoteTextDirty(noteId);
                    ServerSync::MarkNoteMetaDirty(noteId);
                }
            }
            else {
                for (const auto& noteId : directNotes)
                    ServerSync::MarkNoteMetaDirty(noteId);
            }
            ServerSync::MarkFolderDirty(id);
            ReplyNotes("NOTES_UPDATED");
            RequestNotesSyncAfterMutation(true);
            return;
        }
        if (type == "PICK_FILE") {
            wchar_t buf[MAX_PATH] = {};
            OPENFILENAMEW ofn = {};
            ofn.lStructSize = sizeof(ofn);
            ofn.hwndOwner = g_hMainWnd;
            ofn.lpstrFile = buf;
            ofn.nMaxFile = MAX_PATH;
            const std::wstring filter = AllFilesFilter();
            ofn.lpstrFilter = filter.c_str();
            ofn.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_EXPLORER;
            const std::wstring dlgTitle = Tr(L"lng_select_file");
            ofn.lpstrTitle = dlgTitle.c_str();
            if (!GetOpenFileNameW(&ofn)) {
                ReplyPickedFile(false, L"", L"");
                return;
            }
            std::wstring path = buf;
            size_t slash = path.find_last_of(L"\\/");
            std::wstring name = (slash == std::wstring::npos) ? path : path.substr(slash + 1);
            ReplyPickedFile(true, path, name);
            return;
        }
        if (type == "UPLOAD_FILE") {
            if (!j.contains("payload") ||
                !j["payload"].contains("path") ||
                !j["payload"].contains("originalName"))
            {
                ReplyError("UPLOAD_FILE: missing path/originalName"); return;
            }
            std::wstring path = U82W(j["payload"].value("path", std::string{}));
            std::wstring originalName = U82W(j["payload"].value("originalName", std::string{}));
            if (path.empty() || originalName.empty()) {
                ReplyError("UPLOAD_FILE: empty path/originalName"); return;
            }
            // Оффлайн-режим — «Обмен» недоступен, никаких потоков
            // и никаких сетевых запросов.
            if (g_syncMode.load() == SyncMode::Offline) {
                ReplyUploadDone(false, L"", L"", L"", originalName,
                    Tr(L"lng_file_exchange_unavailable_offline_mode"));
                return;
            }
            // Файлы «Обмена» идут ТОЛЬКО на собственный сервер Taskas.
            if (!IsServerFileMode()) {
                ReplyUploadDone(false, L"", L"", L"", originalName,
                    Tr(L"lng_enter_taskas_server_address_login_password_settings"));
                return;
            }
            // Снимок кредов сервера на главном потоке — фоновый поток
            // глобалы настроек не читает.
            const taskas_server::Config serverCfg = ServerFiles::ConfigFromSettings();
            g_uploadCancel = false;
            std::thread([path, originalName, serverCfg]() {
                HandleUploadOnBackground(path, originalName, serverCfg);
                }).detach();
            return;
        }
        if (type == "DOWNLOAD_FILE") {
            if (!j.contains("payload") || !j["payload"].contains("opId")) {
                ReplyError("DOWNLOAD_FILE: missing code/opId"); return;
            }
            // «opId» — историческое имя поля: это 4-значный код файла.
            std::wstring opId = U82W(j["payload"].value("opId", std::string{}));
            if (opId.empty()) { ReplyError("DOWNLOAD_FILE: empty code/opId"); return; }
            // Оффлайн-режим — «Обмен» недоступен.
            if (g_syncMode.load() == SyncMode::Offline) {
                ReplyDownloadDone(false, L"", L"",
                    Tr(L"lng_file_exchange_unavailable_offline_mode"), false,
                    L"offline");
                return;
            }
            if (!IsServerFileMode()) {
                ReplyDownloadDone(false, L"", L"",
                    Tr(L"lng_enter_taskas_server_address_login_password_settings"),
                    false, L"not_configured");
                return;
            }
            // Принимаем ТОЛЬКО 4-значный код (с нормализацией ведущих
            // нулей: "427" -> "0427"); 32-hex ID не используется.
            {
                const std::wstring code = ServerFiles::NormalizeFileCode(opId);
                if (code.empty()) {
                    ReplyDownloadDone(false, L"", L"",
                        Tr(L"lng_enter_4_digit_file_code_example_0427"), false,
                        L"bad_code");
                    return;
                }
                opId = code;
            }
            const taskas_server::Config serverCfg = ServerFiles::ConfigFromSettings();
            g_downloadCancel = false;
            std::thread([opId, serverCfg]() {
                HandleDownloadOnBackground(opId, serverCfg);
                }).detach();
            return;
        }
        if (type == "CANCEL_UPLOAD") { g_uploadCancel = true; return; }
        if (type == "CANCEL_DOWNLOAD") { g_downloadCancel = true; return; }

        if (type == "SERVER_TEST") {
            // «Проверить подключение» к серверу Taskas: Ping + Login.
            // Важно: используем значения из ФОРМЫ настроек (payload), если они
            // пришли, а не только сохранённые глобалы — иначе тест до нажатия
            // «Применить» проверял бы старые/пустые креды.
            std::wstring url = TrimWs(g_serverUrl);
            std::wstring login = g_serverLogin;
            std::wstring password = g_serverPassword;
            if (j.contains("payload") && j["payload"].is_object()) {
                const auto& p = j["payload"];
                if (p.contains("url") && p["url"].is_string())
                    url = TrimWs(U82W(p.value("url", std::string{})));
                if (p.contains("login") && p["login"].is_string())
                    login = U82W(p.value("login", std::string{}));
                // Пустое поле пароля = «использовать сохранённый»: WebView не
                // знает текущий пароль (в SETTINGS уходит только passwordSet).
                if (p.contains("password") && p["password"].is_string()) {
                    const std::wstring typed =
                        U82W(p.value("password", std::string{}));
                    if (!typed.empty()) password = typed;
                }
            }

            auto replyTest = [](bool ok, const std::wstring& msg, int status) {
                json reply;
                reply["type"] = "SERVER_TEST_RESULT";
                reply["payload"]["ok"] = ok;
                reply["payload"]["message"] = W2U8(msg);
                reply["payload"]["httpStatus"] = status;
                Reply(reply);
                };

            if (url.empty()) {
                replyTest(false, Tr(L"lng_enter_server_address"), 0);
                return;
            }
            if (login.empty()) {
                replyTest(false, Tr(L"lng_enter_login_account_created_server_admin_panel"), 0);
                return;
            }
            if (password.empty()) {
                replyTest(false, Tr(L"lng_enter_password"), 0);
                return;
            }

            // Копируем креды: за время проверки главный поток может
            // перезаписать настройки, а читать глобалы из двух потоков нельзя.
            std::thread([url, login, password]() {
                taskas_server::Config cfg;
                cfg.baseUrl = url;
                cfg.login = login;
                cfg.password = password;

                bool ok = false;
                std::wstring message;
                int httpStatus = 0;

                // 1) Доступность сервера: ping.php без авторизации.
                taskas_server::HttpResult pingResult;
                if (!taskas_server::Ping(cfg, pingResult)) {
                    // Сетевая ошибка — текст уже по-русски для UI.
                    message = pingResult.error.empty()
                        ? Tr(L"lng_server_unavailable") : pingResult.error;
                    httpStatus = pingResult.httpStatus;
                }
                else {
                    // 2) Учётная запись: login.php с логином и паролем.
                    std::wstring userId, userLogin, loginError;
                    int loginStatus = 0;
                    if (taskas_server::Login(cfg, userId, userLogin, loginError,
                        &loginStatus)) {
                        ok = true;
                        message = Tr(L"lng_connection_successful");
                        httpStatus = loginStatus;
                    }
                    else if (loginStatus == 401) {
                        message = Tr(L"lng_invalid_login_password");
                        httpStatus = 401;
                    }
                    else {
                        message = loginError.empty()
                            ? Tr(L"lng_failed_log_server") : loginError;
                        httpStatus = loginStatus;
                    }
                }

                json reply;
                reply["type"] = "SERVER_TEST_RESULT";
                reply["payload"]["ok"] = ok;
                reply["payload"]["message"] = W2U8(message);
                reply["payload"]["httpStatus"] = httpStatus;
                Reply(reply);
                }).detach();
            return;
        }

        if (type == "GET_SYNC_STATUS") {
            json reply;
            reply["type"] = "SYNC_STATUS";
            BuildSyncStatusJson(reply["payload"]);
            Reply(reply);
            return;
        }

        if (type == "MANUAL_SYNC") {
            App_DoManualSync();
            NotifySyncStatus();
            return;
        }

        OutputDebugStringA(("[Ipc] not implemented: " + type + "\n").c_str());
        ReplyError("not implemented: " + type);
        }
        catch (const std::exception& e) {
            OutputDebugStringA(("[Ipc] handler exception: " + std::string(e.what()) + "\n").c_str());
            ReplyError(std::string("ipc handler error: ") + e.what());
        }
        catch (...) {
            OutputDebugStringW(L"[Ipc] handler unknown exception\n");
            ReplyError("ipc handler error");
        }
    }

    void HandleMessage(const std::string& jsonUtf8) {
        OutputDebugStringA(("[Ipc] from JS: " + jsonUtf8 + "\n").c_str());
        if (!g_hMainWnd || !IsWindow(g_hMainWnd)) return;
        auto* heap = new std::string(jsonUtf8);
        if (!PostMessageW(g_hMainWnd, WM_APP_IPC, 0, (LPARAM)heap)) delete heap;
    }

} // namespace Ipc
