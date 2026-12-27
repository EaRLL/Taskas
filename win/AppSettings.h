// AppSettings.h — настройки приложения.
//
// Настройки хранятся в SQLite (DataDir()\data\taskas.db, таблица settings).
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <atomic>
#include "SyncMode.h"

// =============================================================
// Пути к файлам приложения
// =============================================================
namespace AppPaths {
    // Папка, где лежит .exe. Всегда с завершающим '\'.
    std::wstring ExeDir();

    // Папка для данных (exe или %APPDATA%\Taskas\).
    std::wstring DataDir();

    // Папка для тем: DataDir()\themes\  (создаётся).
    std::wstring ThemesDir();

    bool IsDirWritable(const std::wstring& dir);
    bool EnsureDir(const std::wstring& dir);
}

// =============================================================
// Глобальные настройки
// =============================================================
extern int          g_autoSaveMinutes;
extern bool         g_saveOnExit;
extern bool         g_hideCompleted;
// Быстрый поиск задач: строка с #хештегами/@метками через пробел.
extern std::wstring g_tasksQuickSearch;
// UTC-момент последней правки quick_search (клиентский формат) для LWW.
extern std::wstring g_tasksQuickSearchModified;
// Локальные настройки представления задач (не синхронизируются с сервером).
extern bool         g_tasksBoardOverdue;
extern bool         g_tasksBoardToday;
extern bool         g_tasksBoardTomorrow;
extern bool         g_tasksBoardLater;
extern bool         g_tasksBoardNone;
extern bool         g_tasksBoardFixedWidth;
extern int          g_tasksBoardFixedWidthPx;
extern std::wstring g_tasksBoardCustomColumns;
extern int          g_tasksScalePercent;
// Размер главного окна (локально; позиция не запоминается — окно центрируется).
extern int          g_windowWidth;
extern int          g_windowHeight;
extern std::wstring g_markdownCssFiles;
extern std::wstring g_markdownJsFiles;

// Разрешение исполнять содержимое markdown.JsFiles в UI.
// По умолчанию false: JS-файлы — это код, он исполняется в WebView, поэтому
// включение только явной галочкой в настройках ("markdown.JsEnabled": true).
// C++ отдаёт содержимое через GET_MARKDOWN_EXTRAS, но исполняет
// его UI только при этом флаге.
extern bool g_markdownJsEnabled;

extern std::wstring g_pinHash;

// Тестовый выключатель PIN-диалога. В настройках (UI) не показывается:
// задаётся только вручную в БД ключом "system.pinOn" = false.
// true (по умолчанию) — обычный вход по PIN; false — приложение стартует
// без запроса PIN (для автотестов/отладки), сам PIN при этом не меняется.
extern bool         g_pinOn;

// Соль и число итераций для PBKDF2-HMAC-SHA256 (см. PinDialog.cpp).
extern std::wstring g_pinSalt;
extern int          g_pinIterations;

// ---- Собственный сервер Taskas (taskas_server) ----
// Пароль хранится целиком, без шифрования, — решение владельца.
extern std::wstring g_serverUrl;        // адрес задаётся в настройках
extern std::wstring g_serverLogin;
extern std::wstring g_serverPassword;   // хранится целиком (решение владельца)

// Имя текущей темы ("Dark" | "Light" | "Nord" | ...).
extern std::wstring g_currentThemeSetting;

// Язык интерфейса (код словаря из DataDir()\data\lng, по умолчанию "ru").
// Ключ SQLite — language.current; словарь загружается через Lang_Load.
extern std::wstring g_language;

// =============================================================
// Публичный API
// =============================================================
// Читает настройки из SQLite (таблица settings). Вызывать после SqlStore::Init.
bool AppSettings_Load();
// Пишет настройки в SQLite. false — БД недоступна (запись не выполнена).
bool AppSettings_Save();

// Режим синхронизации может читаться фоновыми потоками синка, поэтому
// хранится атомарно (запись — только из главного потока при смене настроек).
extern std::atomic<SyncMode> g_syncMode;
