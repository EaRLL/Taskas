#define NOMINMAX
#include "NativeNoteWindow.h"
#include "WebViewEnv.h"
#include "UiHtml.h"
#include "Theme.h"
#include "ThemeStore.h"
#include "AppSync.h"
#include "AppSettings.h"   // для g_syncMode
#include "SyncMode.h"      // для SyncMode::Server
#include "ServerSync.h"    // для серверного режима Taskas
#include "NotesStore.h"
#include "UtfConv.h"
#include "WebView2.h"
#include <wrl.h>
#include <wil/com.h>
#include <windows.h>
#include <windowsx.h>
#include <shellapi.h>
#include <dwmapi.h>
#include <string>
#include <vector>
#include <map>
#include <memory>
#include <mutex>
#include <atomic>
#include <functional>
#include <fstream>
#include <filesystem>
#include <sstream>
#include <algorithm>
#include <nlohmann/json.hpp>
#include <utility>

#pragma comment(lib, "dwmapi.lib")

using namespace Microsoft::WRL;
using json = nlohmann::json;

namespace {

    const wchar_t* kNoteClass = L"NativeNoteWindowClass";
    const int RESIZE_BORDER = 6; // Отступ WebView2 от краёв для ресайза

    struct NoteState {
        HWND hwnd = nullptr;
        std::wstring id;
        std::wstring title;
        wil::com_ptr<ICoreWebView2Controller> controller;
        wil::com_ptr<ICoreWebView2> webview;
        EventRegistrationToken webMessageToken{};
        EventRegistrationToken navCompletedToken{};
        EventRegistrationToken navStartingToken{};
        bool initialized = false;
        std::wstring initError;
        // Сколько навигаций мы отменили сами (ссылки во внешний браузер).
        // Их завершение с ошибкой не должно показывать страницу сбоя.
        std::atomic<int> cancelledNavigations{ 0 };
        // Асинхронные колбэки WebView2 могут завершиться уже после закрытия
        // окна: проверяем флаг перед любым обращением к HWND/контроллеру.
        std::atomic<bool> alive{ true };
        // Окно закрывается: ждём, пока UI пришлёт несохранённый текст (N7).
        bool closePending = false;
        // SAFE-01 (t46): заметки нет в памяти, потому что notes_local.json
        // повреждён — окно открывается read-only и показывает причину,
        // а не «Заметка не найдена».
        bool dataLoadError = false;
        std::wstring dataLoadErrorText;
        std::wstring dataLoadErrorBackup;
    };

    // Владелец состояний окон: shared_ptr живёт, пока им пользуются
    // колбэки WebView2, поэтому WM_DESTROY не может освободить память
    // из-под асинхронной инициализации (use-after-free).
    std::mutex g_statesMutex;
    std::map<HWND, std::shared_ptr<NoteState>> g_states;

    // Главное окно — приёмник отложенных сообщений освобождения.
    HWND g_hNoteHostWnd = nullptr;

    // Таймер отложенного закрытия окна заметки: даёт асинхронному
    // SAVE_NOTE_TEXT из UI доехать до нативного обработчика (N7).
    const UINT_PTR kNoteFlushTimerId = 0xB01;
    // Сообщение «закрыть немедленно» (без ожидания флаша).
    const UINT WM_APP_NOTE_DISCARD_CLOSE = WM_APP + 705;

    // Освобождение контроллера WebView2 закрытого окна заметки (N1).
    // Вызывать только из главного потока: внутри WM_DESTROY окна заметки
    // WebView2 падает, поэтому освобождение откладывается сообщением.
    void ReleaseNoteState(std::shared_ptr<NoteState>* dying) {
        if (!dying) return;
        if ((*dying)->controller) (*dying)->controller->Close();
        (*dying)->controller.reset();
        (*dying)->webview.reset();
        delete dying;
    }

    // ---------- SAFE-01 (t43): блокировка записи в окне заметки ----------
    // Если notes_local.json повреждён и не загружен, любое сохранение из
    // нативного окна запрещено (иначе окно обходило блокировку t40: писало
    // в память/файл и запускало синхронизацию).
    bool NotesBlockedOnLoad(std::wstring& outBackup) {
        outBackup.clear();
        std::wstring msg;
        return NotesStore_NotesLocalLoadFailed(msg, outBackup);
    }

    std::wstring NoteBlockedSaveText(const std::wstring& backup) {
        std::wstring text = L"Данные заметок не загружены: файл повреждён, "
            L"запись заблокирована";
        if (!backup.empty())
            text += L". Резервная копия сохранена (" + backup + L")";
        text += L". Устраните причину и перезапустите приложение";
        return text;
    }

    // ---------- Утилиты ----------
    std::wstring Utf8ToW(const std::string& s) {
        if (s.empty()) return L"";
        int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), nullptr, 0);
        if (len <= 0) return L"";
        std::wstring w((size_t)len, 0);
        MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), &w[0], len);
        return w;
    }
    std::string HexColor(COLORREF c) {
        char buf[8];
        snprintf(buf, sizeof(buf), "%02X%02X%02X",
            GetRValue(c), GetGValue(c), GetBValue(c));
        return std::string(buf);
    }

    // Экранирование значения для JS-строки в одинарных кавычках.
    // '<' и '>' превращаются в \x3C/\x3E, чтобы значение не могло закрыть
    // тег <script> и вырваться из строкового литерала.
    std::string EscapeJsSingleQuoted(const std::string& s) {
        std::string out;
        out.reserve(s.size() + 8);
        for (unsigned char c : s) {
            switch (c) {
            case '\\': out += "\\\\"; break;
            case '\'': out += "\\'"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '<':  out += "\\x3C"; break;
            case '>':  out += "\\x3E"; break;
            case '&':  out += "\\x26"; break;
            default:   out += (char)c; break;
            }
        }
        return out;
    }

    // Экранирование для HTML-текста (тег <title>).
    std::string EscapeHtml(const std::string& s) {
        std::string out;
        out.reserve(s.size() + 8);
        for (char c : s) {
            switch (c) {
            case '&': out += "&amp;"; break;
            case '<': out += "&lt;"; break;
            case '>': out += "&gt;"; break;
            case '"': out += "&quot;"; break;
            case '\'': out += "&#39;"; break;
            default: out += c; break;
            }
        }
        return out;
    }

    std::string BuildFullHtml(const std::wstring& noteId, const std::wstring& noteTitle,
        std::wstring& outError, const std::wstring& loadErrorText = L"",
        const std::wstring& loadErrorBackup = L"") {
        UiHtml::Options opt;
        opt.indexHtmlPath = AppPaths::ExeDir() + L"ui\\index.html";

        // CSS темы: единый CSS-файл, тот же, что и для главного окна.
        opt.themeCss = ThemeStore::CurrentCss();

        // id приходит из облака: экранируем для JS-строки, чтобы через него
        // нельзя было внедрить код в WebView2 (доступ к chrome.webview).
        opt.preBodyScript = "window.__taskas_note_id = '" +
            EscapeJsSingleQuoted(W2U8(noteId)) + "';";
        // SAFE-01 (t46): данные заметок не загружены — окно узнаёт причину и
        // путь резервной копии ещё до первого IPC-запроса (read-only режим).
        if (!loadErrorText.empty()) {
            opt.preBodyScript +=
                "window.__taskas_note_load_error = {message:'" +
                EscapeJsSingleQuoted(W2U8(loadErrorText)) + "',backupPath:'" +
                EscapeJsSingleQuoted(W2U8(loadErrorBackup)) + "'};";
        }

        // title приходит из облака — экранируем как HTML-текст.
        opt.htmlTitleUtf8 = EscapeHtml(W2U8(noteTitle));

        std::string html;
        if (!UiHtml::Build(opt, html, outError)) {
            return "";
        }
        return html;
    }

    // Полный путь папки заметки: "Taskas / markdown / подпапка".
    // Папки в памяти — живые (без надгробий). Защита от цикла на всякий случай.
    std::wstring NoteFolderPath(const std::wstring& folderId) {
        std::vector<std::wstring> parts;
        std::wstring cur = folderId;
        std::vector<std::wstring> seen;
        while (!cur.empty() && seen.size() < 128) {
            if (std::find(seen.begin(), seen.end(), cur) != seen.end()) break;
            seen.push_back(cur);
            const NoteFolder* found = nullptr;
            for (const auto& f : g_noteFolders) {
                if (f.id == cur) { found = &f; break; }
            }
            if (!found) break;
            if (!found->name.empty()) parts.push_back(found->name);
            cur = found->parentId;
        }
        std::reverse(parts.begin(), parts.end());
        std::wstring path;
        for (size_t i = 0; i < parts.size(); ++i) {
            if (i) path += L" / ";
            path += parts[i];
        }
        return path;
    }

    // ---------- IPC ----------
    void PostJson(NoteState* st, const json& j) {
        if (!st || !st->alive.load() || !st->webview) return;
        std::string s = j.dump();
        std::wstring w = Utf8ToW(s);
        st->webview->PostWebMessageAsJson(w.c_str());
    }

    void PostWindowState(NoteState* st) {
        if (!st || !st->alive.load() || !st->hwnd || !IsWindow(st->hwnd)) return;
        json j;
        j["type"] = "NOTE_WINDOW_STATE";
        j["payload"]["maximized"] = IsZoomed(st->hwnd) != FALSE;
        PostJson(st, j);
    }

    void PostThemeToWebView(NoteState* st) {
        if (!st || !st->alive.load() || !st->webview) return;

        json colors = json::object();
        for (size_t i = 0; i < kThemeFieldCount; ++i) {
            const ThemeField& f = kThemeFields[i];
            if (!f.cssVar) continue;
            colors[W2U8(f.cssVar)] = HexColor(*f.field);
        }

        json reply;
        reply["type"] = "THEME";
        reply["payload"]["colors"] = colors;
        reply["payload"]["css"] = ThemeStore::CurrentCss();
        PostJson(st, reply);
    }

    HRESULT OnWebMessage(NoteState* st, ICoreWebView2*, ICoreWebView2WebMessageReceivedEventArgs* args) {
        if (!st || !st->alive.load()) return S_OK;
        wil::unique_cotaskmem_string jsonStr;
        if (FAILED(args->get_WebMessageAsJson(&jsonStr)) || !jsonStr) return S_OK;
        std::wstring w(jsonStr.get());
        std::string u8;
        {
            int len = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(), nullptr, 0, nullptr, nullptr);
            if (len > 0) { u8.resize((size_t)len); WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(), &u8[0], len, nullptr, nullptr); }
        }
        json j;
        try { j = json::parse(u8); }
        catch (...) { return S_OK; }
        std::string type = j.value("type", std::string{});

        // Кастомная шапка окна заметки (без системного titlebar).
        // Команды приходят из React-заголовка.
        if (type == "NOTE_WINDOW_MINIMIZE") {
            if (st->hwnd) ShowWindow(st->hwnd, SW_MINIMIZE);
            return S_OK;
        }
        if (type == "NOTE_WINDOW_TOGGLE_MAXIMIZE") {
            if (st->hwnd) {
                if (IsZoomed(st->hwnd)) ShowWindow(st->hwnd, SW_RESTORE);
                else ShowWindow(st->hwnd, SW_MAXIMIZE);
                PostWindowState(st);
            }
            return S_OK;
        }
        if (type == "NOTE_WINDOW_CLOSE") {
            if (st->hwnd) PostMessage(st->hwnd, WM_CLOSE, 0, 0);
            return S_OK;
        }
        if (type == "NOTE_WINDOW_DRAG") {
            if (st->hwnd) {
                ReleaseCapture();
                SendMessage(st->hwnd, WM_NCLBUTTONDOWN, HTCAPTION, 0);
            }
            return S_OK;
        }
        if (type == "NOTE_WINDOW_GET_STATE") {
            PostWindowState(st);
            return S_OK;
        }

        if (type == "GET_NOTE_TEXT") {
            std::wstring text;
            NotesStore_GetLocalText(st->id, text);
            std::wstring modified;
            std::wstring folderId;
            for (const auto& n : g_notes) {
                if (n.id == st->id) {
                    modified = n.modified;
                    folderId = n.folderId;
                    break;
                }
            }
            json reply;
            reply["type"] = "NOTE_TEXT";
            reply["payload"]["id"] = W2U8(st->id);
            reply["payload"]["text"] = W2U8(text);
            // Путь папки для шапки: окно заметки не грузит список папок.
            reply["payload"]["folderPath"] = W2U8(NoteFolderPath(folderId));
            // Поколение заметки: окно может сверять без лишних сохранений (t24).
            if (!modified.empty()) reply["payload"]["modified"] = W2U8(modified);
            // SAFE-01 (t43/t46): данные не загружены — окно показывает
            // сообщение и не пытается сохранять (текст в памяти пуст/частичный).
            {
                std::wstring blockedBackup;
                if (NotesBlockedOnLoad(blockedBackup)) {
                    reply["payload"]["error"] =
                        W2U8(NoteBlockedSaveText(blockedBackup));
                    reply["payload"]["dataLoadError"] = true;
                    // t46: путь резервной копии отдельным полем (для баннера).
                    reply["payload"]["backupPath"] = W2U8(blockedBackup);
                    reply["payload"]["text"] = "";
                    if (st->title.empty())
                        reply["payload"]["title"] = W2U8(st->id);
                }
            }
            PostJson(st, reply);
            return S_OK;
        }
        if (type == "SAVE_NOTE_TEXT") {
            if (!j.contains("payload") ||
                !j["payload"].contains("id") ||
                !j["payload"].contains("text"))
            {
                json err;
                err["type"] = "NOTE_SAVE_RESULT";
                err["payload"]["ok"] = false;
                err["payload"]["id"] = "";
                err["payload"]["error"] = "missing id/text";
                PostJson(st, err);
                return S_OK;
            }
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring text = U82W(j["payload"].value("text", std::string{}));
            if (id.empty()) {
                json err;
                err["type"] = "NOTE_SAVE_RESULT";
                err["payload"]["ok"] = false;
                err["payload"]["id"] = "";
                err["payload"]["error"] = "empty id";
                PostJson(st, err);
                return S_OK;
            }

            // SAFE-01 (t43): notes_local.json повреждён → НЕ пишем текст,
            // не трогаем modified, не сохраняем файл и не помечаем dirty.
            // Окно получает ok:false с понятным текстом и не зависает.
            {
                std::wstring blockedBackup;
                if (NotesBlockedOnLoad(blockedBackup)) {
                    const std::wstring blockedText =
                        NoteBlockedSaveText(blockedBackup);
                    json reply;
                    reply["type"] = "NOTE_SAVE_RESULT";
                    reply["payload"]["ok"] = false;
                    reply["payload"]["id"] = W2U8(st->id);
                    reply["payload"]["unchanged"] = false;
                    reply["payload"]["cloudPending"] = false;
                    reply["payload"]["error"] = W2U8(blockedText);
                    reply["payload"]["dataLoadError"] = true;
                    PostJson(st, reply);
                    OutputDebugStringW(L"[NativeNote] SAVE заблокирован: "
                        L"notes_local.json повреждён\n");
                    // Окно ждало флаша при закрытии — закрываем без записи.
                    if (st->closePending && st->hwnd) {
                        PostMessage(st->hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
                    }
                    return S_OK;
                }
            }

            // Defense-in-depth (t24): сохранение без реального изменения текста
            // не должно двигать modified/updated_at/rev, писать notes_local.json
            // и запускать синхронизацию. UI с t21 такие SAVE не отправляет, но
            // FLUSH_NOTE/старые версии/гонки могли — режем в нативном слое.
            {
                const Note* cur = nullptr;
                for (const auto& n : g_notes) {
                    if (n.id == st->id) { cur = &n; break; }
                }
                if (cur && cur->text == text) {
                    json reply;
                    reply["type"] = "NOTE_SAVE_RESULT";
                    reply["payload"]["ok"] = true;
                    reply["payload"]["id"] = W2U8(st->id);
                    reply["payload"]["unchanged"] = true;
                    reply["payload"]["modified"] = W2U8(cur->modified);
                    reply["payload"]["cloudPending"] = false;
                    PostJson(st, reply);
                    OutputDebugStringW(L"[NativeNote] SAVE: без изменений — пропущено\n");
                    // Окно ждало флаша при закрытии — сохранять нечего, закрываем.
                    if (st->closePending && st->hwnd) {
                        PostMessage(st->hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
                    }
                    return S_OK;
                }
            }

            // t52: текст — в памяти (SQLite), отдельных .md нет.
            bool textOk = NotesStore_SetLocalText(st->id, text);
            std::wstring nowTs = NotesStore_MakeId();
            bool found = false;
            for (auto& n : g_notes) {
                if (n.id == st->id) {
                    n.modified = nowTs;
                    found = true;
                    break;
                }
            }
            if (!found) {
                Note n;
                n.id = st->id;
                n.title = st->title;
                n.modified = nowTs;
                n.text = text;
                g_notes.push_back(n);
                textOk = true;
            }
            // Тексты + надгробия удалений — в SQLite одной транзакцией.
            bool metaOk = NotesStore_SaveLocalRaw(g_notes, g_noteFolders,
                g_deletedNotes, g_deletedNoteFolders, nowTs);
            // CPP-04 (t34): предупреждаем про серверный лимит текста (1 МиБ).
            if (metaOk && W2U8(text).size() > kServerMaxNoteTextBytes) {
                App_SetStatus(L"Заметка больше 1 МиБ — сервер её не примет, "
                    L"текст сохранён только локально", false);
                OutputDebugStringW(L"[NativeNote] текст больше лимита сервера "
                    L"(1 МиБ)\n");
            }

            // Ответ в это окно
            const bool serverMode = (g_syncMode.load() == SyncMode::Server);
            if (textOk && metaOk) {
                // Заметка изменилась — постоянная пометка в outbox (SQLite),
                // чтобы при включённом сервере уехало только изменённое.
                ServerSync::MarkNoteDirty(st->id);
            }
            bool cloudPending = textOk && metaOk && serverMode &&
                ServerSync::IsConfigured();

            {
                json reply;
                reply["type"] = "NOTE_SAVE_RESULT";
                reply["payload"]["ok"] = textOk && metaOk;
                reply["payload"]["id"] = W2U8(st->id);
                reply["payload"]["cloudPending"] = cloudPending;   // NEW
                // t24: здесь текст реально изменился (unchanged=false) +
                // актуальное поколение заметки.
                reply["payload"]["unchanged"] = false;
                reply["payload"]["modified"] = W2U8(nowTs);
                if (!textOk) reply["payload"]["error"] = "Не удалось обновить текст заметки";
                else if (!metaOk) {
                    reply["payload"]["error"] = NotesStore_LocalSafeToSave()
                        ? "Не удалось сохранить заметку"
                        : "Локальное хранилище повреждено — запись заблокирована "
                          "(копия файла сохранена рядом)";
                }
                PostJson(st, reply);
            }

            if (cloudPending) {
                OutputDebugStringW((L"[NativeNote] SAVE: textOk=" +
                    std::to_wstring((int)textOk) +
                    L", cloud=" + std::to_wstring((int)serverMode) +
                    L"\n").c_str());
                if (g_hMainWnd && IsWindow(g_hMainWnd)) {
                    PostMessage(g_hMainWnd, WM_APP_NOTES_SYNC_AFTER_SAVE, 0, 0);
                }
            }
            // N7: текст только что сохранён, а окно ждало флаша при закрытии —
            // закрываем его (через сообщение: нельзя разрушать окно внутри
            // колбэка WebView2).
            if (st->closePending && st->hwnd) {
                PostMessage(st->hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
            }
            return S_OK;
        }
        if (type == "GET_NOTES") {
            std::vector<Note> notes;
            std::wstring ts;
            NotesStore_LoadLocalRaw(notes, ts);
            json arr = json::array();
            for (auto& n : notes) {
                json item;
                item["id"] = W2U8(n.id);
                item["title"] = W2U8(n.title);
                item["modified"] = W2U8(n.modified);
                arr.push_back(item);
            }
            json reply;
            reply["type"] = "NOTES";
            reply["payload"]["notes"] = arr;
            // SAFE-01 (t46): список пуст из-за повреждённого notes_local.json —
            // UI показывает причину вместо «Заметка не найдена».
            if (st->dataLoadError) {
                reply["payload"]["dataLoadError"] = true;
                reply["payload"]["error"] = W2U8(st->dataLoadErrorText);
                reply["payload"]["backupPath"] = W2U8(st->dataLoadErrorBackup);
            }
            PostJson(st, reply);
            return S_OK;
        }
        if (type == "GET_SETTINGS") {
            json colors = json::object();
            for (size_t i = 0; i < kThemeFieldCount; ++i) {
                const ThemeField& f = kThemeFields[i];
                if (!f.cssVar) continue;
                colors[W2U8(f.cssVar)] = HexColor(*f.field);
            }
            json reply;
            reply["type"] = "SETTINGS";
            reply["payload"]["system"] = json::object();
            reply["payload"]["markdown"] = json::object();
            reply["payload"]["themes"] = json::object();
            reply["payload"]["colors"] = colors;
            reply["payload"]["css"] = ThemeStore::CurrentCss();
            // SAFE-01 (t46): постоянный флаг для баннера в окне заметки.
            if (st->dataLoadError) {
                reply["payload"]["dataLoadError"]["tasks"] = false;
                reply["payload"]["dataLoadError"]["notes"] = true;
                reply["payload"]["dataLoadError"]["notesMessage"] =
                    W2U8(st->dataLoadErrorText);
                if (!st->dataLoadErrorBackup.empty()) {
                    reply["payload"]["dataLoadError"]["notesBackupPath"] =
                        W2U8(st->dataLoadErrorBackup);
                }
                reply["payload"]["dataLoadErrorText"] =
                    W2U8(st->dataLoadErrorText);
            }
            PostJson(st, reply);
            return S_OK;
        }
        if (type == "GET_TASKS") {
            json reply;
            reply["type"] = "TASKS";
            reply["payload"]["tasks"] = json::array();
            PostJson(st, reply);
            return S_OK;
        }
        if (type == "GET_SYNC_STATUS") {
            json reply;
            reply["type"] = "SYNC_STATUS";
            reply["payload"]["stage"] = st->dataLoadError ? 8 : 0;   // 8 = Error
            reply["payload"]["errorText"] = st->dataLoadError
                ? W2U8(st->dataLoadErrorText) : "";
            reply["payload"]["haveLastSync"] = false;
            if (st->dataLoadError) {
                reply["payload"]["dataLoadError"]["tasks"] = false;
                reply["payload"]["dataLoadError"]["notes"] = true;
                reply["payload"]["dataLoadError"]["notesMessage"] =
                    W2U8(st->dataLoadErrorText);
                if (!st->dataLoadErrorBackup.empty()) {
                    reply["payload"]["dataLoadError"]["notesBackupPath"] =
                        W2U8(st->dataLoadErrorBackup);
                }
                reply["payload"]["dataLoadErrorText"] =
                    W2U8(st->dataLoadErrorText);
            }
            PostJson(st, reply);
            return S_OK;
        }
        return S_OK;
    }

    // ---------- WebView2 ----------
    void UpdateWebViewBounds(NoteState* st) {
        if (!st || !st->controller || !st->hwnd) return;
        RECT rc; GetClientRect(st->hwnd, &rc);
        // Отступ от краёв для ресайза + заголовок
        RECT bounds = { RESIZE_BORDER, RESIZE_BORDER, rc.right - RESIZE_BORDER, rc.bottom - RESIZE_BORDER };
        st->controller->put_Bounds(bounds);
    }

    // Внешние ссылки из текста заметки открываем в системном браузере:
    // иначе WebView уйдёт с локальной страницы и заменит весь интерфейс.
    bool IsExternalUri(const std::wstring& uri) {
        if (uri.empty()) return false;
        if (uri.rfind(L"about:", 0) == 0) return false;
        if (uri.rfind(L"data:", 0) == 0) return false;
        if (uri.rfind(L"blob:", 0) == 0) return false;
        if (uri.rfind(L"file:", 0) == 0) return false;
        return true;
    }

    HRESULT OnNavigationStarting(NoteState* st, ICoreWebView2*,
        ICoreWebView2NavigationStartingEventArgs* args)
    {
        if (!st || !st->alive.load() || !args) return S_OK;
        wil::unique_cotaskmem_string uri;
        if (FAILED(args->get_Uri(&uri)) || !uri) return S_OK;
        std::wstring u(uri.get());
        if (!IsExternalUri(u)) return S_OK;
        // Запоминаем, что отменили переход сами: его завершение придёт как
        // «неудачная навигация» и не должно заменять страницу заметки.
        st->cancelledNavigations.fetch_add(1);
        args->put_Cancel(TRUE);
        // N14: только безопасные схемы (см. UiHost).
        static const wchar_t* kAllowedSchemes[] = {
            L"http:", L"https:", L"mailto:", L"tel:"
        };
        bool allowed = false;
        for (const wchar_t* s : kAllowedSchemes) {
            const size_t n = wcslen(s);
            if (u.size() >= n && _wcsnicmp(u.c_str(), s, n) == 0) {
                allowed = true;
                break;
            }
        }
        if (!allowed) {
            OutputDebugStringW((L"[NativeNote] внешняя схема отклонена: " + u + L"\n").c_str());
            return S_OK;
        }
        ShellExecuteW(nullptr, L"open", u.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
        return S_OK;
    }

    void InitWebView(const std::shared_ptr<NoteState>& sp) {
        // Окружение общее с главным окном (WebViewEnv): несколько окружений
        // на одну user-data-папку не поддерживаются и вешают teardown.
        WebViewEnv::Get([sp](ICoreWebView2Environment* env) {
            if (!env) {
                OutputDebugStringW((L"[NativeNote] env failed: " +
                    WebViewEnv::LastError() + L"\n").c_str());
                if (sp->alive.load()) {
                    sp->initError = L"Не удалось создать окружение WebView2.\n" +
                        WebViewEnv::LastError();
                    if (sp->hwnd) InvalidateRect(sp->hwnd, nullptr, TRUE);
                }
                return;
            }
            // Окно уже закрыто — ничего не создаём.
            if (!sp->alive.load()) return;
            env->CreateCoreWebView2Controller(sp->hwnd,
                Callback<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler>(
                    [sp](HRESULT result, ICoreWebView2Controller* controller) -> HRESULT {
                        if (!sp->alive.load()) return S_OK;
                        if (FAILED(result) || !controller) {
                            wchar_t buf[64];
                            swprintf_s(buf, L"CreateCoreWebView2Controller failed: 0x%08X", (unsigned)result);
                            sp->initError = buf;
                            if (sp->hwnd) InvalidateRect(sp->hwnd, nullptr, TRUE);
                            return S_OK;
                        }
                        NoteState* st = sp.get();
                        st->controller = controller;
                        controller->get_CoreWebView2(&st->webview);

                        UpdateWebViewBounds(st);

                        wil::com_ptr<ICoreWebView2Settings> settings;
                        st->webview->get_Settings(&settings);
                        if (settings) {
                            settings->put_AreDefaultContextMenusEnabled(FALSE);
                            settings->put_AreDevToolsEnabled(FALSE);
                            // Не даём Chromium перехватывать Ctrl+B/I/S и др.
                            // (метод появился только в ICoreWebView2Settings3).
                            ComPtr<ICoreWebView2Settings3> s3;
                            if (SUCCEEDED(settings->QueryInterface(IID_PPV_ARGS(&s3))) && s3) {
                                s3->put_AreBrowserAcceleratorKeysEnabled(FALSE);
                            }
                        }
                        st->webview->add_WebMessageReceived(
                            Callback<ICoreWebView2WebMessageReceivedEventHandler>(
                                [sp](ICoreWebView2* sender, ICoreWebView2WebMessageReceivedEventArgs* args) -> HRESULT {
                                    return OnWebMessage(sp.get(), sender, args);
                                }).Get(),
                                    &st->webMessageToken);

                        st->webview->add_NavigationStarting(
                            Callback<ICoreWebView2NavigationStartingEventHandler>(
                                [sp](ICoreWebView2* sender, ICoreWebView2NavigationStartingEventArgs* args) -> HRESULT {
                                    return OnNavigationStarting(sp.get(), sender, args);
                                }).Get(),
                            &sp->navStartingToken);

                        // Если навигация не удалась — показываем причину, а не
                        // пустую страницу.
                        st->webview->add_NavigationCompleted(
                            Callback<ICoreWebView2NavigationCompletedEventHandler>(
                                [sp](ICoreWebView2*, ICoreWebView2NavigationCompletedEventArgs* args) -> HRESULT {
                                    if (!sp->alive.load() || !sp->webview) return S_OK;
                                    BOOL ok = FALSE;
                                    args->get_IsSuccess(&ok);
                                    if (!ok) {
                                        // Отменённая нами навигация по внешней
                                        // ссылке — не ошибка: страницу не трогаем.
                                        if (sp->cancelledNavigations.load() > 0) {
                                            sp->cancelledNavigations.fetch_sub(1);
                                            return S_OK;
                                        }
                                        COREWEBVIEW2_WEB_ERROR_STATUS status =
                                            COREWEBVIEW2_WEB_ERROR_STATUS_UNKNOWN;
                                        args->get_WebErrorStatus(&status);
                                        wchar_t buf[128];
                                        swprintf_s(buf, L"Навигация не удалась (status=%d)",
                                            (int)status);
                                        OutputDebugStringW((L"[NativeNote] " +
                                            std::wstring(buf) + L"\n").c_str());
                                        std::wstring diag = UiHtml::BuildDiagnosticPage(buf);
                                        sp->webview->NavigateToString(diag.c_str());
                                    }
                                    return S_OK;
                                }).Get(),
                                    &sp->navCompletedToken);

                        std::wstring buildErr;
                        std::string html = BuildFullHtml(st->id, st->title, buildErr,
                            st->dataLoadErrorText, st->dataLoadErrorBackup);
                        std::wstring htmlW;
                        if (html.empty()) {
                            // Вместо пустого окна — понятное сообщение.
                            OutputDebugStringW((L"[NativeNote] BuildFullHtml: " +
                                buildErr + L"\n").c_str());
                            htmlW = UiHtml::BuildDiagnosticPage(buildErr);
                        }
                        else {
                            htmlW = Utf8ToW(html);
                        }
                        st->webview->NavigateToString(htmlW.c_str());
                        st->initialized = true;
                        return S_OK;
                    }).Get());
            });
    }

    void CenterOnScreen(HWND hwnd) {
        RECT wa; SystemParametersInfoW(SPI_GETWORKAREA, 0, &wa, 0);
        RECT r; GetWindowRect(hwnd, &r);
        int w = r.right - r.left, h = r.bottom - r.top;
        int x = wa.left + ((wa.right - wa.left) - w) / 2;
        int y = wa.top + ((wa.bottom - wa.top) - h) / 2;
        SetWindowPos(hwnd, nullptr, x, y, 0, 0, SWP_NOSIZE | SWP_NOZORDER);
    }

    LRESULT CALLBACK NoteWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
        NoteState* st = (NoteState*)GetWindowLongPtr(hwnd, GWLP_USERDATA);
        switch (msg) {
        case WM_NCCALCSIZE:
            if (wParam == TRUE) return 0;
            break;
        case WM_NCACTIVATE:
            return TRUE;
        case WM_NCCREATE: {
            CREATESTRUCT* cs = (CREATESTRUCT*)lParam;
            st = (NoteState*)cs->lpCreateParams;
            st->hwnd = hwnd;
            SetWindowLongPtr(hwnd, GWLP_USERDATA, (LONG_PTR)st);
            return TRUE;
        }
        case WM_GETMINMAXINFO: {
            MINMAXINFO* mmi = (MINMAXINFO*)lParam;
            mmi->ptMinTrackSize.x = 900;
            mmi->ptMinTrackSize.y = 560;
            return 0;
        }
        case WM_APP_NOTE_THEME_CHANGED: {
            if (st && st->alive.load()) {
                // Перерисовка TitleBar (использует Theme::TitleBarBg и т.д.)
                InvalidateRect(hwnd, nullptr, FALSE);
                // Обновление темы в WebView2
                PostThemeToWebView(st);
            }
            return 0;
        }
        case WM_APP_NOTE_SYNCED: {
            OutputDebugStringW(L"[NativeNote] WM_APP_NOTE_SYNCED received\n");
            auto* p = reinterpret_cast<std::pair<bool, std::wstring>*>(lParam);
            if (p) {
                bool ok = p->first;
                if (st && st->alive.load() && st->webview) {
                    json reply;
                    reply["type"] = "NOTE_SYNCED";
                    reply["payload"]["ok"] = ok;
                    std::string s = reply.dump();
                    std::wstring w;
                    {
                        int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(),
                            nullptr, 0);
                        if (len > 0) {
                            w.resize((size_t)len);
                            MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(),
                                &w[0], len);
                        }
                    }
                    st->webview->PostWebMessageAsJson(w.c_str());
                }
                delete p;
            }
            return 0;
        }
        case WM_CREATE: {
            // Забираем владение состоянием в shared_ptr: колбэки WebView2
            // держат его копию и переживают закрытие окна безопасно.
            std::shared_ptr<NoteState> sp(st);
            {
                std::lock_guard<std::mutex> lk(g_statesMutex);
                g_states[hwnd] = sp;
            }
            // WebView2 создаём ПОСЛЕ завершения WM_CREATE: внутри WM_CREATE
            // HWND ещё не досоздан, и CreateCoreWebView2Controller может
            // завершиться ошибкой (окно остаётся пустым).
            PostMessage(hwnd, WM_APP_NOTE_INIT_WEBVIEW, 0, 0);
            return 0;
        }
        case WM_APP_NOTE_INIT_WEBVIEW: {
            if (!st || !st->alive.load()) return 0;
            std::shared_ptr<NoteState> sp;
            {
                std::lock_guard<std::mutex> lk(g_statesMutex);
                auto it = g_states.find(hwnd);
                if (it == g_states.end()) return 0;
                sp = it->second;
            }
            InitWebView(sp);
            return 0;
        }
        case WM_SIZE:
            UpdateWebViewBounds(st);
            PostWindowState(st);
            InvalidateRect(hwnd, nullptr, FALSE);
            return 0;
        case WM_PAINT: {
            PAINTSTRUCT ps;
            HDC hdc = BeginPaint(hwnd, &ps);
            RECT rc; GetClientRect(hwnd, &rc);
            HBRUSH bg = CreateSolidBrush(Theme::Bg);
            FillRect(hdc, &rc, bg);
            DeleteObject(bg);
            // Titlebar больше не рисуется нативно: шапка живёт в React.
            // Если WebView2 не поднялся — показываем причину. При обычной инициализации
// (пока контроллер ещё создаётся) ничего не рисуем: иначе на долю секунды
// мелькает красная надпись.
            if (st && !st->webview && !st->initError.empty()) {
                std::wstring msg = st->initError;
                SetBkMode(hdc, TRANSPARENT);
                SetTextColor(hdc, Theme::StatusErrorText);
                HFONT f = CreateFontW(-15, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                    DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                    CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
                HFONT old = (HFONT)SelectObject(hdc, f ? f : GetStockObject(DEFAULT_GUI_FONT));
                RECT tr = { 20, RESIZE_BORDER + 20, rc.right - 20, rc.bottom - 20 };
                DrawTextW(hdc, msg.c_str(), -1, &tr,
                    DT_LEFT | DT_WORDBREAK | DT_NOPREFIX);
                SelectObject(hdc, old);
                if (f) DeleteObject(f);
            }
            EndPaint(hwnd, &ps);
            return 0;
        }
        case WM_ERASEBKGND: {
            HDC hdc = (HDC)wParam;
            RECT rc; GetClientRect(hwnd, &rc);
            HBRUSH b = CreateSolidBrush(Theme::Bg);
            FillRect(hdc, &rc, b);
            DeleteObject(b);
            return 1;
        }
        case WM_NCHITTEST: {
            LRESULT hit = DefWindowProc(hwnd, msg, wParam, lParam);
            if (hit != HTCLIENT) return hit;
            POINT pt = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
            RECT rcWin; GetWindowRect(hwnd, &rcWin);
            bool onLeft = pt.x < rcWin.left + RESIZE_BORDER;
            bool onRight = pt.x >= rcWin.right - RESIZE_BORDER;
            bool onTop = pt.y < rcWin.top + RESIZE_BORDER;
            bool onBottom = pt.y >= rcWin.bottom - RESIZE_BORDER;
            if (onTop && onLeft) return HTTOPLEFT;
            if (onTop && onRight) return HTTOPRIGHT;
            if (onBottom && onLeft) return HTBOTTOMLEFT;
            if (onBottom && onRight) return HTBOTTOMRIGHT;
            if (onLeft) return HTLEFT;
            if (onRight) return HTRIGHT;
            if (onTop) return HTTOP;
            if (onBottom) return HTBOTTOM;
            return HTCLIENT;
        }
        case WM_SETCURSOR:
            if (LOWORD(lParam) == HTCLIENT) {
                SetCursor(LoadCursor(nullptr, IDC_ARROW));
                return TRUE;
            }
            break;
        case WM_TIMER:
            if (wParam == kNoteFlushTimerId) {
                // Флаш не пришёл за отведённое время — закрываем окно.
                KillTimer(hwnd, kNoteFlushTimerId);
                DestroyWindow(hwnd);
                return 0;
            }
            break;
        case WM_APP_NOTE_DISCARD_CLOSE:
            KillTimer(hwnd, kNoteFlushTimerId);
            DestroyWindow(hwnd);
            return 0;
        case WM_CLOSE:
            // SAFE-01 (t43): при повреждённом notes_local.json сохранять
            // нельзя — закрываем окно без FLUSH и без записи (окно не виснет).
            {
                std::wstring blockedBackup;
                if (NotesBlockedOnLoad(blockedBackup)) {
                    OutputDebugStringW(L"[NativeNote] WM_CLOSE без FLUSH: "
                        L"notes_local.json повреждён\n");
                    KillTimer(hwnd, kNoteFlushTimerId);
                    DestroyWindow(hwnd);
                    return 0;
                }
            }
            // N7: UI при закрытии отправляет SAVE_NOTE_TEXT и сразу зовёт
            // window.close(). Сообщение доставляется асинхронно, поэтому
            // мгновенный DestroyWindow терял хвост правок. Просим UI
            // сохранить черновик и закрываем окно по таймеру/после сохранения.
            if (st && st->alive.load() && st->webview && !st->closePending) {
                st->closePending = true;
                json flush;
                flush["type"] = "FLUSH_NOTE";
                PostJson(st, flush);
                SetTimer(hwnd, kNoteFlushTimerId, 400, nullptr);
                return 0;
            }
            KillTimer(hwnd, kNoteFlushTimerId);
            DestroyWindow(hwnd);
            return 0;
        case WM_DESTROY:
            KillTimer(hwnd, kNoteFlushTimerId);
            if (st) {
                st->alive = false;
                if (st->webview) {
                    st->webview->remove_WebMessageReceived(st->webMessageToken);
                    st->webview->remove_NavigationCompleted(st->navCompletedToken);
                    st->webview->remove_NavigationStarting(st->navStartingToken);
                }
                std::shared_ptr<NoteState> dying;
                {
                    std::lock_guard<std::mutex> lk(g_statesMutex);
                    auto it = g_states.find(hwnd);
                    if (it != g_states.end()) {
                        dying = it->second;
                        g_states.erase(it);
                    }
                }
                if (dying) {
                    // Контроллер нельзя закрывать/освобождать внутри
                    // WM_DESTROY: HWND уже наполовину уничтожен, и WebView2
                    // при teardown падает. Откладываем на следующий тик.
                    HWND owner = hwnd;
                    st->hwnd = nullptr;
                    PostMessage(g_hNoteHostWnd ? g_hNoteHostWnd : owner,
                        WM_APP_NOTE_RELEASE, 0, (LPARAM)new std::shared_ptr<NoteState>(dying));
                }
            }
            return 0;
        case WM_APP_NOTE_RELEASE: {
            ReleaseNoteState(
                reinterpret_cast<std::shared_ptr<NoteState>*>(lParam));
            return 0;
        }
        }
        return DefWindowProc(hwnd, msg, wParam, lParam);
    }

    void RegisterClass(HINSTANCE hInst) {
        static bool done = false;
        if (done) return;
        WNDCLASSEXW wcx = {};
        if (!GetClassInfoExW(hInst, kNoteClass, &wcx)) {
            WNDCLASSEX wc = {};
            wc.cbSize = sizeof(wc);
            wc.style = CS_DBLCLKS;
            wc.lpfnWndProc = NoteWndProc;
            wc.hInstance = hInst;
            wc.hCursor = LoadCursor(nullptr, IDC_ARROW);
            HICON appIcon = (HICON)LoadImage(hInst, MAKEINTRESOURCE(101),
                IMAGE_ICON, 0, 0, LR_DEFAULTSIZE | LR_SHARED);
            wc.hIcon = appIcon;
            wc.hIconSm = appIcon;
            wc.hbrBackground = nullptr;
            wc.lpszClassName = kNoteClass;
            RegisterClassEx(&wc);
        }
        done = true;
    }
}

void NativeNoteWindow_Register(HINSTANCE hInst) {
    RegisterClass(hInst);
}

void NativeNoteWindow_SetHostWindow(HWND hWnd) {
    g_hNoteHostWnd = hWnd;
}

void NativeNoteWindow_HandleRelease(LPARAM lParam) {
    ReleaseNoteState(reinterpret_cast<std::shared_ptr<NoteState>*>(lParam));
}

// Обход всех окон заметок текущего потока (они создаются на главном потоке).
static int ForEachNoteWindow(const std::function<void(HWND, NoteState*)>& fn) {
    struct Ctx {
        const std::function<void(HWND, NoteState*)>* fn;
        int count;
    } ctx{ &fn, 0 };
    EnumThreadWindows(GetCurrentThreadId(),
        [](HWND hwnd, LPARAM lp) -> BOOL {
            Ctx* c = (Ctx*)lp;
            wchar_t cls[64] = {};
            GetClassNameW(hwnd, cls, 64);
            if (wcscmp(cls, kNoteClass) == 0) {
                NoteState* s = (NoteState*)GetWindowLongPtrW(hwnd, GWLP_USERDATA);
                c->count++;
                (*c->fn)(hwnd, s);
            }
            return TRUE;
        }, (LPARAM)&ctx);
    return ctx.count;
}

int NativeNoteWindow_OpenCount() {
    return ForEachNoteWindow([](HWND, NoteState*) {});
}

int NativeNoteWindow_CloseAll(bool force) {
    return ForEachNoteWindow([force](HWND hwnd, NoteState*) {
        if (force) {
            PostMessage(hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
        }
        else {
            // Обычный WM_CLOSE: окно запросит у UI черновик и закроется.
            PostMessage(hwnd, WM_CLOSE, 0, 0);
        }
        });
}

void NativeNoteWindow_CloseByNoteId(const std::wstring& noteId, bool discard) {
    if (noteId.empty()) return;
    ForEachNoteWindow([&noteId, discard](HWND hwnd, NoteState* s) {
        if (!s || s->id != noteId) return;
        if (discard) {
            PostMessage(hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
        }
        else {
            PostMessage(hwnd, WM_CLOSE, 0, 0);
        }
        });
}

void NativeNoteWindow_Open(HWND parent, const std::wstring& noteId, const std::wstring& noteTitle) {
    HINSTANCE hInst = (HINSTANCE)GetWindowLongPtr(parent, GWLP_HINSTANCE);
    if (!hInst) hInst = GetModuleHandle(nullptr);

    static std::vector<HWND> g_openWindows;
    for (auto it = g_openWindows.begin(); it != g_openWindows.end(); ) {
        if (!IsWindow(*it)) it = g_openWindows.erase(it);
        else {
            NoteState* s = (NoteState*)GetWindowLongPtr(*it, GWLP_USERDATA);
            if (s && s->id == noteId) { SetForegroundWindow(*it); return; }
            ++it;
        }
    }

    NoteState* st = new NoteState();
    st->id = noteId;
    st->title = noteTitle.empty() ? noteId : noteTitle;

    // SAFE-01 (t46): заметки нет в памяти, потому что notes_local.json
    // повреждён — окно открываем, но в read-only режиме с причиной и путём
    // резервной копии (иначе UI показывал общий fallback «не найдена»).
    {
        bool inMemory = false;
        for (const auto& n : g_notes) {
            if (n.id == noteId) { inMemory = true; break; }
        }
        std::wstring loadMsg, loadBackup;
        if (!inMemory && NotesStore_NotesLocalLoadFailed(loadMsg, loadBackup)) {
            st->dataLoadError = true;
            st->dataLoadErrorText = NoteBlockedSaveText(loadBackup);
            st->dataLoadErrorBackup = loadBackup;
            if (st->title.empty()) st->title = noteId;   // «title или id»
            OutputDebugStringW((L"[NativeNote] OPEN: данные заметок не загружены, "
                L"окно read-only, backup=" + loadBackup + L"\n").c_str());
        }
    }

    const DWORD style = WS_POPUP | WS_THICKFRAME | WS_MINIMIZEBOX | WS_MAXIMIZEBOX | WS_CLIPCHILDREN;

    HWND hwnd = CreateWindowExW(
        WS_EX_APPWINDOW, kNoteClass, st->title.c_str(),
        style,
        CW_USEDEFAULT, CW_USEDEFAULT, 920, 580,
        nullptr, nullptr, hInst, st);

    if (hwnd) {
        // Явно фиксируем заголовок для taskbar: при пустом title из IPC
        // CreateWindowEx мог оставить окно без подписи.
        SetWindowTextW(hwnd, st->title.c_str());
        HICON taskbarIcon = (HICON)LoadImage(hInst, MAKEINTRESOURCE(101),
            IMAGE_ICON, 0, 0, LR_DEFAULTSIZE | LR_SHARED);
        if (taskbarIcon) {
            SendMessageW(hwnd, WM_SETICON, ICON_BIG, (LPARAM)taskbarIcon);
            SendMessageW(hwnd, WM_SETICON, ICON_SMALL, (LPARAM)taskbarIcon);
        }
        g_openWindows.push_back(hwnd);
        CenterOnScreen(hwnd);
        BOOL dark = (GetRValue(Theme::Bg) < 0x80);
        DwmSetWindowAttribute(hwnd, 20, &dark, sizeof(dark));
        enum { DWMWA_WINDOW_CORNER_PREFERENCE = 33, DWMWCP_ROUND = 2 };
        DWORD corner = DWMWCP_ROUND;
        DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, &corner, sizeof(corner));
        ShowWindow(hwnd, SW_SHOW);
        UpdateWindow(hwnd);
        SetForegroundWindow(hwnd);
    }
    else {
        // WM_CREATE не выполнялся — shared_ptr не создан, владеем вручную.
        delete st;
    }
}