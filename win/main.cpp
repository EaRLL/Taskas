// main.cpp — точка входа и главное окно.
#define NOMINMAX
#include <windows.h>
#include <windowsx.h>
#include "Lang.h"
#include <dwmapi.h>
#include <uxtheme.h>
#include <commctrl.h>
#include <objbase.h>
#include <string>
#include <vector>
#include <atomic>

#include "version.h"
#include "resource.h"
#include "Theme.h"
#include "ThemeStore.h"
#include "Sha256.h"
#include "AppSettings.h"
#include "AppSync.h"
#include "PinDialog.h"
#include "UtfConv.h"
#include "NotesStore.h"
#include "CanvasStore.h"
#include "SyncMode.h"
#include "SqlStore.h"
#include "UiHost.h"
#include "IpcHandlers.h"
#include "NativeNoteWindow.h"
#include "ServerSync.h"
#include "ServerClient.h"

#include <gdiplus.h>
#pragma comment(lib, "gdiplus.lib")
#pragma comment(lib, "comctl32.lib")
#pragma comment(lib, "gdi32.lib")
#pragma comment(lib, "dwmapi.lib")
#pragma comment(lib, "uxtheme.lib")
#pragma comment(lib, "ole32.lib")

std::vector<Task> g_tasks;

HWND g_hMainWnd = nullptr;

static bool g_pendingExit = false;

// Таймеры выхода из приложения:
// 0xC10 — «дождались синка, закрываемся»;
// 0xC11 — «даём окнам заметок сохранить текст, затем закрываемся».
static const UINT_PTR kExitSyncTimerId = 0xC10;
static const UINT_PTR kExitNotesTimerId = 0xC11;
static int g_exitSyncTimerTicks = 0;
static int g_exitNotesTimerTicks = 0;

// Минимальный и стандартный размеры главного окна.
static constexpr int kMinWindowWidth = 1000;
static constexpr int kMinWindowHeight = 735;
static constexpr int kDefaultWindowWidth = 1040;
static constexpr int kDefaultWindowHeight = 735;

// ---- Центрирование окна на мониторе ----
static RECT GetMonitorWorkAreaFromCursor() {
    POINT pt;
    if (!GetCursorPos(&pt)) { pt.x = 0; pt.y = 0; }
    HMONITOR hMon = MonitorFromPoint(pt, MONITOR_DEFAULTTONEAREST);
    MONITORINFO mi = {}; mi.cbSize = sizeof(mi);
    if (GetMonitorInfoW(hMon, &mi)) return mi.rcWork;
    RECT rc{};
    SystemParametersInfoW(SPI_GETWORKAREA, 0, &rc, 0);
    return rc;
}

static void CenterWindowOnMonitor(HWND hwnd, int w, int h) {
    RECT area = GetMonitorWorkAreaFromCursor();
    int x = area.left + ((area.right - area.left) - w) / 2;
    int y = area.top + ((area.bottom - area.top) - h) / 2;
    SetWindowPos(hwnd, nullptr, x, y, 0, 0,
        SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
}

// Запоминаем только обычный (нераспахнутый) размер. При закрытии из
// максимизированного состояния вернётся последний нормальный размер.
static void RememberNormalWindowSize(HWND hwnd) {
    if (!hwnd || IsIconic(hwnd) || IsZoomed(hwnd)) return;
    RECT rc;
    if (!GetWindowRect(hwnd, &rc)) return;
    const int w = rc.right - rc.left;
    const int h = rc.bottom - rc.top;
    if (w >= kMinWindowWidth && h >= kMinWindowHeight) {
        g_windowWidth = w;
        g_windowHeight = h;
    }
}

// Сохранённый размер мог остаться от монитора с другой рабочей областью.
// Позиция при этом всё равно не запоминается — окно центрируется заново.
static void ClampRestoredWindowSize(int& w, int& h) {
    RECT area = GetMonitorWorkAreaFromCursor();
    const int maxW = area.right - area.left;
    const int maxH = area.bottom - area.top;
    if (w < kMinWindowWidth) w = kMinWindowWidth;
    if (h < kMinWindowHeight) h = kMinWindowHeight;
    if (maxW >= kMinWindowWidth && w > maxW) w = maxW;
    if (maxH >= kMinWindowHeight && h > maxH) h = maxH;
}

void App_BroadcastThemeChanged() {
    if (!g_hMainWnd) return;

    // DWM frame
    BOOL dark = (GetRValue(Theme::Bg) < 0x80);
    DwmSetWindowAttribute(g_hMainWnd, 20, &dark, sizeof(dark));

    InvalidateRect(g_hMainWnd, nullptr, TRUE);
    RedrawWindow(g_hMainWnd, nullptr, nullptr,
        RDW_INVALIDATE | RDW_FRAME | RDW_ALLCHILDREN | RDW_UPDATENOW);

    // Уведомить все окна заметок об изменении темы
    EnumThreadWindows(GetCurrentThreadId(), [](HWND hwnd, LPARAM) -> BOOL {
        wchar_t cls[64] = {};
        GetClassNameW(hwnd, cls, 64);
        if (wcscmp(cls, L"NativeNoteWindowClass") == 0) {
            PostMessage(hwnd, WM_APP_NOTE_THEME_CHANGED, 0, 0);
        }
        return TRUE;
        }, 0);
}

static void TryFinishInitialSync(HWND hwnd) {
    if (g_syncRunning.load()) return;
    // Не завершаем выход, пока идут загрузки файлов/прочие операции
    // (SyncCountGuard): иначе рабочие потоки останутся при разрушении
    // статических объектов процесса.
    if (App_ActiveSyncCount() > 0) return;

    if (g_initialSyncPhase.load()) {
        g_initialSyncPhase = false;
        g_lastSyncTime = App_NowTime();
        g_haveLastSync = true;
        g_statusBase.clear();
        g_statusIsError = false;
        App_SetSyncStage(SyncStage::Done);
        Ipc::NotifySyncStatus();   // NEW
    }

    if (g_pendingExit) {
        // Не выходим, пока открыты окна заметок — они ещё сохраняют
        // черновики. Принудительно закрываем их и проверяем ещё раз.
        if (NativeNoteWindow_OpenCount() > 0) {
            NativeNoteWindow_CloseAll(true);
            SetTimer(hwnd, kExitNotesTimerId, 250, nullptr);
            return;
        }
        KillTimer(hwnd, kExitSyncTimerId);
        DestroyWindow(hwnd);
    }
}

// Таймеры выхода: см. kExitSyncTimerId/kExitNotesTimerId в начале файла.

// Само закрытие главного окна (после всех флашей).
static void CloseMainWindowNow(HWND hwnd) {
    bool serverReady = (g_syncMode == SyncMode::Server) &&
        ServerSync::IsConfigured();
    bool needSync = g_saveOnExit && serverReady;

    if (needSync) {
        g_pendingExit = true;
        ShowWindow(hwnd, SW_HIDE);

        if (!g_syncRunning.load()) App_SaveTasksAsync(false);

        g_exitSyncTimerTicks = 0;
        SetTimer(hwnd, kExitSyncTimerId, 8000, nullptr);
        return;
    }
    DestroyWindow(hwnd);
}

LRESULT CALLBACK MainWndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    switch (msg) {
    case WM_NCCALCSIZE:
        if (wParam == TRUE) return 0;
        break;
    case WM_NCACTIVATE:
        return TRUE;

    case WM_APP_IPC: {
        Ipc::HandleOnMainThread(reinterpret_cast<std::string*>(lParam));
        return 0;
    }

    case WM_APP_IPC_JS_REPLY: {
        auto* s = reinterpret_cast<std::string*>(lParam);
        if (s) {
            UiHost::PostMessageToJs(*s);
            delete s;
        }
        return 0;
    }

    case WM_APP_DOWNLOAD_PICK_PATH:
        // Диалог «Сохранить как» из «Обмена» показываем на UI-потоке
        // (поток скачивания ждёт результат на событии).
        Ipc::HandleDownloadPickPath(lParam);
        return 0;

    case WM_APP_SYNC_START: {
        // Режим собственного сервера Taskas: цикл pull→apply→push.
        // Оффлайн-режим сети не требует — данные уже в SQLite.
        if (g_syncMode == SyncMode::Server) App_InitialSyncAsync();
        return 0;
    }

    case WM_APP_NOTES_SYNC_AFTER_SAVE:
        OutputDebugStringW(L"[Main] WM_APP_NOTES_SYNC_AFTER_SAVE received\n");
        if (g_syncMode == SyncMode::Server && ServerSync::IsConfigured()) {
            App_ServerSyncAsync();
        }
        return 0;

    case WM_APP_SYNC_DONE:
        App_OnSyncDone((SyncDonePayload*)lParam);
        Ipc::NotifyTasksChanged();
        Ipc::NotifyNotesChanged();
        Ipc::NotifySyncStatus();
        TryFinishInitialSync(hwnd);
        App_ServerResumeIfPending();   // отложенный запрос серверного синка
        return 0;
    case WM_NCHITTEST: {
        LRESULT hit = DefWindowProc(hwnd, msg, wParam, lParam);
        if (hit != HTCLIENT) return hit;
        POINT pt = { GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam) };
        RECT rcWin; GetWindowRect(hwnd, &rcWin);
        const int RESIZE_BORDER = 6;
        bool onLeft = pt.x < rcWin.left + RESIZE_BORDER;
        bool onRight = pt.x >= rcWin.right - RESIZE_BORDER;
        bool onTop = pt.y < rcWin.top + RESIZE_BORDER;
        bool onBottom = pt.y >= rcWin.bottom - RESIZE_BORDER;
        if (onTop && onLeft)     return HTTOPLEFT;
        if (onTop && onRight)    return HTTOPRIGHT;
        if (onBottom && onLeft)  return HTBOTTOMLEFT;
        if (onBottom && onRight) return HTBOTTOMRIGHT;
        if (onLeft)   return HTLEFT;
        if (onRight)  return HTRIGHT;
        if (onTop)    return HTTOP;
        if (onBottom) return HTBOTTOM;
        return HTCLIENT;
    }
    case WM_ACTIVATE:
    case WM_ACTIVATEAPP:
        InvalidateRect(hwnd, nullptr, FALSE);
        return DefWindowProc(hwnd, msg, wParam, lParam);
    case WM_CREATE: {
        g_hMainWnd = hwnd;
        Ipc::SetMainWindow(hwnd);
        NativeNoteWindow_SetHostWindow(hwnd);

        HINSTANCE hInst = (HINSTANCE)GetWindowLongPtr(hwnd, GWLP_HINSTANCE);
        (void)hInst;

        // Задачи/заметки уже загружены из SQLite в wWinMain.
        bool server = (g_syncMode == SyncMode::Server);
        bool serverReady = server && ServerSync::IsConfigured();

        if (!SqlStore::IsReady()) {
            // Без БД приложение не может ни читать, ни сохранять данные.
            App_SetSyncStage(SyncStage::Error,
                Lang_Format(Tr(L"lng_local_database_unavailable"),
                    {{L"error", SqlStore::LastError()}}));
        }
        else if (!server) {
            g_lastSyncTime = App_NowTime();
            g_haveLastSync = true;
            g_statusBase.clear();
            g_statusIsError = false;
            App_SetSyncStage(SyncStage::Idle);
        }
        else if (!serverReady) {
            // Режим собственного сервера: нужны url и учётные данные —
            // иначе сразу показываем, что настроить.
            App_SetSyncStage(SyncStage::Error,
                Tr(L"lng_taskas_server_fill_address_login_password_settings"));
        }

        SetTimer(hwnd, kAutoSaveTimerId, kAutoSaveTimerMs, nullptr);
        SetTimer(hwnd, kStatusTimerId, kStatusTimerMs, nullptr);

        std::wstring indexPath = AppPaths::ExeDir() + L"ui\\index.html";
        bool ok = UiHost::Initialize(hwnd, indexPath);
        if (ok) {
            UiHost::OnMessageFromJs([](const std::string& s) {
                Ipc::HandleMessage(s);
                });

            InvalidateRect(hwnd, nullptr, FALSE);
            OutputDebugStringW(L"[Main] React UI active\n");
        }
        else {
            OutputDebugStringW(L"[Main] failed to start UiHost\n");
        }

        if (server && serverReady) {
            g_initialSyncPhase = true;
            App_SetSyncStage(SyncStage::Connecting);
            PostMessage(hwnd, WM_APP_SYNC_START, 0, 0);
        }
        return 0;
    }

    case WM_SIZE: {
        // Кнопки окна живут в WebView-шапке; для ресайза оставляем тонкую рамку.
        const int RESIZE_BORDER = 6;
        RECT rc; GetClientRect(hwnd, &rc);
        int w = rc.right - RESIZE_BORDER * 2;
        int h = rc.bottom - RESIZE_BORDER * 2;
        if (w < 0) w = 0;
        if (h < 0) h = 0;
        UiHost::SetBounds(RESIZE_BORDER, RESIZE_BORDER, w, h);
        if (wParam == SIZE_RESTORED) RememberNormalWindowSize(hwnd);
        Ipc::NotifyWindowState();
        InvalidateRect(hwnd, nullptr, FALSE);
        return 0;
    }
    case WM_PAINT: {
        PAINTSTRUCT ps;
        HDC hdc = BeginPaint(hwnd, &ps);
        RECT rc; GetClientRect(hwnd, &rc);
        HBRUSH b = CreateSolidBrush(Theme::Bg);
        FillRect(hdc, &rc, b);
        DeleteObject(b);
        EndPaint(hwnd, &ps);
        return 0;
    }
    case WM_GETMINMAXINFO: {
        MINMAXINFO* mmi = (MINMAXINFO*)lParam;
        mmi->ptMinTrackSize.x = kMinWindowWidth;
        mmi->ptMinTrackSize.y = kMinWindowHeight;

        // Окно создано как WS_POPUP: без этого maximize растягивает его
        // на весь монитор и закрывает панель задач. Ограничиваем максимум
        // рабочей областью (rcWork), как у обычного окна.
        HMONITOR hMon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
        MONITORINFO mi = {}; mi.cbSize = sizeof(mi);
        if (hMon && GetMonitorInfoW(hMon, &mi)) {
            mmi->ptMaxPosition.x = mi.rcWork.left - mi.rcMonitor.left;
            mmi->ptMaxPosition.y = mi.rcWork.top - mi.rcMonitor.top;
            mmi->ptMaxSize.x = mi.rcWork.right - mi.rcWork.left;
            mmi->ptMaxSize.y = mi.rcWork.bottom - mi.rcWork.top;
        }
        return 0;
    }
    case WM_EXITSIZEMOVE: {
        // Размер сохраняем сразу по окончании перетаскивания/ресайза,
        // не дожидаясь закрытия приложения.
        RememberNormalWindowSize(hwnd);
        AppSettings_Save();
        return 0;
    }
    case WM_ERASEBKGND: {
        HDC hdc = (HDC)wParam;
        RECT rc; GetClientRect(hwnd, &rc);
        HBRUSH b = CreateSolidBrush(Theme::Bg);
        FillRect(hdc, &rc, b);
        DeleteObject(b);
        return 1;
    }
    case WM_CLOSE: {
        // Сначала закрываем окна заметок — каждое сохранит черновик
        // (см. NativeNoteWindow WM_CLOSE → флаш). Без этого при выходе
        // терялся набранный, но ещё не сохранённый текст.
        if (NativeNoteWindow_CloseAll(false) > 0) {
            g_pendingExit = true;
            SetTimer(hwnd, kExitNotesTimerId, 600, nullptr);
            return 0;
        }
        CloseMainWindowNow(hwnd);
        return 0;
    }

    case WM_TIMER:
        if (wParam == kExitNotesTimerId) {
            KillTimer(hwnd, kExitNotesTimerId);
            if (NativeNoteWindow_OpenCount() > 0 && g_exitNotesTimerTicks < 3) {
                // Окна не успели закрыться — закрываем принудительно и
                // повторяем проверку (не больше трёх раз).
                g_exitNotesTimerTicks++;
                NativeNoteWindow_CloseAll(true);
                SetTimer(hwnd, kExitNotesTimerId, 250, nullptr);
                return 0;
            }
            g_exitNotesTimerTicks = 0;
            g_pendingExit = false;
            CloseMainWindowNow(hwnd);
            return 0;
        }
        if (wParam == kExitSyncTimerId) {
            // Не убиваем процесс, пока в рабочих потоках идут запросы —
            // ждём (но не дольше ~3 дополнительных периодов), иначе рискуем
            // упасть при разрушении статических объектов под живыми потоками.
            if (App_ActiveSyncCount() > 0 && g_exitSyncTimerTicks < 3) {
                g_exitSyncTimerTicks++;
                return 0;
            }
            KillTimer(hwnd, kExitSyncTimerId);
            DestroyWindow(hwnd);
            return 0;
        }
        if (wParam == kAutoSaveTimerId) { App_OnAutoSaveTick(); return 0; }
        if (wParam == kStatusTimerId) {
            Ipc::NotifySyncStatus();
            return 0;
        }
        break;

    case WM_APP_NOTE_RELEASE:
        // Освобождение WebView2-контроллера закрытого окна заметки: иначе
        // shared_ptr и контроллер утекали бы на каждое закрытие окна.
        NativeNoteWindow_HandleRelease(lParam);
        return 0;

    case WM_DESTROY: {
        KillTimer(hwnd, kAutoSaveTimerId);
        KillTimer(hwnd, kStatusTimerId);
        KillTimer(hwnd, kExitSyncTimerId);
        KillTimer(hwnd, kExitNotesTimerId);

        UiHost::Destroy();

        // Настройки — в SQLite (если БД так и не открылась, Save вернёт false).
        RememberNormalWindowSize(hwnd);
        AppSettings_Save();

        // Финальный сброс локального состояния в SQLite.
        try { SqlStore::SaveTasks(g_tasks, g_deletedTasks); }
        catch (...) {}
        try { NotesStore_SaveLocal(); }
        catch (...) {}
        try { CanvasStore_SaveLocal(); }
        catch (...) {}

        // Закрываем WinHTTP-сессию сервера Taskas (запросы, ещё идущие в
        // рабочих потоках, доживут: дескриптор закроется после них).
        try { taskas_server::Shutdown(); }
        catch (...) {}

        // Дренаж отложенных освобождений WebView2-контроллеров окон
        // заметок — иначе shared_ptr/контроллер, уже стоящие в очереди,
        // утекут при выходе.
        {
            MSG pending;
            while (PeekMessageW(&pending, hwnd, WM_APP_NOTE_RELEASE,
                WM_APP_NOTE_RELEASE, PM_REMOVE)) {
                NativeNoteWindow_HandleRelease(pending.lParam);
            }
        }

        PostQuitMessage(0);
        return 0;
    }
    }
    return DefWindowProc(hwnd, msg, wParam, lParam);
}

// Manrope регистрируется в системной таблице шрифтов на время сеанса.
// Встроенный base64-шрифт в WebView2 приводит к зависанию загрузки данных,
// поэтому используем обычный local()-шрифт. RemoveFontResourceEx вызывается
// при штатном выходе; при аварийном — шрифт исчезнет после перезагрузки.
static std::wstring g_bundledFontPath;

static void UnregisterBundledFont() {
    if (!g_bundledFontPath.empty()) {
        RemoveFontResourceExW(g_bundledFontPath.c_str(), 0, nullptr);
        g_bundledFontPath.clear();
    }
}

static void RegisterBundledFont() {
    std::wstring path = AppPaths::ExeDir() + L"ui\\Manrope.ttf";
    if (GetFileAttributesW(path.c_str()) == INVALID_FILE_ATTRIBUTES) {
        OutputDebugStringW(L"[Font] ui\\Manrope.ttf not found; using Segoe UI\n");
        return;
    }
    int added = AddFontResourceExW(path.c_str(), 0, nullptr);
    if (added <= 0) {
        OutputDebugStringW(L"[Font] AddFontResourceEx failed; using Segoe UI\n");
        return;
    }
    g_bundledFontPath = path;
    std::atexit(UnregisterBundledFont);
}

int WINAPI wWinMain(HINSTANCE hInst, HINSTANCE, PWSTR, int nCmdShow) {
    // COM (STA) нужен WebView2-хосту. Деинициализация парная: CoUninitialize
    // вызывается на каждом пути выхода, но только если CoInitializeEx удался
    // (RPC_E_CHANGED_MODE и т.п. — инициализировал не наш поток).
    const HRESULT hrComInit = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    const bool comInitialized = SUCCEEDED(hrComInit);
    auto uninitCom = [comInitialized]() {
        if (comInitialized) CoUninitialize();
        };

    Gdiplus::GdiplusStartupInput gdiplusStartupInput;
    ULONG_PTR gdiplusToken = 0;
    Gdiplus::GdiplusStartup(&gdiplusToken, &gdiplusStartupInput, nullptr);

    INITCOMMONCONTROLSEX icc = { sizeof(icc),
        ICC_TAB_CLASSES | ICC_DATE_CLASSES | ICC_STANDARD_CLASSES };
    InitCommonControlsEx(&icc);

    // ThemeStore грузится один раз — после AppSettings_Load, иначе
    // первый вызов читает тему по дефолту и зря сканирует папку тем.
    // SQLite инициализируется ДО настроек: они тоже хранятся в БД.
    if (!SqlStore::Init()) {
        OutputDebugStringW((L"[Main] SQLite unavailable: " +
            SqlStore::LastError() + L"\n").c_str());
    }
    AppSettings_Load();

    // Manrope должен быть зарегистрирован до создания WebView2, иначе
    // браузерный процесс не увидит добавленный шрифт.
    RegisterBundledFont();
    // Окружение WebView2 стартует сразу: его запуск перекрывается с
    // загрузкой данных, PIN-диалогом и созданием главного окна.
    UiHost::PrewarmEnvironment();

    {
        std::wstring err;
        ThemeStore::Load(g_currentThemeSetting, err);
        if (!err.empty())
            OutputDebugStringW((L"[ThemeStore] load: " + err + L"\n").c_str());
    }

    // Локальная модель: задачи и заметки из SQLite в память.
    NotesStore_LoadLocal();
    CanvasStore_LoadLocal();
    SqlStore::LoadTasksIntoMemory();
    // Порядок строк в SQLite не обязан совпадать с сортировкой списка:
    // пересортировываем так же, как после любого изменения в UI.
    SortTasks();

    // Восстановить base_rev и outbox: первый синк процесса отправляет только
    // накопленные изменения, а не всё локальное состояние.
    ServerSync::RestoreFromStore();

    NativeNoteWindow_Register(hInst);

    // Тестовый режим: "system.pinOn" = false — стартуем без PIN.
    // PIN при этом не трогаем.
    if (g_pinOn) {
        bool createMode = g_pinHash.empty();
        std::wstring newHash;
        if (!PinDialog_Show(hInst, createMode, g_pinHash, newHash)) {
            Gdiplus::GdiplusShutdown(gdiplusToken);
            uninitCom();
            return 0;
        }
        if (createMode) {
            // Пустой pinHash — это «владельца ещё нет»: PIN создаётся заново.
            // Локальные данные при этом не стираются.
            g_pinHash = newHash;
        }
        // pinHash/pinSalt — в SQLite (при недоступной БД Save вернёт false).
        AppSettings_Save();
    }

    WNDCLASSEX wc = {};
    wc.cbSize = sizeof(wc);
    wc.style = CS_DBLCLKS;
    wc.lpfnWndProc = MainWndProc;
    wc.hInstance = hInst;
    wc.hIcon = (HICON)LoadImage(hInst, MAKEINTRESOURCE(IDI_APP_ICON),
        IMAGE_ICON, 0, 0, LR_DEFAULTSIZE | LR_SHARED);
    if (!wc.hIcon) wc.hIcon = LoadIcon(nullptr, IDI_APPLICATION);
    wc.hIconSm = (HICON)LoadImage(hInst, MAKEINTRESOURCE(IDI_APP_ICON),
        IMAGE_ICON, GetSystemMetrics(SM_CXSMICON), GetSystemMetrics(SM_CYSMICON),
        LR_DEFAULTCOLOR);
    if (!wc.hIconSm) wc.hIconSm = LoadIcon(nullptr, IDI_APPLICATION);
    wc.hCursor = LoadCursor(nullptr, IDC_ARROW);
    wc.hbrBackground = nullptr;
    wc.lpszClassName = L"AppMainClass";
    if (!RegisterClassEx(&wc)) {
        Gdiplus::GdiplusShutdown(gdiplusToken);
        uninitCom();
        return 0;
    }

    const DWORD kStyle = WS_POPUP | WS_THICKFRAME | WS_MINIMIZEBOX |
        WS_MAXIMIZEBOX | WS_CLIPCHILDREN;
    int windowW = g_windowWidth > 0 ? g_windowWidth : kDefaultWindowWidth;
    int windowH = g_windowHeight > 0 ? g_windowHeight : kDefaultWindowHeight;
    ClampRestoredWindowSize(windowW, windowH);
    g_windowWidth = windowW;
    g_windowHeight = windowH;
    HWND hwnd = CreateWindowEx(0, L"AppMainClass", L"Taskas", kStyle,
        CW_USEDEFAULT, CW_USEDEFAULT, windowW, windowH, nullptr, nullptr, hInst, nullptr);

    BOOL dark = (GetRValue(Theme::Bg) < 0x80);
    DwmSetWindowAttribute(hwnd, 20, &dark, sizeof(dark));
    enum { DWMWA_WINDOW_CORNER_PREFERENCE = 33, DWMWCP_ROUND = 2 };
    DWORD corner = DWMWCP_ROUND;
    DwmSetWindowAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, &corner, sizeof(corner));
    {
        RECT rc; GetWindowRect(hwnd, &rc);
        CenterWindowOnMonitor(hwnd, rc.right - rc.left, rc.bottom - rc.top);
    }

    ShowWindow(hwnd, nCmdShow);
    UpdateWindow(hwnd);

    MSG msg;
    while (GetMessage(&msg, nullptr, 0, 0)) {
        TranslateMessage(&msg);
        DispatchMessage(&msg);
    }
    SqlStore::Shutdown();
    Gdiplus::GdiplusShutdown(gdiplusToken);
    uninitCom();
    return 0;
}
