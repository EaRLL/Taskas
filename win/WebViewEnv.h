// WebViewEnv.h — единое окружение WebView2 на процесс.
//
// Несколько окружений (ICoreWebView2Environment) на одну user-data-папку
// не поддерживаются WebView2 и приводят к зависаниям/крашам при закрытии
// окон. Поэтому главное окно и все окна заметок используют это окружение.
#pragma once
#include <windows.h>
#include <functional>
#include <string>

struct ICoreWebView2Environment;

namespace WebViewEnv {

    // Асинхронно отдаёт общее окружение (создаётся при первом вызове).
    // Колбэк вызывается на UI-потоке; параметр — nullptr при ошибке.
    void Get(std::function<void(ICoreWebView2Environment*)> cb);

    // Последняя ошибка создания окружения (для диагностики в UI).
    std::wstring LastError();

} // namespace WebViewEnv
