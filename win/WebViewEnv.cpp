// WebViewEnv.cpp — реализация единого окружения WebView2.
#define NOMINMAX
#include "WebViewEnv.h"
#include "Lang.h"
#include "AppSettings.h"

#include <wrl.h>
#include <wil/com.h>
#include "WebView2.h"

#include <mutex>
#include <string>
#include <vector>
#include <functional>

using namespace Microsoft::WRL;

namespace {

    wil::com_ptr<ICoreWebView2Environment> g_env;
    bool g_initialized = false;
    bool g_creating = false;
    std::mutex g_mutex;
    std::vector<std::function<void(ICoreWebView2Environment*)>> g_waiters;
    std::wstring g_lastError;

}

void WebViewEnv::Get(std::function<void(ICoreWebView2Environment*)> cb) {
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        if (g_initialized) {
            if (g_env) cb(g_env.get());
            else cb(nullptr);
            return;
        }
        g_waiters.push_back(std::move(cb));
        if (g_creating) return;
        g_creating = true;
    }

    // Переменная задана один раз; если пользователь уже задал свои флаги —
    // не перетираем (см. UiHost: там свои настройки).
    std::wstring userDataFolder = AppPaths::DataDir() + L"WebView2";

    HRESULT hr = CreateCoreWebView2EnvironmentWithOptions(
        nullptr, userDataFolder.c_str(), nullptr,
        Callback<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler>(
            [](HRESULT result, ICoreWebView2Environment* env) -> HRESULT {
                std::vector<std::function<void(ICoreWebView2Environment*)>> waiters;
                wil::com_ptr<ICoreWebView2Environment> created;
                {
                    std::lock_guard<std::mutex> lk(g_mutex);
                    if (SUCCEEDED(result) && env) {
                        created = env;
                        g_env = env;
                        g_initialized = true;
                        g_lastError.clear();
                    }
                    else {
                        wchar_t codeBuf[16] = {};
                        swprintf_s(codeBuf, L"%08X", (unsigned)result);
                        g_lastError = Lang_Format(
                            Tr(L"lng_hresult_0x_calling"),
                            {{L"code", codeBuf},
                             {L"api", L"CreateCoreWebView2Environment"}});
                        // Не ставим g_initialized: следующий вызов попробует
                        // ещё раз (окружение могло не создаться из-за гонки
                        // с первым окном).
                        g_initialized = false;
                        g_creating = false;
                    }
                    if (g_initialized) g_creating = false;
                    waiters.swap(g_waiters);
                }
                for (auto& w : waiters) w(created.get());
                return S_OK;
            }).Get());

    if (FAILED(hr)) {
        std::vector<std::function<void(ICoreWebView2Environment*)>> waiters;
        {
            std::lock_guard<std::mutex> lk(g_mutex);
            wchar_t codeBuf[16] = {};
            swprintf_s(codeBuf, L"%08X", (unsigned)hr);
            g_lastError = Lang_Format(
                Tr(L"lng_hresult_0x_calling"),
                {{L"code", codeBuf},
                 {L"api", L"CreateCoreWebView2EnvironmentWithOptions"}});
            g_initialized = false;
            g_creating = false;
            waiters.swap(g_waiters);
        }
        for (auto& w : waiters) w(nullptr);
    }
}

std::wstring WebViewEnv::LastError() {
    std::lock_guard<std::mutex> lk(g_mutex);
    return g_lastError;
}
