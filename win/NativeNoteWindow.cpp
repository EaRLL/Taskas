#define NOMINMAX
#include "NativeNoteWindow.h"
#include "Lang.h"
#include "WebViewEnv.h"
#include "UiHtml.h"
#include "Theme.h"
#include "ThemeStore.h"
#include "AppSync.h"
#include "AppSettings.h"   // для g_syncMode
#include "SyncMode.h"      // для SyncMode::Server
#include "ServerSync.h"    // для серверного режима Taskas
#include "NotesStore.h"
#include "NoteTextEdit.h"
#include "SqlStore.h"
#include "IpcHandlers.h"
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

    size_t CodePointCountW(const std::wstring& w) {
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
    constexpr size_t kMaxNoteTextCodePoints = 1048576;
    constexpr size_t kMaxNoteTitleCodePoints = 255;

    std::wstring TrimWhitespaceW(const std::wstring& s) {
        const size_t first = s.find_first_not_of(L" \t\r\n");
        if (first == std::wstring::npos) return L"";
        const size_t last = s.find_last_not_of(L" \t\r\n");
        return s.substr(first, last - first + 1);
    }

    long long NoteNowUnixMs() {
        FILETIME ft{};
        GetSystemTimeAsFileTime(&ft);
        ULARGE_INTEGER u{};
        u.LowPart = ft.dwLowDateTime;
        u.HighPart = ft.dwHighDateTime;
        return (long long)((u.QuadPart - 116444736000000000ULL) / 10000ULL);
    }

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
        // Окно закрывается: ждём, пока UI пришлёт несохранённый текст.
        bool closePending = false;
        // UI загрузился и принимает NOTE_WINDOW_LOAD.
        bool pageReady = false;
        // Окно скрыто и готово к повторному использованию.
        bool parked = false;
        // Скрытое окно прогрева: после загрузки UI паркуется.
        bool prewarm = false;
        // Контроллер скрыт, пока новая заметка не отрисована.
        bool revealPending = false;
        // Токен последнего NOTE_WINDOW_LOAD: NOTE_UI_READY с чужим id или
        // токеном игнорируется, чтобы старый DOM не был показан под новым id.
        unsigned long long loadToken = 0;
        // Окно поиска по хештегу: отдельный режим того же WebView-окна,
        // без заметки, автосохранения и переиспользования из резерва.
        bool tagSearch = false;
        std::wstring tag;
    };

    // Владелец состояний окон: shared_ptr живёт, пока им пользуются
    // колбэки WebView2, поэтому WM_DESTROY не может освободить память
    // из-под асинхронной инициализации (use-after-free).
    std::mutex g_statesMutex;
    std::map<HWND, std::shared_ptr<NoteState>> g_states;

    // Главное окно — приёмник отложенных сообщений освобождения.
    HWND g_hNoteHostWnd = nullptr;
    // Не более одного скрытого окна в резерве для быстрого открытия заметок.
    HWND g_parkedNote = nullptr;
    bool g_noteShutdown = false;
    std::vector<HWND> g_openWindows;

    // Таймер отложенного закрытия окна заметки: даёт асинхронному
    // SAVE_NOTE_TEXT из UI доехать до нативного обработчика.
    const UINT_PTR kNoteFlushTimerId = 0xB01;
    // Страховка на случай, если UI не пришлёт NOTE_UI_READY после смены заметки.
    const UINT_PTR kNoteRevealTimerId = 0xB02;
    // Сообщение «закрыть немедленно» (без ожидания флаша).
    const UINT WM_APP_NOTE_DISCARD_CLOSE = WM_APP + 705;

    // Освобождение контроллера WebView2 закрытого окна заметки.
    // Вызывать только из главного потока: внутри WM_DESTROY окна заметки
    // WebView2 падает, поэтому освобождение откладывается сообщением.
    void ReleaseNoteState(std::shared_ptr<NoteState>* dying) {
        if (!dying) return;
        if ((*dying)->controller) (*dying)->controller->Close();
        (*dying)->controller.reset();
        (*dying)->webview.reset();
        delete dying;
    }

    // Закрыть окно без сохранения: для скрытых, прогретых и принудительно
    // закрываемых окон.
    void DiscardNoteWindow(HWND hwnd) {
        if (g_parkedNote == hwnd) g_parkedNote = nullptr;
        if (hwnd && IsWindow(hwnd)) {
            PostMessage(hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
        }
    }

    // Спрятать окно после успешного сохранения, чтобы следующая заметка
    // открылась без повторного запуска WebView2 и загрузки всего UI.
    void ParkNoteWindow(HWND hwnd, NoteState* st) {
        if (!hwnd || !st || !IsWindow(hwnd) || g_noteShutdown || !st->pageReady) {
            DiscardNoteWindow(hwnd);
            return;
        }
        if (g_parkedNote && g_parkedNote != hwnd && IsWindow(g_parkedNote)) {
            DiscardNoteWindow(g_parkedNote);
        }
        st->parked = true;
        st->prewarm = false;
        st->closePending = false;
        st->revealPending = false;
        KillTimer(hwnd, kNoteFlushTimerId);
        KillTimer(hwnd, kNoteRevealTimerId);
        g_parkedNote = hwnd;
        if (IsWindowVisible(hwnd)) ShowWindow(hwnd, SW_HIDE);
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

    std::string BuildBootScript(const NoteState& st) {
        if (st.tagSearch) {
            return "window.__taskas_tag = '" +
                EscapeJsSingleQuoted(W2U8(st.tag)) + "';";
        }
        return "window.__taskas_note_id = '" +
            EscapeJsSingleQuoted(W2U8(st.id)) + "';";
    }

    std::string BuildFullHtml(const NoteState& st, std::wstring& outError) {
        UiHtml::Options opt;
        opt.indexHtmlPath = AppPaths::ExeDir() + L"ui\\index.html";

        // CSS темы: единый CSS-файл, тот же, что и для главного окна.
        opt.themeCss = ThemeStore::CurrentCss();

        // id заметки или тег поиска приходит из UI: экранируем для JS-строки,
        // чтобы через него нельзя было внедрить код в WebView2.
        opt.preBodyScript = BuildBootScript(st);

        // title приходит из UI — экранируем как HTML-текст.
        opt.htmlTitleUtf8 = EscapeHtml(W2U8(st.title));

        std::string html;
        if (!UiHtml::Build(opt, html, outError)) {
            return "";
        }
        return html;
    }

    // Fallback окна заметки: собрать HTML с внедрёнными CSS/JS и отдать в
    // NavigateToString. Вызывается, только если виртуальный хост недоступен
    // или не удалась регистрация скрипта с id заметки.
    void NavigateNoteFallback(const std::shared_ptr<NoteState>& sp) {
        if (!sp || !sp->alive.load() || !sp->webview) return;
        std::wstring buildErr;
        std::string html = BuildFullHtml(*sp, buildErr);
        std::wstring htmlW;
        if (html.empty()) {
            // Вместо пустого окна — понятное сообщение.
            OutputDebugStringW((L"[NativeNote] BuildFullHtml: " + buildErr +
                L"\n").c_str());
            htmlW = UiHtml::BuildDiagnosticPage(buildErr);
        }
        else {
            htmlW = Utf8ToW(html);
        }
        sp->webview->NavigateToString(htmlW.c_str());
        sp->initialized = true;
    }

    // Виртуальный хост окна заметки: https://taskas.local/ -> <ExeDir>\ui.
    // id заметки внедряем через AddScriptToExecuteOnDocumentCreated (то же
    // экранирование, что в BuildFullHtml). Навигацию начинаем ТОЛЬКО из
    // успешного callback регистрации: AddScript асинхронный, и вызов Navigate
    // сразу после него оставлял окно пустым (гонка). Callback удерживает
    // shared_ptr на состояние окна и проверяет alive (destroy-safe).
    // false — синхронный отказ API: вызывающий использует NavigateToString.
    bool NavigateNoteVirtualHost(const std::shared_ptr<NoteState>& sp,
        std::wstring& outError)
    {
        outError.clear();
        if (!sp || !sp->webview) {
            outError = L"no webview";
            return false;
        }
        wil::com_ptr<ICoreWebView2_3> webview3;
        if (FAILED(sp->webview->QueryInterface(IID_PPV_ARGS(&webview3))) ||
            !webview3) {
            outError = L"ICoreWebView2_3 unavailable";
            return false;
        }
        const std::wstring uiDir = AppPaths::ExeDir() + L"ui";
        if (FAILED(webview3->SetVirtualHostNameToFolderMapping(
            L"taskas.local", uiDir.c_str(),
            COREWEBVIEW2_HOST_RESOURCE_ACCESS_KIND_ALLOW))) {
            outError = L"SetVirtualHostNameToFolderMapping failed";
            return false;
        }
        const std::string script = BuildBootScript(*sp);
        const std::wstring scriptW = Utf8ToW(script);
        const HRESULT scriptHr = sp->webview->AddScriptToExecuteOnDocumentCreated(
            scriptW.c_str(),
            Callback<ICoreWebView2AddScriptToExecuteOnDocumentCreatedCompletedHandler>(
                [sp](HRESULT result, LPCWSTR scriptId) -> HRESULT {
                    if (!sp->alive.load() || !sp->webview) return S_OK;
                    if (SUCCEEDED(result) && scriptId && *scriptId) {
                        if (SUCCEEDED(sp->webview->Navigate(
                            L"https://taskas.local/index.html"))) {
                            sp->initialized = true;
                            return S_OK;
                        }
                        OutputDebugStringW(L"[NativeNote] virtual host Navigate "
                            L"failed - NavigateToString fallback\n");
                    }
                    else {
                        OutputDebugStringW(L"[NativeNote] AddScriptToExecute"
                            L"OnDocumentCreated failed - NavigateToString fallback\n");
                    }
                    NavigateNoteFallback(sp);
                    return S_OK;
                }).Get());
        if (FAILED(scriptHr)) {
            outError = L"AddScriptToExecuteOnDocumentCreated failed";
            return false;
        }
        return true;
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
    // JSON-объект language для SETTINGS/LANG_CHANGED (см. Lang.h).
    json BuildLanguageJson() {
        try {
            return json::parse(Lang_BuildPayloadJson());
        }
        catch (...) {
            return json::object();
        }
    }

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
        if (!j.is_object()) return S_OK;
        try {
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
        if (st->tagSearch && (type == "NOTE_UI_READY" ||
            type == "NOTE_FLUSH_RESULT" || type == "NOTE_SCROLL" ||
            type == "SAVE_NOTE_TEXT" || type == "RENAME_NOTE")) {
            // Окно поиска только читает заметки и открывает их.
            return S_OK;
        }
        if (type == "NOTE_UI_READY") {
            if (!st || !j.contains("payload") || !j["payload"].is_object())
                return S_OK;
            const auto& ready = j["payload"];
            const unsigned long long token =
                ready.value("token", (unsigned long long)0);
            const std::wstring readyId =
                U82W(ready.value("id", std::string{}));
            if (token != st->loadToken || readyId != st->id) return S_OK;
            st->pageReady = true;
            if (st->revealPending && st->hwnd) {
                st->revealPending = false;
                KillTimer(st->hwnd, kNoteRevealTimerId);
                if (st->controller) st->controller->put_IsVisible(TRUE);
            }
            if (st->prewarm && st->hwnd && IsWindow(st->hwnd) &&
                !IsWindowVisible(st->hwnd)) {
                ParkNoteWindow(st->hwnd, st);
            }
            return S_OK;
        }
        if (type == "NOTE_FLUSH_RESULT") {
            // Явный результат флаша при закрытии: ok — прячем окно в резерв
            // (или закрываем при выходе), иначе оставляем открытым
            // (конфликт/ошибка сохранения).
            bool ok = false;
            if (j.contains("payload") && j["payload"].is_object() &&
                j["payload"].contains("ok") && j["payload"]["ok"].is_boolean())
                ok = j["payload"]["ok"].get<bool>();
            if (st) {
                st->closePending = false;
                if (st->hwnd) KillTimer(st->hwnd, kNoteFlushTimerId);
                if (ok && st->hwnd) {
                    if (g_noteShutdown) DiscardNoteWindow(st->hwnd);
                    else ParkNoteWindow(st->hwnd, st);
                }
            }
            return S_OK;
        }

        if (type == "GET_NOTE_TEXT") {
            // Обычное окно читает только свою заметку; окно поиска — любую
            // заметку по id из запроса.
            std::wstring targetId = st->id;
            if (st->tagSearch) {
                targetId.clear();
                if (j.contains("payload") && j["payload"].is_object() &&
                    j["payload"].contains("id") && j["payload"]["id"].is_string()) {
                    targetId = U82W(j["payload"]["id"].get<std::string>());
                }
                if (!targetId.empty() && !NotesStore_IsValidId(targetId)) {
                    targetId.clear();
                }
            }
            std::wstring text;
            const bool hasText=NotesStore_GetLocalText(targetId, text);
            std::wstring modified;
            std::wstring folderId;
            std::wstring title;
            bool found=false;
            for (const auto& n : g_notes) {
                if (n.id == targetId) {
                    found=true;
                    title=n.title;
                    modified = n.modified;
                    folderId = n.folderId;
                    break;
                }
            }
            json reply;
            reply["type"] = "NOTE_TEXT";
            reply["payload"]["id"] = W2U8(targetId);
            reply["payload"]["text"] = W2U8(text);
            // Окно заметки получает заголовок сразу, не дожидаясь полного GET_NOTES.
            if (!title.empty()) reply["payload"]["title"] = W2U8(title);
            reply["payload"]["found"] = found;
            reply["payload"]["hasText"] = hasText;
            // Путь папки для шапки: окно заметки не грузит список папок.
            reply["payload"]["folderPath"] = W2U8(NoteFolderPath(folderId));
            // Поколение заметки: окно может сверять без лишних сохранений.
            if (!modified.empty()) reply["payload"]["modified"] = W2U8(modified);
            // Позиция прокрутки в режиме просмотра (локальная активность).
            int scrollPos = 0;
            int scrollMax = 0;
            NoteActivityInfo activity;
            if (!st->tagSearch && SqlStore::NoteActivity_Get(targetId, activity)) {
                scrollPos = activity.scrollPos;
                scrollMax = activity.scrollMax;
            }
            reply["payload"]["scrollPos"] = scrollPos;
            reply["payload"]["scrollMax"] = scrollMax;
            PostJson(st, reply);
            return S_OK;
        }
        if (type == "NOTE_SCROLL") {
            // Прокрутка preview: сохраняем только позицию, без view_count.
            int pos = 0;
            int maxPos = 0;
            if (j.contains("payload") && j["payload"].is_object()) {
                const auto& p = j["payload"];
                if (p.contains("pos") && p["pos"].is_number_integer())
                    pos = p["pos"].get<int>();
                if (p.contains("max") && p["max"].is_number_integer())
                    maxPos = p["max"].get<int>();
            }
            if (pos < 0) pos = 0;
            if (maxPos < 0) maxPos = 0;
            if (!SqlStore::NoteActivity_UpdateScroll(st->id, pos, maxPos)) {
                OutputDebugStringW((L"[NativeNote] note_activity scroll failed: " +
                    SqlStore::LastError() + L"\n").c_str());
            }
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
            if (!NotesStore_IsValidId(id)) {
                json err;
                err["type"] = "NOTE_SAVE_RESULT";
                err["payload"]["ok"] = false;
                err["payload"]["id"] = W2U8(id);
                err["payload"]["error"] = "invalid id";
                PostJson(st, err);
                return S_OK;
            }
            std::wstring title =
                U82W(j["payload"].value("title", std::string{}));
            if (title.empty() && id == st->id) title = st->title;

            // Defense-in-depth: сохранение без реального изменения текста
            // не должно двигать modified/updated_at/rev, писать в SQLite
            // и запускать синхронизацию. UI такие SAVE не отправляет, но
            // FLUSH_NOTE/старые версии/гонки могли — режем в нативном слое.
            NoteTextEdit::Backup backup;
            {
                const Note* cur = nullptr;
                for (const auto& n : g_notes) {
                    if (n.id == id) { cur = &n; break; }
                }
                if (cur) { backup.existed = true; backup.note = *cur; }
                if (cur && !NoteTextEdit::TextChanged(*cur, text)) {
                    json reply;
                    reply["type"] = "NOTE_SAVE_RESULT";
                    reply["payload"]["ok"] = true;
                    reply["payload"]["id"] = W2U8(id);
                    reply["payload"]["unchanged"] = true;
                    reply["payload"]["modified"] = W2U8(cur->modified);
                    reply["payload"]["cloudPending"] = false;
                    PostJson(st, reply);
                    OutputDebugStringW(L"[NativeNote] SAVE: unchanged - skipped\n");
                    return S_OK;
                }
            }

            // Текст — в памяти (SQLite); меняется только текст, его timestamp
            // и dirty-пометка note_texts. Метаданные не двигаются.
            const std::wstring nowTs = NotesStore_MakeId();
            bool textOk = false;
            std::wstring textTs;
            std::wstring metaTs;
            for (auto& n : g_notes) {
                if (n.id == id) {
                    const int changed = NoteTextEdit::Apply(n, L"", text, nowTs);
                    if (changed & 1) textTs = nowTs;
                    textOk = true;
                    break;
                }
            }
            if (!textOk) {
                g_notes.push_back(NoteTextEdit::MakeNew(
                    id, title.empty() ? id : title, text, nowTs));
                textTs = nowTs;
                metaTs = nowTs;
                textOk = true;
            }
            // Тексты + надгробия удалений — в SQLite одной транзакцией.
            const bool metaOk = NotesStore_SaveLocalRaw(g_notes, g_noteFolders,
                g_deletedNotes, g_deletedNoteFolders, nowTs);
            if (!metaOk) {
                // Откат: без него повтор с тем же текстом попал бы в ветку
                // «unchanged» и ответил бы ok=true, хотя правка не записана
                // и не помечена dirty (тихая потеря после перезапуска).
                if (backup.existed) {
                    for (auto& n : g_notes) {
                        if (n.id == id) { NoteTextEdit::Restore(n, backup); break; }
                    }
                }
                else {
                    g_notes.erase(std::remove_if(g_notes.begin(), g_notes.end(),
                        [&](const Note& n) { return n.id == id; }), g_notes.end());
                }
                OutputDebugStringW(L"[NativeNote] SAVE: persist failed - rolled back\n");
            }
            // Предупреждаем про серверный лимит текста (Unicode code points).
            if (metaOk && CodePointCountW(text) > kMaxNoteTextCodePoints) {
                App_SetStatus(Tr(L"lng_note_larger_1_mib_server_accept_text_saved"), false);
                OutputDebugStringW(L"[NativeNote] text exceeds server limit\n");
            }

            // Ответ в это окно
            const bool serverMode = (g_syncMode.load() == SyncMode::Server);
            if (textOk && metaOk) {
                if (!textTs.empty()) ServerSync::MarkNoteTextDirty(id);
                if (!metaTs.empty()) ServerSync::MarkNoteMetaDirty(id);
            }
            bool cloudPending = textOk && metaOk && serverMode &&
                ServerSync::IsConfigured();

            {
                json reply;
                reply["type"] = "NOTE_SAVE_RESULT";
                reply["payload"]["ok"] = textOk && metaOk;
                reply["payload"]["id"] = W2U8(id);
                reply["payload"]["cloudPending"] = cloudPending;   // NEW
                // Здесь текст реально изменился (unchanged=false) +
                // актуальное поколение заметки.
                reply["payload"]["unchanged"] = false;
                std::wstring replyModified;
                for (const auto& n : g_notes) if (n.id == id) { replyModified = n.modified; break; }
                const bool ok = textOk && metaOk;
                reply["payload"]["modified"] = W2U8(ok
                    ? (replyModified.empty() ? nowTs : replyModified)
                    : (backup.existed ? backup.note.modified : L""));
                if (!textOk) reply["payload"]["error"] = W2U8(Tr(L"lng_failed_update_note_text"));
                else if (!metaOk) {
                    reply["payload"]["error"] = W2U8(Tr(L"lng_failed_save_note"));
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
            return S_OK;
        }
        if (type == "RENAME_NOTE") {
            std::wstring id;
            auto replyError = [&](const std::wstring& message) -> HRESULT {
                json err;
                err["type"] = "NOTE_RENAME_RESULT";
                err["payload"]["ok"] = false;
                err["payload"]["id"] = W2U8(id);
                err["payload"]["error"] = W2U8(message);
                PostJson(st, err);
                return S_OK;
            };
            if (!j.contains("payload") || !j["payload"].is_object())
                return replyError(Tr(L"lng_failed_save_note"));
            id = U82W(j["payload"].value("id", std::string{}));
            std::wstring title = TrimWhitespaceW(
                U82W(j["payload"].value("title", std::string{})));
            if (id.empty() || !NotesStore_IsValidId(id))
                return replyError(Tr(L"lng_invalid_note_id_2"));
            if (title.empty())
                return replyError(Tr(L"lng_name_cannot_empty"));
            if (CodePointCountW(title) > kMaxNoteTitleCodePoints)
                return replyError(Tr(L"lng_failed_save_note"));

            Note* cur = nullptr;
            for (auto& n : g_notes) {
                if (n.id == id) { cur = &n; break; }
            }
            if (!cur) return replyError(Tr(L"lng_failed_save_note"));

            if (cur->title == title) {
                if (id == st->id) {
                    st->title = cur->title;
                    if (st->hwnd) SetWindowTextW(st->hwnd, st->title.c_str());
                }
                json reply;
                reply["type"] = "NOTE_RENAME_RESULT";
                reply["payload"]["ok"] = true;
                reply["payload"]["id"] = W2U8(id);
                reply["payload"]["title"] = W2U8(cur->title);
                reply["payload"]["modified"] = W2U8(cur->modified);
                reply["payload"]["unchanged"] = true;
                PostJson(st, reply);
                return S_OK;
            }

            NoteTextEdit::Backup backup;
            backup.existed = true;
            backup.note = *cur;
            const std::wstring nowTs = NotesStore_MakeId();
            cur->title = title;
            cur->modified = nowTs;
            const bool saved = NotesStore_SaveLocalRaw(g_notes, g_noteFolders,
                g_deletedNotes, g_deletedNoteFolders, nowTs);
            if (!saved) {
                NoteTextEdit::Restore(*cur, backup);
                return replyError(Tr(L"lng_failed_save_note"));
            }

            ServerSync::MarkNoteMetaDirty(id);
            const bool cloudPending = (g_syncMode.load() == SyncMode::Server) &&
                ServerSync::IsConfigured();
            if (cloudPending && g_hMainWnd && IsWindow(g_hMainWnd)) {
                PostMessage(g_hMainWnd, WM_APP_NOTES_SYNC_AFTER_SAVE, 0, 0);
            }
            if (id == st->id) {
                st->title = title;
                if (st->hwnd) SetWindowTextW(st->hwnd, st->title.c_str());
            }
            Ipc::NotifyNotesChanged();

            json reply;
            reply["type"] = "NOTE_RENAME_RESULT";
            reply["payload"]["ok"] = true;
            reply["payload"]["id"] = W2U8(id);
            reply["payload"]["title"] = W2U8(title);
            reply["payload"]["modified"] = W2U8(nowTs);
            reply["payload"]["cloudPending"] = cloudPending;
            PostJson(st, reply);
            return S_OK;
        }
        if (type == "OPEN_NOTE_WINDOW") {
            // Переход по [[ссылке]] из пользовательского Markdown-расширения.
            if (!j.contains("payload") || !j["payload"].is_object()) return S_OK;
            std::wstring id = U82W(j["payload"].value("id", std::string{}));
            std::wstring title = U82W(j["payload"].value("title", std::string{}));
            if (id.empty() || !NotesStore_IsValidId(id)) return S_OK;
            if (!SqlStore::NoteActivity_RecordOpen(id, NoteNowUnixMs())) {
                OutputDebugStringW((L"[NativeNote] note_activity open failed: " +
                    SqlStore::LastError() + L"\n").c_str());
            }
            NativeNoteWindow_Open(g_hMainWnd, id, title);
            return S_OK;
        }
        if (type == "OPEN_TAG_SEARCH") {
            if (!j.contains("payload") || !j["payload"].is_object()) return S_OK;
            const std::wstring tag = U82W(j["payload"].value("tag", std::string{}));
            NativeNoteWindow_OpenTagSearch(g_hMainWnd, tag);
            return S_OK;
        }
        if (type == "GET_NOTES") {
            std::vector<Note> notes;
            std::wstring ts;
            const bool loaded = NotesStore_LoadLocalRaw(notes, ts);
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
            if (!loaded) reply["payload"]["error"] = W2U8(Tr(L"lng_failed_load_notes"));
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
            reply["payload"]["markdown"]["CssFiles"] = W2U8(g_markdownCssFiles);
            reply["payload"]["markdown"]["JsFiles"] = W2U8(g_markdownJsFiles);
            reply["payload"]["markdown"]["JsEnabled"] = g_markdownJsEnabled;
            reply["payload"]["themes"] = json::object();
            reply["payload"]["colors"] = colors;
            reply["payload"]["css"] = ThemeStore::CurrentCss();
            reply["payload"]["language"] = BuildLanguageJson();
            PostJson(st, reply);
            return S_OK;
        }
        if (type == "GET_MARKDOWN_EXTRAS") {
            json reply = json::parse(Ipc::BuildMarkdownExtrasMessage());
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
            // Окно заметки не ведёт собственный цикл синхронизации: статус
            // ставится только по ответу на SAVE (см. NOTE_SAVED/NOTE_SYNCED).
            reply["payload"]["stage"] = 0;
            reply["payload"]["errorText"] = "";
            reply["payload"]["haveLastSync"] = false;
            PostJson(st, reply);
            return S_OK;
        }
        return S_OK;
        }
        catch (const std::exception& e) {
            OutputDebugStringA(("[NativeNote] handler exception: " + std::string(e.what()) + "\n").c_str());
            return S_OK;
        }
        catch (...) {
            OutputDebugStringW(L"[NativeNote] handler unknown exception\n");
            return S_OK;
        }
    }

    // ---------- WebView2 ----------
    void UpdateWebViewBounds(NoteState* st) {
        if (!st || !st->controller || !st->hwnd) return;
        RECT rc; GetClientRect(st->hwnd, &rc);
        // Отступ от краёв для ресайза + заголовок
        RECT bounds = { RESIZE_BORDER, RESIZE_BORDER, rc.right - RESIZE_BORDER, rc.bottom - RESIZE_BORDER };
        st->controller->put_Bounds(bounds);
    }

    // Внутренняя страница приложения — только собственная точка входа;
    // всё остальное (включая относительные ссылки и file:/about:/data:/blob:)
    // не должно уводить WebView с приложения.
    bool IsInternalAppUri(const std::wstring& uri) {
        if (uri.empty()) return false;
        if (uri == L"about:blank") return true;
        static const std::wstring kBase = L"https://taskas.local/index.html";
        if (uri.rfind(kBase, 0) != 0) return false;
        if (uri.size() == kBase.size()) return true;
        return uri[kBase.size()] == L'#' || uri[kBase.size()] == L'?';
    }

    bool IsTaskasLocalHostUri(const std::wstring& uri) {
        static const wchar_t* kPrefixes[] = {
            L"https://taskas.local/", L"http://taskas.local/"
        };
        for (const wchar_t* p : kPrefixes) {
            const size_t n = wcslen(p);
            if (uri.size() >= n && _wcsnicmp(uri.c_str(), p, n) == 0) return true;
        }
        return false;
    }

    HRESULT OnNavigationStarting(NoteState* st, ICoreWebView2*,
        ICoreWebView2NavigationStartingEventArgs* args)
    {
        if (!st || !st->alive.load() || !args) return S_OK;
        wil::unique_cotaskmem_string uri;
        if (FAILED(args->get_Uri(&uri)) || !uri) return S_OK;
        std::wstring u(uri.get());
        if (IsInternalAppUri(u)) return S_OK;
        // Запоминаем, что отменили переход сами: его завершение придёт как
        // «неудачная навигация» и не должно заменять страницу заметки.
        st->cancelledNavigations.fetch_add(1);
        args->put_Cancel(TRUE);
        // Несуществующие пути виртуального хоста приложения — не внешняя ссылка.
        if (IsTaskasLocalHostUri(u)) {
            OutputDebugStringW((L"[NativeNote] internal navigation cancelled: " + u + L"\n").c_str());
            return S_OK;
        }
        // Только безопасные схемы (см. UiHost).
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
            OutputDebugStringW((L"[NativeNote] external scheme rejected: " + u + L"\n").c_str());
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
                    sp->initError = Lang_Format(
                        Tr(L"lng_failed_create_webview2_environment"),
                        {{L"error", WebViewEnv::LastError()}});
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
                            wchar_t codeBuf[16] = {};
                            swprintf_s(codeBuf, L"%08X", (unsigned)result);
                            sp->initError = Lang_Format(
                                Tr(L"lng_failed_create_webview2_controller_0x"),
                                {{L"code", codeBuf}});
                            if (sp->hwnd) InvalidateRect(sp->hwnd, nullptr, TRUE);
                            return S_OK;
                        }
                        NoteState* st = sp.get();
                        st->controller = controller;
                        {
                            wil::com_ptr<ICoreWebView2Controller2> controller2;
                            if (SUCCEEDED(controller->QueryInterface(
                                IID_PPV_ARGS(&controller2))) && controller2) {
                                COREWEBVIEW2_COLOR bg{};
                                bg.A = 255;
                                bg.R = GetRValue(Theme::Bg);
                                bg.G = GetGValue(Theme::Bg);
                                bg.B = GetBValue(Theme::Bg);
                                controller2->put_DefaultBackgroundColor(bg);
                            }
                        }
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
                                        const std::wstring navErr = Lang_Format(
                                            Tr(L"lng_navigation_failed_status"),
                                            {{L"code", std::to_wstring((int)status)}});
                                        OutputDebugStringW((L"[NativeNote] " +
                                            navErr + L"\n").c_str());
                                        std::wstring diag = UiHtml::BuildDiagnosticPage(navErr);
                                        sp->webview->NavigateToString(diag.c_str());
                                    }
                                    return S_OK;
                                }).Get(),
                                    &sp->navCompletedToken);

                        // Основной путь: виртуальный хост. Навигацию начинаем
                        // только из успешного callback регистрации скрипта
                        // (NavigateNoteVirtualHost); при синхронном отказе API
                        // сразу идём в NavigateToString-фолбэк.
                        std::wstring vhError;
                        if (!NavigateNoteVirtualHost(sp, vhError)) {
                            OutputDebugStringW((L"[NativeNote] virtual host unavailable (" +
                                vhError + L") - NavigateToString fallback\n").c_str());
                            NavigateNoteFallback(sp);
                        }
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

    HWND CreateNoteWindowFromState(HWND parent, NoteState* st,
        int width, int height, bool show)
    {
        HINSTANCE hInst = parent
            ? (HINSTANCE)GetWindowLongPtr(parent, GWLP_HINSTANCE)
            : nullptr;
        if (!hInst) hInst = GetModuleHandle(nullptr);

        const DWORD style = WS_POPUP | WS_THICKFRAME | WS_MINIMIZEBOX |
            WS_MAXIMIZEBOX | WS_CLIPCHILDREN;
        HWND hwnd = CreateWindowExW(
            WS_EX_APPWINDOW, kNoteClass, st->title.c_str(),
            style,
            CW_USEDEFAULT, CW_USEDEFAULT, width, height,
            nullptr, nullptr, hInst, st);
        if (!hwnd) {
            // WM_CREATE не выполнялся — shared_ptr не создан, владеем вручную.
            delete st;
            return nullptr;
        }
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
        if (show) {
            ShowWindow(hwnd, SW_SHOW);
            UpdateWindow(hwnd);
            SetForegroundWindow(hwnd);
        }
        return hwnd;
    }

    HWND CreateNoteWindow(HWND parent, const std::wstring& noteId,
        const std::wstring& noteTitle, bool show)
    {
        NoteState* st = new NoteState();
        st->id = noteId;
        st->title = noteTitle.empty() ? noteId : noteTitle;
        st->prewarm = !show;
        return CreateNoteWindowFromState(parent, st, 920, 580, show);
    }

    HWND CreateTagSearchWindow(HWND parent, const std::wstring& tag) {
        NoteState* st = new NoteState();
        st->tagSearch = true;
        st->tag = tag;
        st->title = Lang_Format(Tr(L"lng_hashtag_search_window_tag"),
            {{L"tag", tag}});
        // Ширина как у окна заметки: список результатов читается удобнее.
        return CreateNoteWindowFromState(parent, st, 900, 620, true);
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
            if (st && st->tagSearch) {
                mmi->ptMinTrackSize.x = 600;
                mmi->ptMinTrackSize.y = 520;
            }
            else {
                mmi->ptMinTrackSize.x = 900;
                mmi->ptMinTrackSize.y = 560;
            }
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
        case WM_APP_NOTE_LANG_CHANGED: {
            if (st && st->alive.load() && st->webview) {
                json reply;
                reply["type"] = "LANG_CHANGED";
                reply["payload"] = BuildLanguageJson();
                PostJson(st, reply);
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
            // Titlebar не рисуется нативно: шапка живёт в React.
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
            if (wParam == kNoteRevealTimerId) {
                KillTimer(hwnd, kNoteRevealTimerId);
                if (st && st->revealPending && st->alive.load()) {
                    st->revealPending = false;
                    // UI не подтвердил новую заметку: старый DOM под новым
                    // заголовком показывать нельзя. Закрываем окно, а не
                    // раскрываем устаревшее содержимое.
                    OutputDebugStringW(
                        L"[NativeNote] reveal timeout: closing stale window\n");
                    PostMessage(hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
                }
                return 0;
            }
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
            // Окно поиска ничего не сохраняет и не паркуется в резерв.
            if (st && st->tagSearch) {
                KillTimer(hwnd, kNoteFlushTimerId);
                DestroyWindow(hwnd);
                return 0;
            }
            // UI при закрытии отправляет SAVE_NOTE_TEXT и сразу зовёт
            // window.close(). Сообщение доставляется асинхронно, поэтому
            // мгновенный DestroyWindow терял хвост правок. Просим UI
            // сохранить черновик и закрываем окно по таймеру/после сохранения.
            if (st && st->alive.load() && st->webview) {
                // Повторное закрытие во время флаша не должно уничтожать
                // окно с ещё не подтверждёнными правками.
                if (st->closePending) return 0;
                st->closePending = true;
                json flush;
                flush["type"] = "FLUSH_NOTE";
                PostJson(st, flush);
                // Страховка от зависшего WebView; штатно окно закрывается
                // после явного NOTE_FLUSH_RESULT.
                SetTimer(hwnd, kNoteFlushTimerId, 5000, nullptr);
                return 0;
            }
            KillTimer(hwnd, kNoteFlushTimerId);
            DestroyWindow(hwnd);
            return 0;
        case WM_DESTROY:
            KillTimer(hwnd, kNoteFlushTimerId);
            KillTimer(hwnd, kNoteRevealTimerId);
            if (g_parkedNote == hwnd) g_parkedNote = nullptr;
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
                    auto* releasePtr = new std::shared_ptr<NoteState>(dying);
                    if (!PostMessage(g_hNoteHostWnd ? g_hNoteHostWnd : owner,
                        WM_APP_NOTE_RELEASE, 0, (LPARAM)releasePtr)) {
                        // Главное окно уже уничтожено — освобождаем здесь,
                        // иначе shared_ptr и контроллер WebView2 утекут.
                        ReleaseNoteState(releasePtr);
                    }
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
    g_noteShutdown = true;
    int closing = 0;
    ForEachNoteWindow([force, &closing](HWND hwnd, NoteState* s) {
        ++closing;
        const bool hidden = !IsWindowVisible(hwnd) ||
            (s && (s->parked || s->prewarm));
        if (force || hidden || (s && s->tagSearch)) {
            PostMessage(hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
        }
        else {
            // Обычный WM_CLOSE: окно запросит у UI черновик и закроется.
            PostMessage(hwnd, WM_CLOSE, 0, 0);
        }
        });
    return closing;
}

void NativeNoteWindow_CloseByNoteId(const std::wstring& noteId, bool discard) {
    if (noteId.empty()) return;
    ForEachNoteWindow([&noteId, discard](HWND hwnd, NoteState* s) {
        if (!s || s->id != noteId) return;
        if (discard || s->parked || s->prewarm || !IsWindowVisible(hwnd)) {
            PostMessage(hwnd, WM_APP_NOTE_DISCARD_CLOSE, 0, 0);
        }
        else {
            PostMessage(hwnd, WM_CLOSE, 0, 0);
        }
        });
}

void NativeNoteWindow_BroadcastLangChanged() {
    ForEachNoteWindow([](HWND hwnd, NoteState*) {
        PostMessage(hwnd, WM_APP_NOTE_LANG_CHANGED, 0, 0);
        });
}

void NativeNoteWindow_Open(HWND parent, const std::wstring& noteId, const std::wstring& noteTitle) {
    if (g_noteShutdown) return;
    // Заголовок из памяти — источник истины: список в главном окне мог ещё
    // не получить NOTES_UPDATED после переименования.
    std::wstring effectiveTitle = noteTitle.empty() ? noteId : noteTitle;
    for (const auto& n : g_notes) {
        if (n.id == noteId && !n.title.empty()) {
            effectiveTitle = n.title;
            break;
        }
    }

    for (auto it = g_openWindows.begin(); it != g_openWindows.end(); ) {
        if (!IsWindow(*it)) it = g_openWindows.erase(it);
        else {
            NoteState* s = (NoteState*)GetWindowLongPtr(*it, GWLP_USERDATA);
            if (s && !s->tagSearch && !s->parked && !s->prewarm && s->id == noteId) {
                if (IsIconic(*it)) ShowWindow(*it, SW_RESTORE);
                SetForegroundWindow(*it);
                return;
            }
            ++it;
        }
    }

    if (g_parkedNote && IsWindow(g_parkedNote)) {
        NoteState* ps = (NoteState*)GetWindowLongPtr(g_parkedNote, GWLP_USERDATA);
        if (ps && ps->parked && ps->pageReady && ps->controller && ps->webview) {
            HWND hwnd = g_parkedNote;
            g_parkedNote = nullptr;
            ps->parked = false;
            ps->id = noteId;
            ps->title = effectiveTitle;
            ps->closePending = false;
            ps->revealPending = true;
            ps->pageReady = false;
            ++ps->loadToken;
            SetWindowTextW(hwnd, ps->title.c_str());
            KillTimer(hwnd, kNoteFlushTimerId);
            ps->controller->put_IsVisible(FALSE);
            json load;
            load["type"] = "NOTE_WINDOW_LOAD";
            load["payload"]["id"] = W2U8(noteId);
            load["payload"]["title"] = W2U8(ps->title);
            load["payload"]["token"] = ps->loadToken;
            PostJson(ps, load);
            ShowWindow(hwnd, SW_SHOWNORMAL);
            SetForegroundWindow(hwnd);
            SetTimer(hwnd, kNoteRevealTimerId, 2000, nullptr);
            return;
        }
        g_parkedNote = nullptr;
    }

    CreateNoteWindow(parent, noteId, effectiveTitle, true);
}

void NativeNoteWindow_OpenTagSearch(HWND parent, const std::wstring& rawTag) {
    if (g_noteShutdown) return;
    std::wstring tag = TrimWhitespaceW(rawTag);
    while (!tag.empty() && tag[0] == L'#') tag.erase(0, 1);
    tag = TrimWhitespaceW(tag);
    if (tag.empty() || CodePointCountW(tag) > 100) return;
    for (wchar_t ch : tag) {
        // Хештег не содержит пробелов и управляющих символов; это также
        // защищает заголовок окна и JS-строку с именем хештега.
        if (ch <= 0x20 || ch == 0x7F || ch == 0x2028 || ch == 0x2029) return;
    }

    for (auto it = g_openWindows.begin(); it != g_openWindows.end(); ) {
        if (!IsWindow(*it)) {
            it = g_openWindows.erase(it);
            continue;
        }
        NoteState* s = (NoteState*)GetWindowLongPtr(*it, GWLP_USERDATA);
        if (s && s->tagSearch &&
            CompareStringOrdinal(s->tag.c_str(), (int)s->tag.size(),
                tag.c_str(), (int)tag.size(), TRUE) == CSTR_EQUAL) {
            if (IsIconic(*it)) ShowWindow(*it, SW_RESTORE);
            else ShowWindow(*it, SW_SHOW);
            SetForegroundWindow(*it);
            return;
        }
        ++it;
    }

    CreateTagSearchWindow(parent, tag);
}

void NativeNoteWindow_Prewarm(HWND parent, const std::wstring& noteId, const std::wstring& noteTitle) {
    if (g_noteShutdown || noteId.empty()) return;
    if (g_parkedNote && IsWindow(g_parkedNote)) return;
    for (auto it = g_openWindows.begin(); it != g_openWindows.end(); ) {
        if (!IsWindow(*it)) {
            it = g_openWindows.erase(it);
            continue;
        }
        NoteState* s = (NoteState*)GetWindowLongPtr(*it, GWLP_USERDATA);
        if (s && (s->prewarm || s->parked)) return;
        ++it;
    }
    CreateNoteWindow(parent, noteId, noteTitle, false);
}
