// AppSettings.cpp — сохранение/загрузка настроек + пути приложения.
//
// Настройки живут в SQLite (таблица settings ключ/значение).
#define NOMINMAX
#include <windows.h>
#include <shlobj.h>
#include <mutex>
#include "AppSettings.h"
#include "Lang.h"
#include "SqlStore.h"

#pragma comment(lib, "shell32.lib")

using std::wstring;

// =============================================================
// Глобальные настройки
// =============================================================
int          g_autoSaveMinutes = 10;
bool         g_saveOnExit = true;
bool         g_hideCompleted = false;
std::wstring g_tasksQuickSearch;
std::wstring g_tasksQuickSearchModified;
bool         g_tasksBoardOverdue = true;
bool         g_tasksBoardToday = true;
bool         g_tasksBoardTomorrow = true;
bool         g_tasksBoardLater = true;
bool         g_tasksBoardNone = true;
bool         g_tasksBoardFixedWidth = false;
int          g_tasksBoardFixedWidthPx = 400;
std::wstring g_tasksBoardCustomColumns = L"[]";
int          g_tasksScalePercent = 100;
int          g_windowWidth = 1040;
int          g_windowHeight = 735;
std::wstring g_pinHash;
// Тестовый выключатель PIN-диалога (settings.system.pinOn = false).
bool         g_pinOn = true;
// Соль и итерации PBKDF2 для PIN.
std::wstring g_pinSalt;
int          g_pinIterations = 100000;
std::wstring g_markdownCssFiles;
std::wstring g_markdownJsFiles;
bool         g_markdownJsEnabled = false;

// Сервер Taskas: адрес задаётся в настройках, логин/пароль — пустые по
// умолчанию. В публичном репозитории не должно быть боевого адреса.
std::wstring g_serverUrl;
std::wstring g_serverLogin;
std::wstring g_serverPassword;

std::wstring g_currentThemeSetting = L"Dark";

// Язык интерфейса: по умолчанию русский. Словарь читается Lang_Load.
std::wstring g_language = L"ru";

std::atomic<SyncMode> g_syncMode{ SyncMode::Offline };

// =============================================================
// AppPaths
// =============================================================
namespace AppPaths {

    std::wstring ExeDir() {
        wchar_t buf[MAX_PATH] = {};
        DWORD n = GetModuleFileNameW(nullptr, buf, MAX_PATH);
        if (n == 0 || n >= MAX_PATH) return L".\\";
        std::wstring p(buf, n);
        size_t pos = p.find_last_of(L"\\/");
        if (pos == std::wstring::npos) return L".\\";
        return p.substr(0, pos + 1);
    }

    bool IsDirWritable(const std::wstring& dir) {
        if (dir.empty()) return false;
        std::wstring test = dir;
        if (test.back() != L'\\') test += L'\\';
        test += L"__taskas_write_test.tmp";
        HANDLE h = CreateFileW(test.c_str(), GENERIC_WRITE, 0, nullptr,
            CREATE_ALWAYS, FILE_ATTRIBUTE_TEMPORARY | FILE_FLAG_DELETE_ON_CLOSE,
            nullptr);
        if (h == INVALID_HANDLE_VALUE) return false;
        CloseHandle(h);
        return true;
    }

    bool EnsureDir(const std::wstring& dir) {
        if (dir.empty()) return false;
        DWORD attr = GetFileAttributesW(dir.c_str());
        if (attr != INVALID_FILE_ATTRIBUTES && (attr & FILE_ATTRIBUTE_DIRECTORY))
            return true;
        int r = SHCreateDirectoryExW(nullptr, dir.c_str(), nullptr);
        return r == ERROR_SUCCESS || r == ERROR_ALREADY_EXISTS;
    }

    static std::wstring BuildAppDataDir() {
        PWSTR roaming = nullptr;
        std::wstring dir;
        if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_RoamingAppData, 0,
            nullptr, &roaming)) && roaming)
        {
            dir = roaming;
            CoTaskMemFree(roaming);
            if (!dir.empty() && dir.back() != L'\\') dir += L'\\';
            dir += L"Taskas\\";
        }
        else {
            wchar_t buf[MAX_PATH] = {};
            GetTempPathW(MAX_PATH, buf);
            dir = buf;
            if (!dir.empty() && dir.back() != L'\\') dir += L'\\';
            dir += L"Taskas\\";
        }
        EnsureDir(dir);
        return dir;
    }

    static std::wstring g_dataDirCache;
    static std::once_flag g_dataDirOnce;

    static void InitDataDir() {
        std::wstring exe = ExeDir();
        if (IsDirWritable(exe)) { g_dataDirCache = exe; return; }
        g_dataDirCache = BuildAppDataDir();
    }

    std::wstring DataDir() {
        std::call_once(g_dataDirOnce, InitDataDir);
        return g_dataDirCache;
    }

    std::wstring ThemesDir() {
        std::wstring d = DataDir();
        if (!d.empty() && d.back() != L'\\') d += L'\\';
        d += L"themes\\";
        EnsureDir(d);
        return d;
    }

} // namespace AppPaths

// =============================================================
// AppSettings
// =============================================================
// ---- Мьютекс на запись ----
static std::mutex g_settingsSaveMutex;

// =============================================================
// Чтение/запись ключей в SQLite
// =============================================================
namespace {

    std::wstring GetStr(const wchar_t* key, const wchar_t* def) {
        std::wstring v;
        if (SqlStore::SettingsGet(key, v)) return v;
        return def ? def : L"";
    }

    int GetInt(const wchar_t* key, int def) {
        std::wstring v;
        if (!SqlStore::SettingsGet(key, v)) return def;
        if (v.empty()) return def;
        try {
            const int parsed = std::stoi(v);
            return parsed;
        }
        catch (...) { return def; }
    }

    // Принимает bool/число/строку — настройку можно править руками в БД.
    bool ParseBoolText(const std::wstring& v, bool def) {
        if (v.empty()) return def;
        if (v == L"false" || v == L"0" || v == L"no" || v == L"off") return false;
        if (v == L"true" || v == L"1" || v == L"yes" || v == L"on") return true;
        return def;
    }

    bool GetBool(const wchar_t* key, bool def) {
        std::wstring v;
        if (!SqlStore::SettingsGet(key, v)) return def;
        return ParseBoolText(v, def);
    }

    std::wstring IntToW(int v) { return std::to_wstring(v); }
    std::wstring BoolToW(bool v) { return v ? L"true" : L"false"; }

} // namespace

// =============================================================
// Загрузка / сохранение
// =============================================================
bool AppSettings_Load() {
    OutputDebugStringW(L"[AppSettings] Load: SQLite settings\n");

    if (!SqlStore::IsReady()) {
        OutputDebugStringW(L"[AppSettings] Load: DB unavailable - settings not read\n");
        return false;
    }

    // Тестовый выключатель PIN: system.pinOn.
    {
        std::wstring v;
        if (SqlStore::SettingsGet(L"system.pinOn", v)) g_pinOn = ParseBoolText(v, true);
        else g_pinOn = true;
    }

    g_autoSaveMinutes = GetInt(L"system.autoSaveMinutes", 10);
    g_hideCompleted = GetBool(L"system.hideCompleted", false);
    g_saveOnExit = GetBool(L"system.saveOnExit", true);
    g_tasksQuickSearch = GetStr(L"tasks.quickSearch", L"");
    g_tasksQuickSearchModified = GetStr(L"tasks.quickSearchModified", L"");
    // Локальное представление задач: не синхронизируемые настройки.
    g_tasksBoardOverdue = GetBool(L"tasks.board.overdue", true);
    g_tasksBoardToday = GetBool(L"tasks.board.today", true);
    g_tasksBoardTomorrow = GetBool(L"tasks.board.tomorrow", true);
    g_tasksBoardLater = GetBool(L"tasks.board.later", true);
    g_tasksBoardNone = GetBool(L"tasks.board.none", true);
    g_tasksBoardFixedWidth = GetBool(L"tasks.board.fixedWidth", false);
    {
        const int width = GetInt(L"tasks.board.fixedWidthPx", 400);
        g_tasksBoardFixedWidthPx = width < 400 ? 400 : (width > 1500 ? 1500 : width);
    }
    g_tasksBoardCustomColumns = GetStr(L"tasks.board.customColumns", L"[]");
    if (g_tasksBoardCustomColumns.empty()) g_tasksBoardCustomColumns = L"[]";
    {
        const int scale = GetInt(L"tasks.scale", 100);
        g_tasksScalePercent = scale < 50 ? 50 : (scale > 150 ? 150 : scale);
    }
    // Размер окна. Позиция не хранится: при запуске окно центрируется.
    g_windowWidth = GetInt(L"window.width", 1040);
    g_windowHeight = GetInt(L"window.height", 735);
    g_pinHash = GetStr(L"system.pinHash", L"");
    g_pinSalt = GetStr(L"system.pinSalt", L"");
    {
        const int it = GetInt(L"system.pinIterations", 100000);
        if (it >= 10000 && it <= 10000000) g_pinIterations = it;
    }
    g_syncMode = (SyncMode)SyncMode_Clamp(GetInt(L"system.sync", 0));
    {
        const std::wstring th = GetStr(L"system.theme", L"Dark");
        if (!th.empty()) g_currentThemeSetting = th;
    }

    g_markdownCssFiles = GetStr(L"markdown.CssFiles", L"");
    g_markdownJsFiles = GetStr(L"markdown.JsFiles", L"");
    g_markdownJsEnabled = GetBool(L"markdown.JsEnabled", false);

    // Язык интерфейса: код из data\lng. Если словаря нет — Lang_Load сам
    // откатится на ru/исходные строки, поэтому настройку сохраняем фактическую.
    {
        const std::wstring lang = GetStr(L"language.current", L"ru");
        g_language = lang.empty() ? L"ru" : lang;
        std::wstring langErr;
        if (!Lang_Load(g_language, langErr) && !langErr.empty()) {
            OutputDebugStringW((L"[AppSettings] Lang: " + langErr + L"\n").c_str());
        }
        g_language = Lang_CurrentCode();
    }

    // Собственный сервер Taskas. Отсутствующие ключи — пустые строки
    // (кроме url: если ключа нет вовсе, остаётся адрес по умолчанию).
    {
        std::wstring v;
        if (SqlStore::SettingsGet(L"server.url", v)) g_serverUrl = v;
        if (SqlStore::SettingsGet(L"server.login", v)) g_serverLogin = v;
        if (SqlStore::SettingsGet(L"server.password", v)) g_serverPassword = v;
    }

    OutputDebugStringW(L"[AppSettings] Load: OK\n");
    return true;
}

bool AppSettings_Save() {
    std::lock_guard<std::mutex> lk(g_settingsSaveMutex);

    if (!SqlStore::IsReady()) return false;

    std::vector<std::pair<std::wstring, std::wstring>> kv;
    kv.emplace_back(L"system.autoSaveMinutes", IntToW(g_autoSaveMinutes));
    kv.emplace_back(L"system.hideCompleted", BoolToW(g_hideCompleted));
    kv.emplace_back(L"tasks.quickSearch", g_tasksQuickSearch);
    kv.emplace_back(L"tasks.quickSearchModified", g_tasksQuickSearchModified);
    // Локальные настройки представления задач (в серверной синхронизации
    // участвует только tasks.quickSearch, см. AppSync.cpp).
    kv.emplace_back(L"tasks.board.overdue", BoolToW(g_tasksBoardOverdue));
    kv.emplace_back(L"tasks.board.today", BoolToW(g_tasksBoardToday));
    kv.emplace_back(L"tasks.board.tomorrow", BoolToW(g_tasksBoardTomorrow));
    kv.emplace_back(L"tasks.board.later", BoolToW(g_tasksBoardLater));
    kv.emplace_back(L"tasks.board.none", BoolToW(g_tasksBoardNone));
    kv.emplace_back(L"tasks.board.fixedWidth", BoolToW(g_tasksBoardFixedWidth));
    kv.emplace_back(L"tasks.board.fixedWidthPx", IntToW(g_tasksBoardFixedWidthPx));
    kv.emplace_back(L"tasks.board.customColumns", g_tasksBoardCustomColumns);
    kv.emplace_back(L"tasks.scale", IntToW(g_tasksScalePercent));
    kv.emplace_back(L"window.width", IntToW(g_windowWidth));
    kv.emplace_back(L"window.height", IntToW(g_windowHeight));
    // Тестовый выключатель PIN-диалога: "system.pinOn" = false отключает
    // запрос PIN при старте (для автотестов). В UI не отображается.
    kv.emplace_back(L"system.pinOn", BoolToW(g_pinOn));
    kv.emplace_back(L"system.saveOnExit", BoolToW(g_saveOnExit));
    kv.emplace_back(L"system.pinHash", g_pinHash);
    kv.emplace_back(L"system.pinSalt", g_pinSalt);
    kv.emplace_back(L"system.pinIterations", IntToW(g_pinIterations));
    kv.emplace_back(L"system.sync", IntToW((int)g_syncMode.load()));
    kv.emplace_back(L"system.theme", g_currentThemeSetting);
    kv.emplace_back(L"language.current", g_language);

    kv.emplace_back(L"markdown.CssFiles", g_markdownCssFiles);
    kv.emplace_back(L"markdown.JsFiles", g_markdownJsFiles);
    // Разрешение исполнять JS из markdown.JsFiles (по умолчанию выключено).
    kv.emplace_back(L"markdown.JsEnabled", BoolToW(g_markdownJsEnabled));

    kv.emplace_back(L"server.url", g_serverUrl);
    kv.emplace_back(L"server.login", g_serverLogin);
    kv.emplace_back(L"server.password", g_serverPassword); // целиком, решение владельца
    // base_rev синхронизации хранится не здесь, а в sync_state (ServerSync).

    return SqlStore::SettingsSetMany(kv);
}
