// UiHost.h — RAII обёртка над WebView2 для нового React-UI.
// Загружает ui/index.html через NavigateToString с инлайн-скриптами
// и стилями (обход CORS при about:blank).
//
// Потокобезопасность:
//   - Инициализация и создание контроллера — асинхронно, в WebView2-потоке.
//   - UiHost_PostMessageToJs — можно вызывать из любого потока
//     (WebView2::PostWebMessageAsJson сам потокобезопасен).
//   - UiHost_OnMessageFromJs — колбэк ВСЕГДА приходит в WebView2-потоке.
//     Если нужно в главный — маршалируйте (PostMessage WM_APP_IPC).
//   - UiHost_SetBounds / SetVisible / Destroy — только из главного потока.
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
    // В случае false приложение продолжит работать в legacy-режиме
    // (вызывающая сторона должна проверить результат и откатиться).
    bool Initialize(HWND parent, const std::wstring& uiIndexPath);

    // Позиция и размеры (в клиентских координатах родителя).
    void SetBounds(int x, int y, int w, int h);

    // Показать/скрыть WebView2. Если скрыто — оно не рисуется и не ест CPU.
    
    // Готов ли WebView2 (загрузился ли HTML и всё, что нужно для IPC).
    
    // Отправить сообщение в JS (JSON-строка). Можно из любого потока.
    // Если WebView2 ещё не готов — сообщение игнорируется.
    void PostMessageToJs(const std::string& json);

    // Установить колбэк на сообщения из JS. Колбэк вызывается
    // в WebView2-потоке, НЕ в главном. Если нужно в главный — маршалируйте.
    void OnMessageFromJs(std::function<void(const std::string&)> handler);

    // Уничтожение (освобождает контроллер и окружение). Главный поток.
    void Destroy();

} // namespace UiHost