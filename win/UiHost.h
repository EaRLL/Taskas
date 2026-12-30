// UiHost.h — RAII обёртка над WebView2 для нового React-UI.
// Загружает ui/index.html через NavigateToString с инлайн-скриптами
// и стилями (обход CORS при about:blank).
//
// Потокобезопасность:
//   - Инициализация и создание контроллера — асинхронно, в WebView2-потоке.
//   - PostMessageToJs — можно вызывать из любого потока
//     (WebView2::PostWebMessageAsJson сам потокобезопасен).
//   - OnMessageFromJs — колбэк ВСЕГДА приходит в WebView2-потоке.
//     Если нужно в главный — маршалируйте (PostMessage WM_APP_IPC).
//   - SetBounds / Destroy — только из главного потока.
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <functional>
#include <memory>

namespace UiHost {

    // Инициализация. uiIndexPath — полный путь к ui/index.html.
    // Родитель: окно, поверх клиентской области которого рисуется WebView2.
    // Возвращает false, если не удалось стартовать окружение WebView2
    // (нет Runtime, нет прав, не нашли index.html и т.п.).
    bool Initialize(HWND parent, const std::wstring& uiIndexPath);

    // Заранее поднять окружение WebView2, пока окно ещё не создано:
    // запуск браузерного процесса перекрывается с загрузкой данных и PIN.
    void PrewarmEnvironment();

    // Позиция и размеры (в клиентских координатах родителя).
    void SetBounds(int x, int y, int w, int h);

    // Отправить сообщение в JS (JSON-строка). Можно из любого потока.
    // Если WebView2 ещё не готов — сообщение игнорируется.
    void PostMessageToJs(const std::string& json);

    // Установить колбэк на сообщения из JS. Колбэк вызывается
    // в WebView2-потоке, НЕ в главном. Если нужно в главный — маршалируйте.
    void OnMessageFromJs(std::function<void(const std::string&)> handler);

    // Уничтожение (освобождает контроллер и окружение). Главный поток.
    void Destroy();

} // namespace UiHost
