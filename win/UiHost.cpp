// UiHost.cpp — реализация RAII-обёртки WebView2.
#define NOMINMAX
#include "UiHost.h"
#include "Lang.h"
#include "AppSettings.h"
#include "UiHtml.h"
#include "Theme.h"
#include "ThemeStore.h"
#include "WebViewEnv.h"

#include <windows.h>
#include <shellapi.h>
#include <wrl.h>
#include <wil/com.h>
#include "WebView2.h"

#include <string>
#include <filesystem>
#include <mutex>
#include <atomic>
#include <vector>
#include <algorithm>

using namespace Microsoft::WRL;

namespace UiHost {

    namespace {

        struct State {
            HWND          parent = nullptr;

            wil::com_ptr<ICoreWebView2Environment> env;
            wil::com_ptr<ICoreWebView2Controller>  controller;
            wil::com_ptr<ICoreWebView2>            webview;

            std::atomic<bool> ready{ false };
            std::atomic<bool> failed{ false };
            // Destroy() уже начался — обращения к webview/controller из
            // других потоков запрещены.
            std::atomic<bool> shuttingDown{ false };

            std::function<void(const std::string&)> onMessage;

            std::mutex            onMessageMutex;
            EventRegistrationToken webMessageToken{};
            EventRegistrationToken navCompletedToken{};
            EventRegistrationToken navStartingToken{};
            // Отменённые нами переходы по внешним ссылкам: их завершение
            // приходит как ошибка, но это не сбой загрузки UI.
            std::atomic<int> cancelledNavigations{ 0 };

            std::wstring uiIndexPath;

            int  pendingX = 0;
            int  pendingY = 0;
            int  pendingW = 0;
            int  pendingH = 0;
            bool hasPendingBounds = false;
        };

        static State g_state;

        static std::wstring Utf8ToW(const std::string& s) {
            if (s.empty()) return L"";
            int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(),
                nullptr, 0);
            if (len <= 0) return L"";
            std::wstring w((size_t)len, 0);
            MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(),
                &w[0], len);
            return w;
        }

        static void ShowDiagnostic(const std::wstring& text) {
            if (!g_state.webview) return;
            std::wstring html =
                L"<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                L"<style>"
                L"html,body{height:100%;margin:0;background:#1e1e1e;color:#e6e6e6;"
                L"font-family:'Segoe UI',sans-serif;font-size:14px;}"
                L".wrap{height:100%;display:flex;align-items:center;"
                L"justify-content:center;padding:24px;box-sizing:border-box;}"
                L".box{max-width:900px;white-space:pre-wrap;word-break:break-word;"
                L"background:#2d2d30;border:1px solid #3f3f46;border-radius:8px;"
                L"padding:16px;}"
                L".t{color:#e05050;font-weight:600;margin-bottom:8px;}"
                L"</style></head><body><div class=\"wrap\"><div class=\"box\">"
                L"<div class=\"t\">" + Tr(L"lng_uihost_failed_load_ui") + L"</div>"
                + text +
                L"</div></div></body></html>";
            g_state.webview->NavigateToString(html.c_str());
            g_state.failed = true;
        }

        // Виртуальный хост: https://taskas.local/ -> <ExeDir>\ui.
        // false — интерфейс ICoreWebView2_3/mapping недоступны, тогда остаётся
        // старый путь через NavigateToString (только как fallback).
        static bool NavigateVirtualHost() {
            if (!g_state.webview || g_state.uiIndexPath.empty()) return false;
            wil::com_ptr<ICoreWebView2_3> webview3;
            if (FAILED(g_state.webview->QueryInterface(IID_PPV_ARGS(&webview3))) ||
                !webview3) {
                return false;
            }
            const std::filesystem::path uiDir =
                std::filesystem::path(g_state.uiIndexPath).parent_path();
            if (uiDir.empty()) return false;
            if (FAILED(webview3->SetVirtualHostNameToFolderMapping(
                L"taskas.local", uiDir.c_str(),
                COREWEBVIEW2_HOST_RESOURCE_ACCESS_KIND_ALLOW))) {
                return false;
            }
            return SUCCEEDED(g_state.webview->Navigate(
                L"https://taskas.local/index.html"));
        }

        static void Navigate() {
            if (!g_state.webview) return;

            // Основной путь: виртуальный хост. Собранный UI вырос и больше не
            // помещается в лимит NavigateToString (E_INVALIDARG/белый экран).
            if (NavigateVirtualHost()) {
                OutputDebugStringW(L"[UiHost] Navigate via virtual host taskas.local\n");
                return;
            }
            OutputDebugStringW(L"[UiHost] virtual host unavailable - "
                L"NavigateToString fallback\n");

            // Fallback: общая сборка HTML с окнами заметок (UiHtml).
            UiHtml::Options opt;
            opt.indexHtmlPath = g_state.uiIndexPath;
            opt.themeCss = ThemeStore::CurrentCss();

            std::string html;
            std::wstring err;
            if (!UiHtml::Build(opt, html, err)) {
                OutputDebugStringW((L"[UiHost] Build failed: " + err + L"\n").c_str());
                ShowDiagnostic(err);
                return;
            }

            std::wstring htmlW = Utf8ToW(html);
            g_state.webview->NavigateToString(htmlW.c_str());
        }

        static HRESULT OnWebMessage(ICoreWebView2*,
            ICoreWebView2WebMessageReceivedEventArgs* args)
        {
            wil::unique_cotaskmem_string json;
            if (FAILED(args->get_WebMessageAsJson(&json)) || !json) {
                return S_OK;
            }
            std::wstring w(json.get());
            std::string u8;
            {
                int len = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(),
                    nullptr, 0, nullptr, nullptr);
                if (len > 0) {
                    u8.resize((size_t)len);
                    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(),
                        &u8[0], len, nullptr, nullptr);
                }
            }
            std::function<void(const std::string&)> cb;
            {
                std::lock_guard<std::mutex> lk(g_state.onMessageMutex);
                cb = g_state.onMessage;
            }
            if (cb) cb(u8);
            return S_OK;
        }

        static HRESULT OnNavCompleted(ICoreWebView2*,
            ICoreWebView2NavigationCompletedEventArgs* args)
        {
            BOOL ok = FALSE;
            if (args) args->get_IsSuccess(&ok);
            if (ok) {
                g_state.ready = true;
                OutputDebugStringW(L"[UiHost] navigation completed, UI ready\n");
            }
            else if (g_state.cancelledNavigations.load() > 0) {
                // Это мы отменили переход по внешней ссылке — не ошибка.
                g_state.cancelledNavigations.fetch_sub(1);
            }
            else {
                g_state.failed = true;
                COREWEBVIEW2_WEB_ERROR_STATUS status =
                    COREWEBVIEW2_WEB_ERROR_STATUS_UNKNOWN;
                if (args) args->get_WebErrorStatus(&status);
                std::wstring logMsg = L"[UiHost] navigation failed, status="
                    + std::to_wstring((int)status) + L"\n";
                OutputDebugStringW(logMsg.c_str());
            }
            return S_OK;
        }

        static std::wstring BuildAdditionalBrowserArgs() {
            return L"--disable-extensions --disable-features=ExtensionsToolbarMenu,ExtensionInstallVerification --no-first-run --disable-component-extensions-with-background-pages";
        }

        void EnsureBrowserArguments() {
            wchar_t existing[2048] = {};
            DWORD n = GetEnvironmentVariableW(
                L"WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS", existing, 2048);
            if (n == 0) {
                std::wstring args = BuildAdditionalBrowserArgs();
                SetEnvironmentVariableW(
                    L"WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS", args.c_str());
            }
        }

        // Внутренняя страница — только собственная точка входа; относительные
        // ссылки и file:/about:/data:/blob: не должны уводить WebView.
        static bool IsInternalAppUri(const std::wstring& uri) {
            if (uri.empty()) return false;
            if (uri == L"about:blank") return true;
            static const std::wstring kBase = L"https://taskas.local/index.html";
            if (uri.rfind(kBase, 0) != 0) return false;
            if (uri.size() == kBase.size()) return true;
            return uri[kBase.size()] == L'#' || uri[kBase.size()] == L'?';
        }

        static bool IsTaskasLocalHostUri(const std::wstring& uri) {
            static const wchar_t* kPrefixes[] = {
                L"https://taskas.local/", L"http://taskas.local/"
            };
            for (const wchar_t* p : kPrefixes) {
                const size_t n = wcslen(p);
                if (uri.size() >= n && _wcsnicmp(uri.c_str(), p, n) == 0) return true;
            }
            return false;
        }

        // Во внешнем обработчике открываем только безопасные схемы.
        // Иначе клик по ссылке мог запустить произвольный protocol handler
        // (ms-settings:, steam:, поиск и т.п.).
        static bool IsAllowedExternalScheme(const std::wstring& uri) {
            static const wchar_t* kSchemes[] = {
                L"http:", L"https:", L"mailto:", L"tel:"
            };
            for (const wchar_t* s : kSchemes) {
                const size_t n = wcslen(s);
                if (uri.size() >= n && _wcsnicmp(uri.c_str(), s, n) == 0)
                    return true;
            }
            return false;
        }

        static HRESULT OnNavigationStarting(ICoreWebView2*,
            ICoreWebView2NavigationStartingEventArgs* args)
        {
            if (!args) return S_OK;
            wil::unique_cotaskmem_string uri;
            if (FAILED(args->get_Uri(&uri)) || !uri) return S_OK;
            std::wstring u(uri.get());
            if (IsInternalAppUri(u)) return S_OK;
            g_state.cancelledNavigations.fetch_add(1);
            args->put_Cancel(TRUE);
            if (IsTaskasLocalHostUri(u)) {
                OutputDebugStringW((L"[UiHost] internal navigation cancelled: " + u + L"\n").c_str());
            }
            else if (IsAllowedExternalScheme(u)) {
                ShellExecuteW(nullptr, L"open", u.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
            }
            else {
                OutputDebugStringW((L"[UiHost] external scheme rejected: " + u + L"\n").c_str());
            }
            return S_OK;
        }

    } // namespace

    void PrewarmEnvironment() {
        EnsureBrowserArguments();
        WebViewEnv::Get([](ICoreWebView2Environment*) {});
    }

    bool Initialize(HWND parent, const std::wstring& uiIndexPath) {
        g_state.parent = parent;
        g_state.uiIndexPath = uiIndexPath;
        g_state.ready = false;
        g_state.failed = false;

        EnsureBrowserArguments();

        WebViewEnv::Get([](ICoreWebView2Environment* env) {
            if (!env) {
                g_state.failed = true;
                OutputDebugStringW(L"[UiHost] WebView2 environment failed\n");
                return;
            }
            g_state.env = env;

            HWND parent = g_state.parent;
            if (!parent || !IsWindow(parent)) {
                g_state.failed = true;
                return;
            }

            env->CreateCoreWebView2Controller(parent,
                Callback<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler>(
                    [](HRESULT result, ICoreWebView2Controller* controller) -> HRESULT {
                        if (FAILED(result) || !controller) {
                            g_state.failed = true;
                            OutputDebugStringW(L"[UiHost] CreateController failed\n");
                            return result;
                        }
                        g_state.controller = controller;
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
                        controller->get_CoreWebView2(&g_state.webview);

                        if (g_state.hasPendingBounds) {
                            RECT r = {
                                g_state.pendingX,
                                g_state.pendingY,
                                g_state.pendingX + g_state.pendingW,
                                g_state.pendingY + g_state.pendingH
                            };
                            g_state.controller->put_Bounds(r);
                        }
                        else {
                            RECT rc; GetClientRect(g_state.parent, &rc);
                            g_state.controller->put_Bounds(rc);
                        }

                        wil::com_ptr<ICoreWebView2Settings> settings;
                        g_state.webview->get_Settings(&settings);
                        if (settings) {
                            settings->put_AreDefaultContextMenusEnabled(FALSE);
                            // DevTools отключены: F12 не должен ронять процесс.
                            settings->put_AreDevToolsEnabled(FALSE);
                            // Не даём Chromium перехватывать Ctrl+B/I/S и др.
                            // (метод есть только в ICoreWebView2Settings3).
                            {
                                ComPtr<ICoreWebView2Settings3> s3;
                                if (SUCCEEDED(settings->QueryInterface(IID_PPV_ARGS(&s3))) && s3) {
                                    s3->put_AreBrowserAcceleratorKeysEnabled(FALSE);
                                }
                            }
                            settings->put_IsStatusBarEnabled(FALSE);
                            settings->put_AreDefaultScriptDialogsEnabled(FALSE);
                            settings->put_IsWebMessageEnabled(TRUE);
                            settings->put_IsBuiltInErrorPageEnabled(TRUE);
                        }

                        g_state.webview->add_WebMessageReceived(
                            Callback<ICoreWebView2WebMessageReceivedEventHandler>(
                                &OnWebMessage).Get(),
                            &g_state.webMessageToken);

                        g_state.webview->add_NavigationCompleted(
                            Callback<ICoreWebView2NavigationCompletedEventHandler>(
                                &OnNavCompleted).Get(),
                            &g_state.navCompletedToken);

                        g_state.webview->add_NavigationStarting(
                            Callback<ICoreWebView2NavigationStartingEventHandler>(
                                &OnNavigationStarting).Get(),
                            &g_state.navStartingToken);

                        Navigate();
                        return S_OK;
                    }).Get());
            });
        return true;
    }

    void SetBounds(int x, int y, int w, int h) {
        if (w < 0) w = 0;
        if (h < 0) h = 0;

        g_state.pendingX = x;
        g_state.pendingY = y;
        g_state.pendingW = w;
        g_state.pendingH = h;
        g_state.hasPendingBounds = true;

        if (g_state.controller) {
            RECT rc = { x, y, x + w, y + h };
            g_state.controller->put_Bounds(rc);
        }
    }

    void PostMessageToJs(const std::string& json) {
        // После начала Destroy() контроллер освобождается — обращения
        // из фоновых потоков (IPC-ответы) не должны к нему прикасаться.
        if (g_state.shuttingDown.load()) return;
        if (!g_state.webview || !g_state.ready.load()) return;
        std::wstring w;
        {
            int len = MultiByteToWideChar(CP_UTF8, 0, json.c_str(), (int)json.size(),
                nullptr, 0);
            if (len <= 0) return;
            w.resize((size_t)len);
            MultiByteToWideChar(CP_UTF8, 0, json.c_str(), (int)json.size(),
                &w[0], len);
        }
        g_state.webview->PostWebMessageAsJson(w.c_str());
    }

    void OnMessageFromJs(std::function<void(const std::string&)> handler) {
        std::lock_guard<std::mutex> lk(g_state.onMessageMutex);
        g_state.onMessage = std::move(handler);
    }

    void Destroy() {
        // Выставляем флаг ДО освобождения указателей, чтобы фоновые
        // потоки перестали вызывать PostMessageToJs (гонка на wil::com_ptr).
        g_state.shuttingDown = true;
        if (g_state.webview) {
            g_state.webview->remove_WebMessageReceived(g_state.webMessageToken);
            g_state.webview->remove_NavigationCompleted(g_state.navCompletedToken);
            g_state.webview->remove_NavigationStarting(g_state.navStartingToken);
        }
        // Close() корректно гасит контроллер: без него освобождение может
        // зависнуть в ожидании синхронизации с WebView2-потоком.
        if (g_state.controller) g_state.controller->Close();
        g_state.controller.reset();
        g_state.webview.reset();
        g_state.env.reset();
        g_state.ready = false;
        g_state.failed = false;
        g_state.parent = nullptr;
        g_state.hasPendingBounds = false;
    }

} // namespace UiHost
