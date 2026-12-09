// AppSettings.cpp — сохранение/загрузка настроек + пути приложения.
//
// Настройки живут в SQLite (таблица settings ключ/значение). JSON-файл
// config\settings.json читается только один раз при миграции (SqlStore).
#define NOMINMAX
#include <windows.h>
#include <shlobj.h>
#include <mutex>
#include "AppSettings.h"
#include "SqlStore.h"

#pragma comment(lib, "shell32.lib")

using std::wstring;

// =============================================================
// Глобальные настройки
// =============================================================
int          g_autoSaveMinutes = 10;
bool         g_saveOnExit = true;
bool         g_hideCompleted = false;
std::wstring g_pinHash;
// Тестовый выключатель PIN-диалога (settings.system.pinOn = false).
bool         g_pinOn = true;
// Соль и итерации PBKDF2 для PIN. Пустая соль = старый SHA-256 формат
// (апгрейдится при первом успешном входе, см. PinDialog.cpp).
std::wstring g_pinSalt;
int          g_pinIterations = 100000;
std::wstring g_lanRemoteIp;
std::wstring g_markdownCssFiles;
std::wstring g_markdownJsFiles;
bool         g_markdownJsEnabled = false;

// Сервер Taskas: адрес задаётся в настройках, логин/пароль — пустые по
// умолчанию. В публичном репозитории не должно быть боевого адреса.
std::wstring g_serverUrl;
std::wstring g_serverLogin;
std::wstring g_serverPassword;

std::wstring g_currentThemeSetting = L"Dark";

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

    std::wstring DataFile(const wchar_t* fileName) {
        std::wstring p = DataDir();
        if (p.empty()) return fileName;
        if (p.back() != L'\\') p += L'\\';
        p += fileName;
        return p;
    }

    std::wstring SettingsPath() {
        // Легаси-путь прежних версий. Папку config не создаём: она больше
        // не нужна, файл читается только если существовал до перехода на SQLite.
        std::wstring p = DataDir();
        if (!p.empty() && p.back() != L'\\') p += L'\\';
        p += L"config\\settings.json";
        return p;
    }

} // namespace AppPaths

// =============================================================
// AppSettings
// =============================================================
// ---- Мьютекс на запись ----
static std::mutex g_settingsSaveMutex;

// N2 (blocker): «можно ли писать настройки».
// false — settings.json существовал, но при миграции не разобран: запись
// дефолтов уничтожила бы pinHash/pinSalt/pinOn и креды сервера.
// true — настройки прочитаны успешно ИЛИ settings.json ещё нет.
static std::atomic<bool> g_settingsSafeToSave{ false };

bool AppSettings_SafeToSave() { return g_settingsSafeToSave.load(); }

// Общий помощник (H2, t34): копия файла рядом с меткой времени.
// Используется при миграции повреждённых tasks_local.json / notes_local.json
// / settings.json.
bool AppPaths::BackupFileWithDate(const std::wstring& path,
    std::wstring* outBackupName) {
    if (outBackupName) outBackupName->clear();
    if (path.empty()) return false;
    SYSTEMTIME st{};
    GetLocalTime(&st);
    wchar_t suffix[64] = {};
    swprintf_s(suffix, L".bad-%04d%02d%02d-%02d%02d%02d",
        st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond);
    std::wstring dest = path + suffix;
    if (CopyFileW(path.c_str(), dest.c_str(), FALSE)) {
        OutputDebugStringW((L"[Backup] копия сохранена: " + dest + L"\n").c_str());
        if (outBackupName) {
            // Для UI достаточно имени файла рядом с данными (без полного пути).
            const size_t slash = dest.find_last_of(L"\\/");
            *outBackupName = (slash == std::wstring::npos)
                ? dest : dest.substr(slash + 1);
        }
        return true;
    }
    OutputDebugStringW((L"[Backup] не удалось скопировать " + path + L"\n").c_str());
    return false;
}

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
        OutputDebugStringW(L"[AppSettings] Load: БД недоступна — запись запрещена\n");
        g_settingsSafeToSave = false;
        return false;
    }
    // N2: settings.json при миграции не разобран — писать настройки нельзя.
    g_settingsSafeToSave = SqlStore::SettingsWritable();
    if (!g_settingsSafeToSave) {
        OutputDebugStringW(L"[AppSettings] Load: settings.json повреждён — "
            L"запись настроек запрещена\n");
    }

    // Тестовый выключатель PIN: system.pinOn (совместимость — корневой pinOn).
    {
        std::wstring v;
        if (SqlStore::SettingsGet(L"system.pinOn", v)) g_pinOn = ParseBoolText(v, true);
        else if (SqlStore::SettingsGet(L"pinOn", v)) g_pinOn = ParseBoolText(v, true);
        else g_pinOn = true;
    }

    g_autoSaveMinutes = GetInt(L"system.autoSaveMinutes", 10);
    g_hideCompleted = GetBool(L"system.hideCompleted", false);
    g_lanRemoteIp = GetStr(L"system.lanRemoteIp", L"");
    g_saveOnExit = GetBool(L"system.saveOnExit", true);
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

    // N2: не затираем настройки, если settings.json при миграции не разобран.
    if (!g_settingsSafeToSave.load()) {
        OutputDebugStringW(L"[AppSettings] Save: пропущено (настройки не загружены)\n");
        return false;
    }
    if (!SqlStore::IsReady()) return false;

    std::vector<std::pair<std::wstring, std::wstring>> kv;
    kv.emplace_back(L"system.autoSaveMinutes", IntToW(g_autoSaveMinutes));
    kv.emplace_back(L"system.hideCompleted", BoolToW(g_hideCompleted));
    kv.emplace_back(L"system.lanRemoteIp", g_lanRemoteIp);
    // Тестовый выключатель PIN-диалога: "system.pinOn" = false отключает
    // запрос PIN при старте (для автотестов). В UI не отображается.
    kv.emplace_back(L"system.pinOn", BoolToW(g_pinOn));
    kv.emplace_back(L"system.saveOnExit", BoolToW(g_saveOnExit));
    kv.emplace_back(L"system.pinHash", g_pinHash);
    kv.emplace_back(L"system.pinSalt", g_pinSalt);
    kv.emplace_back(L"system.pinIterations", IntToW(g_pinIterations));
    kv.emplace_back(L"system.sync", IntToW((int)g_syncMode.load()));
    kv.emplace_back(L"system.theme", g_currentThemeSetting);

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
