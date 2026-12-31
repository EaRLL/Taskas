// IpcHandlers.h — обработка входящих IPC-сообщений от React-UI.
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>

// Сообщение в главное окно: обработать входящее IPC-сообщение в главном потоке.
constexpr UINT WM_APP_IPC = WM_APP + 200;

// Сообщение в главное окно: отправить в JS JSON-строку из главного потока.
constexpr UINT WM_APP_IPC_JS_REPLY = WM_APP + 201;

// Сообщение в главное окно: показать диалог «Сохранить как» для скачивания
// файла из «Обмена» (диалог обязан открываться на UI-потоке).
// lParam — внутренняя структура запроса (см. IpcHandlers.cpp).
constexpr UINT WM_APP_DOWNLOAD_PICK_PATH = WM_APP + 704;

namespace Ipc {

    void SetMainWindow(HWND hwnd);

    void HandleMessage(const std::string& jsonUtf8);

    void HandleOnMainThread(std::string* jsonUtf8);

    // Обработчик WM_APP_DOWNLOAD_PICK_PATH: показывает диалог и будит
    // ожидающий рабочий поток.
    void HandleDownloadPickPath(LPARAM lParam);

    // Отправить в JS актуальный статус синхронизации (SYNC_STATUS).
    void NotifySyncStatus();

    // Полный обновлённый SETTINGS в главный UI (например, после pull
    // quick_search с сервера — чипсы обновляются без перезапуска).
    void NotifySettingsChanged();

    // Разослать LANG_CHANGED: главный UI (IPC) и окна заметок (свои WebView2).
    void NotifyLangChanged();

    // Отправить в JS состояние окна (WINDOW_STATE: maximized).
    void NotifyWindowState();

    void NotifyTasksChanged();
    void NotifyNotesChanged();
    void NotifyCanvasesChanged();

    // Сериализованное сообщение MARKDOWN_EXTRAS (CSS/JS из настроек).
    // Нужно окнам заметок: они загружают пользовательские файлы сами.
    std::string BuildMarkdownExtrasMessage();

} // namespace Ipc
