// AppSettings.h — настройки приложения.
//
// Настройки хранятся в SQLite (DataDir()\data\taskas.db, таблица settings).
// Старый config\settings.json читается только при разовой миграции в SqlStore.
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

    // Полный путь к файлу в DataDir.
    std::wstring DataFile(const wchar_t* fileName);

    // Полный путь к settings.json (нужен только миграции в SqlStore).
    std::wstring SettingsPath();

    // Копия файла рядом с меткой времени: <path>.bad-ГГГГММДД-ЧЧММСС.
    // Нужна, когда файл существует, но не прочитан/не разобран (H2, t34).
    // outBackupName (необязательный) — имя созданной копии для сообщения UI.
    bool BackupFileWithDate(const std::wstring& pathW,
        std::wstring* outBackupName = nullptr);

    bool IsDirWritable(const std::wstring& dir);
    bool EnsureDir(const std::wstring& dir);
}

// =============================================================
// Глобальные настройки
// =============================================================
extern int          g_autoSaveMinutes;
extern bool         g_saveOnExit;
extern bool         g_hideCompleted;
extern std::wstring g_markdownCssFiles;
extern std::wstring g_markdownJsFiles;

// Разрешение исполнять содержимое markdown.JsFiles в UI.
// По умолчанию false: JS-файлы — это код, он исполняется в WebView, поэтому
// включение только явной галочкой в настройках ("markdown.JsEnabled": true).
// C++ по-прежнему отдаёт содержимое через GET_MARKDOWN_EXTRAS, но исполняет
// его UI только при этом флаге.
extern bool g_markdownJsEnabled;

extern std::wstring g_pinHash;

// Тестовый выключатель PIN-диалога. В настройках (UI) не показывается:
// задаётся только вручную в БД ключом "system.pinOn" = false.
// true (по умолчанию) — обычный вход по PIN; false — приложение стартует
// без запроса PIN (для автотестов/отладки), сам PIN при этом не меняется.
extern bool         g_pinOn;

// Соль и число итераций для PBKDF2. Если g_pinSalt пуст, значит хэш
// хранится в старом формате (просто SHA-256) — это автоматически
// апгрейдится при первом успешном вводе PIN.
extern std::wstring g_pinSalt;
extern int          g_pinIterations;

extern std::wstring g_lanRemoteIp;

// ---- Собственный сервер Taskas (taskas_server) ----
// Пароль хранится целиком, без шифрования, — решение владельца.
extern std::wstring g_serverUrl;        // адрес задаётся в настройках
extern std::wstring g_serverLogin;
extern std::wstring g_serverPassword;   // хранится целиком (решение владельца)

// Имя текущей темы ("Dark" | "Light" | "Nord" | ...).
extern std::wstring g_currentThemeSetting;

// =============================================================
// Публичный API
// =============================================================
// Читает настройки из SQLite (таблица settings). Вызывать после SqlStore::Init.
bool AppSettings_Load();
bool AppSettings_Save();

// true — настройки прочитаны (или их ещё нет) и запись безопасна.
// false — settings.json существует, но не был разобран при миграции:
// писать нельзя, иначе потерялись бы pinHash/pinSalt и креды сервера.
bool AppSettings_SafeToSave();

// Режим синхронизации может читаться фоновыми потоками синка, поэтому
// хранится атомарно (запись — только из главного потока при смене настроек).
extern std::atomic<SyncMode> g_syncMode;
