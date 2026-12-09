// IpcHandlers.cpp — реализация IPC-обработчиков.
#define NOMINMAX
#include "IpcHandlers.h"
#include "UiHost.h"
#include "AppSync.h"
#include "version.h"
#include "AppSettings.h"
#include "UtfConv.h"
#include "Theme.h"
#include "ThemeStore.h"
#include "SyncMode.h"
#include "NotesStore.h"
#include "SqlStore.h"
#include "ServerFiles.h"
#include "NativeNoteWindow.h"
#include "ServerClient.h"
#include "ServerSync.h"

#include <nlohmann/json.hpp>
#include <windows.h>
#include <commdlg.h>
#include <gdiplus.h>
#include <wincrypt.h>
#include <string>
#include <vector>
#include <algorithm>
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

    void SetMainWindow(HWND hwnd) { g_hMainWnd = hwnd; }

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
    // N15: id задачи из IPC. По духу совпадает с серверной IsValidEntityId:
    // ≤64 символов и без символов, опасных в имени файла/пути. Без проверки
    // такие id сохранялись локально, но молча отбрасывались при push.
    static bool IsValidClientEntityId(const std::wstring& id) {
        if (id.empty() || id.size() > 64) return false;
        if (id.find(L"..") != std::wstring::npos) return false;
        for (wchar_t c : id) {
            if (c < 0x20) return false;
            switch (c) {
            case L'\\': case L'/': case L':': case L'*': case L'?':
            case L'"': case L'<': case L'>': case L'|':
                return false;
            default: break;
            }
        }
        return true;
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

    void NotifyTasksChanged() { ReplyTasks("TASKS_UPDATED"); }
    void NotifyNotesChanged() { ReplyNotes("NOTES_UPDATED"); }

    // Ответ окну заметки на SAVE_NOTE_TEXT. UI (NoteWindow.tsx) ждёт именно
    // NOTE_SAVE_RESULT с payload.id, а не NOTES_UPDATED: без него окно
    // навсегда остаётся в состоянии «Сохранение...» и кнопка блокируется.
    // unchanged/modified добавлены для defense-in-depth (t24): окно может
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
            j["payload"]["error"] = W2U8(error.empty() ? L"Не удалось сохранить" : error);
        Reply(j);
    }

    // Текущее поколение заметки (modified) из памяти — для NOTE_TEXT /
    // NOTE_SAVE_RESULT (defense-in-depth, t24).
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

    // ---- SAFE-01 (t40): локальные данные повреждены ----
    // Пользователь должен видеть ошибку и постоянный баннер, а мутации —
    // отклоняться (иначе добавленное теряется при выходе, т.к. запись
    // заблокирована safe-save guard'ом H2).
    static bool TasksDataBlocked(std::wstring& outMessage,
        std::wstring& outBackup)
    {
        outMessage.clear();
        outBackup.clear();
        return SqlStore::TasksLoadFailed(outMessage, outBackup);
    }
    static bool NotesDataBlocked(std::wstring& outMessage,
        std::wstring& outBackup)
    {
        outMessage.clear();
        outBackup.clear();
        return NotesStore_NotesLocalLoadFailed(outMessage, outBackup);
    }

    // Текст отказа в записи (единый для задач и заметок).
    static std::wstring DataBlockedMessage(const std::wstring& backup) {
        std::wstring text = L"Данные не загружены: файл повреждён, "
            L"запись заблокирована";
        if (!backup.empty())
            text += L". Резервная копия сохранена (" + backup + L")";
        text += L". Устраните причину и перезапустите приложение";
        return text;
    }

    // Поля dataLoadError* для STATUS/SETTINGS (постоянный баннер в UI).
    static void BuildDataLoadErrorJson(json& payload) {
        std::wstring tMsg, tBackup, nMsg, nBackup;
        const bool tasksBad = TasksDataBlocked(tMsg, tBackup);
        const bool notesBad = NotesDataBlocked(nMsg, nBackup);
        payload["dataLoadError"]["tasks"] = tasksBad;
        payload["dataLoadError"]["notes"] = notesBad;
        if (tasksBad) {
            payload["dataLoadError"]["tasksMessage"] = W2U8(tMsg);
            if (!tBackup.empty())
                payload["dataLoadError"]["tasksBackupPath"] = W2U8(tBackup);
        }
        if (notesBad) {
            payload["dataLoadError"]["notesMessage"] = W2U8(nMsg);
            if (!nBackup.empty())
                payload["dataLoadError"]["notesBackupPath"] = W2U8(nBackup);
        }
        std::wstring human;
        if (tasksBad) human = tMsg;
        if (notesBad) human = human.empty() ? nMsg : (human + L". " + nMsg);
        if (!human.empty()) payload["dataLoadErrorText"] = W2U8(human);
    }

    // Отдельное сообщение UI после готовности WebView (и по запросу данных).
    static void ReplyDataLoadErrorIfNeeded() {
        std::wstring tMsg, tBackup, nMsg, nBackup;
        const bool tasksBad = TasksDataBlocked(tMsg, tBackup);
        const bool notesBad = NotesDataBlocked(nMsg, nBackup);
        if (!tasksBad && !notesBad) return;

        json payload = json::object();
        if (tasksBad) {
            payload["tasks"]["failed"] = true;
            payload["tasks"]["message"] = W2U8(DataBlockedMessage(tBackup));
            if (!tBackup.empty()) payload["tasks"]["backupPath"] = W2U8(tBackup);
        }
        if (notesBad) {
            payload["notes"]["failed"] = true;
            payload["notes"]["message"] = W2U8(DataBlockedMessage(nBackup));
            if (!nBackup.empty()) payload["notes"]["backupPath"] = W2U8(nBackup);
        }
        json j;
        j["type"] = "DATA_LOAD_ERROR";
        j["payload"] = payload;
        Reply(j);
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

        if (g_haveLastSync) {
            // t60: g_lastSyncTime хранится в ЛОКАЛЬНОМ времени (App_NowTime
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
        // SAFE-01 (t40): постоянный баннер «данные не загружены».
        BuildDataLoadErrorJson(j["payload"]);
        Reply(j);
    }

    void NotifyWindowState() {
        if (!g_hMainWnd) return;
        json j;
        j["type"] = "WINDOW_STATE";
        j["payload"]["maximized"] = IsZoomed(g_hMainWnd) ? true : false;
        Reply(j);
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

        json md;
        md["CssFiles"] = W2U8(g_markdownCssFiles);
        md["JsFiles"] = W2U8(g_markdownJsFiles);
        // Согласованный контракт с UI: JS из markdown.JsFiles исполняется
        // только если пользователь явно разрешил это в настройках.
        md["JsEnabled"] = g_markdownJsEnabled;
        s["markdown"] = md;

        // Сервер Taskas: пароль отдаём как есть — решение владельца.
        json srv;
        srv["url"] = W2U8(g_serverUrl);
        srv["login"] = W2U8(g_serverLogin);
        srv["password"] = W2U8(g_serverPassword);
        // base_rev хранится в sync_state (SQLite) и принадлежит движку синка.
        srv["lastRev"] = W2U8(ServerSync::GetBaseRev());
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
        // SAFE-01 (t40): флаг и текст ошибки загрузки локальных данных.
        BuildDataLoadErrorJson(s);
        return s;
    }

    static void ReplySettings() {
        json j;
        j["type"] = "SETTINGS";
        j["payload"] = BuildSettingsJson();
        Reply(j);
        // SAFE-01: UI открывает настройки в т.ч. на старте — сообщаем отдельно.
        ReplyDataLoadErrorIfNeeded();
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

    // Читает текстовый файл (UTF-8) с ограничением размера.
    static bool ReadAssetText(const std::wstring& path, std::string& out,
        std::wstring& outError)
    {
        out.clear();
        outError.clear();
        HANDLE h = CreateFileW(path.c_str(), GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
            OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (h == INVALID_HANDLE_VALUE) {
            outError = L"файл не найден";
            return false;
        }
        LARGE_INTEGER li{};
        const uint64_t kMaxBytes = 512 * 1024;
        if (!GetFileSizeEx(h, &li) || li.QuadPart < 0 ||
            (uint64_t)li.QuadPart > kMaxBytes) {
            CloseHandle(h);
            outError = L"слишком большой файл (лимит 512 КБ)";
            return false;
        }
        out.resize((size_t)li.QuadPart);
        DWORD read = 0;
        if (li.QuadPart > 0 &&
            (!ReadFile(h, out.data(), (DWORD)out.size(), &read, nullptr) ||
             read != (DWORD)out.size())) {
            DWORD err = GetLastError();
            CloseHandle(h);
            outError = L"ошибка чтения (Win32 " + std::to_wstring(err) + L")";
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

    static json MarkdownAssetList(const std::wstring& names,
        const std::wstring& requiredExt)
    {
        json arr = json::array();
        if (names.empty()) return arr;

        const std::wstring exeDir = AppPaths::ExeDir();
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
                entry["error"] = "ожидается расширение " + W2U8(requiredExt);
                arr.push_back(entry);
                continue;
            }

            std::filesystem::path p(item);
            std::wstring full = p.is_absolute()
                ? item
                : (exeDir + (exeDir.empty() || exeDir.back() == L'\\' ? L"" : L"\\") + item);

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

    static void ReplyMarkdownExtras() {
        json j;
        j["type"] = "MARKDOWN_EXTRAS";
        j["payload"]["css"] = MarkdownAssetList(g_markdownCssFiles, L".css");
        j["payload"]["js"] = MarkdownAssetList(g_markdownJsFiles, L".js");
        Reply(j);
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
    static void ReloadNotesFromDisk() {
        std::vector<Note> local;
        std::vector<NoteFolder> folders;
        std::wstring ts;
        std::vector<Tombstone> deleted;
        std::vector<Tombstone> deletedFolders;
        if (NotesStore_LoadLocalRaw(local, ts, &deleted, &folders, &deletedFolders)) {
            g_notes = std::move(local);
            g_noteFolders = std::move(folders);
            g_notesLastModified = ts;
            g_deletedNotes = std::move(deleted);
            g_deletedNoteFolders = std::move(deletedFolders);
        }
        else {
            g_notes.clear();
            g_noteFolders.clear();
            g_notesLastModified.clear();
            g_deletedNotes.clear();
            g_deletedNoteFolders.clear();
        }
    }

    // Снимок заметок (тексты, папки и надгробия) в SQLite.
    // Возвращает результат записи (нужен для NOTE_SAVE_RESULT).
    static bool SaveNotesToDisk() {
        std::wstring now = NotesStore_MakeId();
        bool ok = NotesStore_SaveLocalRaw(g_notes, g_noteFolders,
            g_deletedNotes, g_deletedNoteFolders, now);
        if (ok) g_notesLastModified = now;
        return ok;
    }

    static void ReplyNoteText(const std::wstring& id, const std::wstring& text,
        const std::wstring& modified = L"")
    {
        json j;
        j["type"] = "NOTE_TEXT";
        j["payload"]["id"] = W2U8(id);
        j["payload"]["text"] = W2U8(text);
        // Поколение заметки: окно может сверять без лишних сохранений (t24).
        if (!modified.empty()) j["payload"]["modified"] = W2U8(modified);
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
        return NotesStore_LocalSafeToSave()
            ? L"Не удалось сохранить заметки в локальное хранилище"
            : L"Локальное хранилище повреждено — запись заблокирована "
              L"(копия файла сохранена рядом)";
    }

    static void RequestNotesSyncAfterMutation(bool notesChanged) {
        if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured()) {
            App_ServerSyncAsync();
        }
        (void)notesChanged;   // оффлайн: данные уже в SQLite
    }

    static std::wstring MakeUniqueFolderId() {
        for (int i = 0; i < 100; ++i) {
            std::wstring id = NotesStore_MakeId();
            if (!FindNoteFolder(id)) return id;
        }
        return NotesStore_MakeId();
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
        // opId — 4-значный код файла (в серверном режиме всегда код, t34);
        // opId — историческое имя поля, теперь это всегда 4-значный код файла.
        j["payload"]["opId"] = W2U8(opId);
        // md5 — хеш строки имени (имя файла на Диске), НЕ содержимого.
        j["payload"]["md5"] = W2U8(md5);
        // contentMd5 — контрольная сумма содержимого (для QR/проверки).
        j["payload"]["contentMd5"] = W2U8(contentMd5);
        j["payload"]["remoteName"] = W2U8(remoteName);
        j["payload"]["originalName"] = W2U8(originalName);
        j["payload"]["error"] = W2U8(error);
        // t34: сервер уже имел такой файл (dedup) — UI показывает свой статус.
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
        // H1 (t34): файл сверен с ETag сервера (sha256). false — сверка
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

    // ---- N8: выбор пути сохранения на UI-потоке ----
    // Рабочий поток не может корректно показать GetSaveFileNameW: на нём нет
    // COM (нужен STA), а owner-HWND принадлежит UI-потоку. Поэтому рабочий
    // поток просит главный показать диалог и ждёт события.
    struct SavePathRequest {
        std::wstring originalName;
        std::wstring chosenPath;
        bool         canceled = true;
        HANDLE       done = nullptr;   // auto-reset не нужен: сигналим один раз
    };

    void HandleDownloadPickPath(LPARAM lParam) {
        auto* req = reinterpret_cast<SavePathRequest*>(lParam);
        if (!req) return;
        wchar_t pathBuf[MAX_PATH] = {};
        wcsncpy_s(pathBuf, MAX_PATH, req->originalName.c_str(), _TRUNCATE);
        OPENFILENAMEW ofn = {};
        ofn.lStructSize = sizeof(ofn);
        ofn.hwndOwner = g_hMainWnd;
        ofn.lpstrFile = pathBuf;
        ofn.nMaxFile = MAX_PATH;
        ofn.lpstrFilter = L"Все файлы\0*.*\0";
        ofn.Flags = OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;
        ofn.lpstrTitle = L"Сохранить файл как";
        if (GetSaveFileNameW(&ofn)) {
            req->chosenPath = pathBuf;
            req->canceled = false;
        }
        else {
            req->canceled = true;
        }
        if (req->done) SetEvent(req->done);
    }

    static bool RequestSavePathOnMainThread(const std::wstring& originalName,
        std::wstring& outPath)
    {
        outPath.clear();
        HWND mainWnd = g_hMainWnd;
        if (!mainWnd || !IsWindow(mainWnd)) return false;

        SavePathRequest req;
        req.originalName = originalName;
        req.done = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!req.done) return false;
        if (!PostMessageW(mainWnd, WM_APP_DOWNLOAD_PICK_PATH, 0, (LPARAM)&req)) {
            CloseHandle(req.done);
            return false;
        }
        // Ждём ответа главного потока, периодически проверяя, что окно живо
        // (иначе при выходе из приложения поток ждал бы вечно).
        bool answered = false;
        for (int i = 0; i < 600 && !answered; ++i) {   // ~5 минут
            DWORD w = WaitForSingleObject(req.done, 500);
            if (w == WAIT_OBJECT_0) answered = true;
            else if (!IsWindow(mainWnd)) break;
        }
        CloseHandle(req.done);
        if (!answered || req.canceled) return false;
        outPath = req.chosenPath;
        return !outPath.empty();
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
        // CPP-05: креды — снимок, сделанный на главном потоке; фон глобалы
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
        // t34: opId = ТОЛЬКО 4-значный код файла (32-hex ID не используется).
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
            // SAFE-01 (t40): после готовности UI сообщаем о повреждённых данных.
            ReplyDataLoadErrorIfNeeded();
            return;
        }
        if (type == "SAVE_TASK") {
            if (!j.contains("payload") || !j["payload"].contains("task")) {
                ReplyError("SAVE_TASK: missing payload.task"); return;
            }
            // SAFE-01: повреждён tasks_local.json → запись заблокирована
            // (иначе задача молча потеряется при выходе).
            {
                std::wstring blockedMsg, blockedBackup;
                if (TasksDataBlocked(blockedMsg, blockedBackup)) {
                    ReplyError(W2U8(DataBlockedMessage(blockedBackup)), "task_save");
                    NotifyTasksChanged();
                    return;
                }
            }
            Task incoming;
            if (!JsonToTask(j["payload"]["task"], incoming)) {
                ReplyError("SAVE_TASK: invalid task"); return;
            }
            // N15: валидация id (как у сервера: ≤64 симв., без path-traversal)
            // и лимит на текст. Иначе задача с id вида "..\..\x" сохранялась
            // локально, но молча отбрасывалась при push (IsValidEntityId).
            if (!IsValidClientEntityId(incoming.id)) {
                ReplyError("SAVE_TASK: invalid task id (недопустимые символы или длина > 64)");
                return;
            }
            if (incoming.text.size() > 65536) incoming.text = incoming.text.substr(0, 65536);
            // Отметка времени изменения: нужна для per-item слияния задач.
            // NotesStore_MakeId даёт миллисекунды — точнее, чем время файла
            // с секундным разрешением.
            incoming.modified = NotesStore_MakeId();
            bool found = false;
            for (auto& t : g_tasks) {
                if (t.id == incoming.id) { t = incoming; found = true; break; }
            }
            if (!found) g_tasks.push_back(incoming);
            SortTasks();
            // Изменение всегда попадает в outbox (SQLite) — даже в оффлайне,
            // чтобы при включении сервера уехало только изменённое.
            ServerSync::MarkTaskDirty(incoming.id);
            SqlStore::SaveTasks(g_tasks, g_deletedTasks);
            App_ResetAutoSaveCounter();
            NotifyTasksChanged();
            return;
        }
        if (type == "DELETE_TASK") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError("DELETE_TASK: missing payload.id"); return;
            }
            // SAFE-01: запись задач заблокирована при повреждённом файле.
            {
                std::wstring blockedMsg, blockedBackup;
                if (TasksDataBlocked(blockedMsg, blockedBackup)) {
                    ReplyError(W2U8(DataBlockedMessage(blockedBackup)), "task_delete");
                    NotifyTasksChanged();
                    return;
                }
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            if (id.empty()) { ReplyError("DELETE_TASK: empty id"); return; }
            // Ставим надгробие, чтобы удаление доехало до других устройств
            // и задача не «воскресла» из старой копии в облаке.
            bool removed = MarkTaskDeleted(id);
            if (removed) {
                SortTasks();
                SqlStore::SaveTasks(g_tasks, g_deletedTasks);
                App_ResetAutoSaveCounter();
            }
            // Пометка ставится и при removed=false: надгробие всё равно
            // обновилось и должно доехать до сервера.
            ServerSync::MarkTaskDirty(id);
            NotifyTasksChanged();
            return;
        }
        if (type == "GET_SETTINGS") { ReplySettings(); return; }
        if (type == "GET_MARKDOWN_EXTRAS") { ReplyMarkdownExtras(); return; }
        if (type == "SAVE_SETTINGS") {
            if (!j.contains("payload")) { ReplyError("SAVE_SETTINGS: no payload"); return; }
            const auto& p = j["payload"];
            int oldAutoSave = g_autoSaveMinutes;
            bool oldSaveOnExit = g_saveOnExit;
            bool oldHide = g_hideCompleted;
            SyncMode oldSync = g_syncMode;
            std::wstring oldServerUrl = g_serverUrl;
            std::wstring oldServerLogin = g_serverLogin;
            std::wstring oldServerPassword = g_serverPassword;
            std::wstring oldThemeName = ThemeStore::CurrentThemeName();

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
            // сохраняем текущие значения. lastRev — собственность движка
            // синхронизации (sync_state): UI присылает снимок, который мог
            // устареть, поэтому из настроек его не применяем.
            if (p.contains("server") && p["server"].is_object()) {
                const auto& srv = p["server"];
                if (srv.contains("url"))
                    g_serverUrl = U82W(srv.value("url", std::string{}));
                if (srv.contains("login"))
                    g_serverLogin = U82W(srv.value("login", std::string{}));
                if (srv.contains("password"))
                    g_serverPassword = U82W(srv.value("password", std::string{}));
            }
            if (p.contains("themes") && p["themes"].is_object()) {
                const auto& th = p["themes"];
                std::wstring newName = U82W(th.value("current", std::string{}));
                if (!newName.empty() && newName != ThemeStore::CurrentThemeName()) {
                    ThemeStore::SetCurrentTheme(newName);
                }
            }

            AppSettings_Save();

            bool syncChanged = (oldSync != g_syncMode);
            bool serverChanged =
                (oldServerUrl != g_serverUrl) ||
                (oldServerLogin != g_serverLogin) ||
                (oldServerPassword != g_serverPassword);
            bool themeChanged = (oldThemeName != ThemeStore::CurrentThemeName());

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
            ReloadNotesFromDisk();
            ReplyNotes("NOTES");
            return;
        }
        if (type == "GET_NOTE_TEXT") {
            if (!j.contains("payload") || !j["payload"].contains("id")) {
                ReplyError("GET_NOTE_TEXT: missing payload.id", "note_text"); return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            if (id.empty()) { ReplyError("GET_NOTE_TEXT: empty id", "note_text"); return; }
            if (!NotesStore_IsValidId(id)) {
                ReplyError("GET_NOTE_TEXT: invalid id", "note_text", id); return;
            }
            // Текст хранится в памяти (notes.json), файлов .md больше нет.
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
            // SAFE-01 (t46): если заметки нет в памяти из-за повреждённого
            // notes_local.json, окно всё равно открывается — но в read-only
            // режиме и с причиной (данные передаёт NativeNoteWindow_Open).
            {
                bool inMemory = false;
                for (const auto& n : g_notes) {
                    if (n.id == id) { inMemory = true; break; }
                }
                std::wstring loadMsg, loadBackup;
                if (!inMemory &&
                    NotesStore_NotesLocalLoadFailed(loadMsg, loadBackup)) {
                    OutputDebugStringW((L"[Ipc] OPEN_NOTE_WINDOW: заметки нет в "
                        L"памяти (notes_local.json повреждён), окно откроется "
                        L"read-only, backup=" + loadBackup + L"\n").c_str());
                }
            }
            NativeNoteWindow_Open(g_hMainWnd, id, title);
            return;
        }
        if (type == "SAVE_NOTE_TEXT") {
            if (!j.contains("payload") ||
                !j["payload"].contains("id") ||
                !j["payload"].contains("text"))
            {
                ReplyError("SAVE_NOTE_TEXT: missing id/text", "note_save");
                ReplyNoteSaveResult(L"", false, false, L"SAVE_NOTE_TEXT: missing id/text");
                return;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring title = U82W(j["payload"].value("title", std::string{}));
            std::wstring text = U82W(j["payload"].value("text", std::string{}));
            if (id.empty()) {
                ReplyError("SAVE_NOTE_TEXT: empty id", "note_save");
                ReplyNoteSaveResult(L"", false, false, L"SAVE_NOTE_TEXT: empty id");
                return;
            }
            if (!NotesStore_IsValidId(id)) {
                ReplyError("SAVE_NOTE_TEXT: invalid id", "note_save", id);
                ReplyNoteSaveResult(id, false, false, L"Некорректный id заметки");
                return;
            }
            // SAFE-01 (t40): notes_local.json повреждён → запись заблокирована.
            // Окно заметки ждёт NOTE_SAVE_RESULT — отвечаем ok:false с текстом.
            {
                std::wstring blockedMsg, blockedBackup;
                if (NotesDataBlocked(blockedMsg, blockedBackup)) {
                    const std::wstring blockedText =
                        DataBlockedMessage(blockedBackup);
                    ReplyError(W2U8(blockedText), "note_save", id);
                    ReplyNoteSaveResult(id, false, false, blockedText);
                    return;
                }
            }
            // Defense-in-depth (t24): сохранение БЕЗ реального изменения текста
            // (и заголовка) не должно двигать modified/updated_at/rev, писать
            // notes_local.json и запускать синхронизацию. UI с t21 такие SAVE
            // не отправляет, но старые версии UI, гонки и сторонние вызовы IPC
            // могли это делать — режем на уровне C++.
            {
                const Note* cur = nullptr;
                for (const auto& n : g_notes) {
                    if (n.id == id) { cur = &n; break; }
                }
                const bool titleChanged = cur && !title.empty() && cur->title != title;
                if (cur && cur->text == text && !titleChanged) {
                    OutputDebugStringW(L"[Ipc] SAVE_NOTE_TEXT: без изменений — пропущено\n");
                    ReplyNoteSaveResult(id, true, false, L"", true, cur->modified);
                    return;
                }
            }
            // t52: текст — в памяти (notes_local.json v3), отдельных .md нет.
            bool found = NotesStore_SetLocalText(id, text);
            std::wstring newMod = NotesStore_MakeId();
            if (found) {
                for (auto& n : g_notes) {
                    if (n.id == id) {
                        if (!title.empty()) n.title = title;
                        n.modified = newMod;
                        break;
                    }
                }
            }
            else {
                Note n;
                n.id = id;
                n.title = title.empty() ? id : title;
                n.modified = newMod;
                n.text = text;
                g_notes.push_back(n);
            }
            // Сохраняем v3: тексты + надгробия удалений.
            bool saved = SaveNotesToDisk();
            // CPP-04 (t34): предупреждаем, если текст больше серверного лимита
            // (1 МиБ) — сервер такую заметку отклонит, останется только локально.
            if (saved && W2U8(text).size() > kServerMaxNoteTextBytes) {
                App_SetStatus(L"Заметка больше 1 МиБ — сервер её не примет, "
                    L"текст сохранён только локально", false);
                OutputDebugStringW(L"[Ipc] SAVE_NOTE_TEXT: текст больше лимита "
                    L"сервера (1 МиБ)\n");
            }
            bool cloudPending = false;
            // Пометка в outbox ставится всегда — даже в оффлайне, чтобы при
            // включении сервера уехало только изменённое.
            ServerSync::MarkNoteDirty(id);
            if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured()) {
                cloudPending = true;
                App_ServerSyncAsync();
            }
            // Ответ окну заметки: без NOTE_SAVE_RESULT UI не выходит из
            // состояния «Сохранение...» (латентный разрыв контракта). Здесь
            // unchanged=false: текст/заголовок реально изменились.
            ReplyNoteSaveResult(id, saved, cloudPending,
                saved ? L"" : (NotesStore_LocalSafeToSave()
                    ? L"Не удалось сохранить заметку"
                    : L"Локальное хранилище повреждено — запись заблокирована "
                      L"(копия файла сохранена рядом)"),
                false, newMod);
            ReplyNotes("NOTES_UPDATED");
            return;
        }
        if (type == "CREATE_NOTE") {
            if (!j.contains("payload") || !j["payload"].contains("title")) {
                ReplyError("CREATE_NOTE: missing payload.title", "create_note"); return;
            }
            // SAFE-01: повреждён notes_local.json → создание заблокировано.
            {
                std::wstring blockedMsg, blockedBackup;
                if (NotesDataBlocked(blockedMsg, blockedBackup)) {
                    ReplyError(W2U8(DataBlockedMessage(blockedBackup)), "create_note");
                    return;
                }
            }
            std::wstring title = U82W(j["payload"].value("title", std::string{}));
            if (title.empty()) { ReplyError("CREATE_NOTE: empty title", "create_note"); return; }
            std::wstring folderId = U82W(j["payload"].value("folderId", std::string{}));
            if (!folderId.empty() && !FindNoteFolder(folderId)) folderId.clear();
            std::wstring id = NotesStore_MakeId();
            Note n;
            n.id = id;
            n.title = title;
            n.folderId = folderId;
            n.modified = id;
            // Текст пустой — новая заметка сразу в notes.json v4.
            g_notes.push_back(n);
            SaveNotesToDisk();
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
            // SAFE-01: повреждён notes_local.json → удаление заблокировано.
            {
                std::wstring blockedMsg, blockedBackup;
                if (NotesDataBlocked(blockedMsg, blockedBackup)) {
                    ReplyError(W2U8(DataBlockedMessage(blockedBackup)), "note_delete", id);
                    return;
                }
            }
            // Удаление через надгробие: заметка пропадает из списка, а факт
            // удаления уезжает на другие устройства и не «воскресает».
            // Если заметка открыта в нативном окне — закрываем его БЕЗ
            // сохранения текста (иначе окно записало бы текст обратно и
            // «воскресило» только что удалённую заметку).
            NativeNoteWindow_CloseByNoteId(id, true);
            MarkNoteDeleted(id);
            SaveNotesToDisk();
            ReplyNotes("NOTES_UPDATED");
            ServerSync::MarkNoteDirty(id);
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
            note->folderId = folderId;
            note->modified = now;
            ServerSync::MarkNoteDirty(id);
            if (!SaveNotesToDisk()) {
                ReplyError(W2U8(NotesSaveErrorText()), "note_move", id);
                return;
            }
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
            std::wstring blockedMsg, blockedBackup;
            if (NotesDataBlocked(blockedMsg, blockedBackup)) {
                ReplyError(W2U8(DataBlockedMessage(blockedBackup)), "folder_create");
                return;
            }
            NoteFolder f;
            f.id = MakeUniqueFolderId();
            f.parentId = parentId;
            f.name = name;
            f.color = color;
            f.modified = NotesStore_MakeId();
            g_noteFolders.push_back(f);
            ServerSync::MarkFolderDirty(f.id);
            if (!SaveNotesToDisk()) {
                RemoveFolderLocal(f.id);
                ReplyError(W2U8(NotesSaveErrorText()), "folder_create", f.id);
                return;
            }
            ReplyNotes("NOTES_UPDATED");
            RequestNotesSyncAfterMutation(false);
            return;
        }
        if (type == "RENAME_FOLDER") {
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            NoteFolder* f = FindNoteFolder(id);
            if (!f) { ReplyError("RENAME_FOLDER: folder not found", "folder_rename", id); return; }
            bool changed = false;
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
            ServerSync::MarkFolderDirty(id);
            if (!SaveNotesToDisk()) {
                ReplyError(W2U8(NotesSaveErrorText()), "folder_rename", id);
                return;
            }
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
            f->parentId = parentId;
            f->modified = NotesStore_MakeId();
            ServerSync::MarkFolderDirty(id);
            if (!SaveNotesToDisk()) {
                ReplyError(W2U8(NotesSaveErrorText()), "folder_move", id);
                return;
            }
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
                ReplyError(W2U8(L"В папке есть вложенные подпапки. "
                    L"Перед продолжением их необходимо освободить"),
                    "folder_delete", id);
                return;
            }
            if (mode != L"delete_notes" && mode != L"move_up") {
                ReplyError("DELETE_FOLDER: invalid mode", "folder_delete", id);
                return;
            }
            std::wstring blockedMsg, blockedBackup;
            if (NotesDataBlocked(blockedMsg, blockedBackup)) {
                ReplyError(W2U8(DataBlockedMessage(blockedBackup)), "folder_delete", id);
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
                    ServerSync::MarkNoteDirty(noteId);
                }
            }
            else {
                for (auto& n : g_notes) {
                    if (n.folderId == id) {
                        n.folderId = parentId;
                        n.modified = now;
                        ServerSync::MarkNoteDirty(n.id);
                    }
                }
            }
            RemoveFolderLocal(id);
            AddFolderTombstone(id, now);
            ServerSync::MarkFolderDirty(id);
            if (!SaveNotesToDisk()) {
                ReplyError(W2U8(NotesSaveErrorText()), "folder_delete", id);
                return;
            }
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
            ofn.lpstrFilter = L"Все файлы\0*.*\0";
            ofn.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_EXPLORER;
            ofn.lpstrTitle = L"Выберите файл";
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
            // H3 (t34): оффлайн-режим — «Обмен» недоступен, никаких потоков
            // и никаких сетевых запросов.
            if (g_syncMode.load() == SyncMode::Offline) {
                ReplyUploadDone(false, L"", L"", L"", originalName,
                    L"Обмен файлами недоступен в оффлайн-режиме");
                return;
            }
            // Файлы «Обмена» идут ТОЛЬКО на собственный сервер Taskas.
            if (!IsServerFileMode()) {
                ReplyUploadDone(false, L"", L"", L"", originalName,
                    L"Укажите адрес, логин и пароль сервера Taskas в настройках");
                return;
            }
            // CPP-05: снимок кредов сервера на главном потоке — фоновый поток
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
            // H3 (t34): оффлайн-режим — «Обмен» недоступен.
            if (g_syncMode.load() == SyncMode::Offline) {
                ReplyDownloadDone(false, L"", L"",
                    L"Обмен файлами недоступен в оффлайн-режиме", false,
                    L"offline");
                return;
            }
            if (!IsServerFileMode()) {
                ReplyDownloadDone(false, L"", L"",
                    L"Укажите адрес, логин и пароль сервера Taskas в настройках",
                    false, L"not_configured");
                return;
            }
            // t34: принимаем ТОЛЬКО 4-значный код (с нормализацией ведущих
            // нулей: "427" -> "0427"); 32-hex ID больше не поддерживается.
            {
                const std::wstring code = ServerFiles::NormalizeFileCode(opId);
                if (code.empty()) {
                    ReplyDownloadDone(false, L"", L"",
                        L"Укажите 4-значный код файла (например, 0427)", false,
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
                if (p.contains("password") && p["password"].is_string())
                    password = U82W(p.value("password", std::string{}));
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
                replyTest(false, L"Укажите адрес сервера", 0);
                return;
            }
            if (login.empty()) {
                replyTest(false, L"Укажите логин (аккаунт создаётся в админке сервера)", 0);
                return;
            }
            if (password.empty()) {
                replyTest(false, L"Укажите пароль", 0);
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
                        ? L"Сервер недоступен" : pingResult.error;
                    httpStatus = pingResult.httpStatus;
                }
                else {
                    // 2) Учётная запись: login.php с логином и паролем.
                    std::wstring userId, userLogin, loginError;
                    int loginStatus = 0;
                    if (taskas_server::Login(cfg, userId, userLogin, loginError,
                        &loginStatus)) {
                        ok = true;
                        message = L"Подключение успешно";
                        httpStatus = loginStatus;
                    }
                    else if (loginStatus == 401) {
                        message = L"Неверный логин или пароль";
                        httpStatus = 401;
                    }
                    else {
                        message = loginError.empty()
                            ? L"Не удалось выполнить вход на сервер" : loginError;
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

    void HandleMessage(const std::string& jsonUtf8) {
        OutputDebugStringA(("[Ipc] from JS: " + jsonUtf8 + "\n").c_str());
        if (!g_hMainWnd || !IsWindow(g_hMainWnd)) return;
        auto* heap = new std::string(jsonUtf8);
        if (!PostMessageW(g_hMainWnd, WM_APP_IPC, 0, (LPARAM)heap)) {
            delete heap;
        }
    }

} // namespace Ipc