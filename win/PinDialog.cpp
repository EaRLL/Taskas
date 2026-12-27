// PinDialog.cpp — окно ввода PIN-кода.
#define NOMINMAX
#include <windows.h>
#include <windowsx.h>
#include "Lang.h"
#include <dwmapi.h>
#include <string>
#include <gdiplus.h>

#include "Theme.h"
#include "Sha256.h"
#include "UtfConv.h"
#include "AppSettings.h"
#include "PinDialog.h"
#include "tests/PinAttemptPolicy.h"

#pragma comment(lib, "gdiplus.lib")
#pragma comment(lib, "dwmapi.lib")

using namespace Gdiplus;

// =============================================================
// Локальная кастомная кнопка (GDI+)
// =============================================================
namespace {

    const wchar_t* kClBtnClass = L"PinDialog_ClBtn";
    const UINT_PTR kBtnHoverTimerId = 0xC01;
    const UINT     kBtnHoverTimerMs = 15;

    struct ClBtnState {
        std::wstring text;
        bool accent = false;
        bool hover = false;
        bool pressed = false;
        int hoverAlpha = 0;
        int hoverTarget = 0;
        void (*onClick)(void*) = nullptr;
        void* userData = nullptr;
    };

    LRESULT CALLBACK ClBtn_WndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
        ClBtnState* st = (ClBtnState*)GetWindowLongPtr(hwnd, GWLP_USERDATA);
        switch (msg) {
        case WM_NCCREATE: {
            CREATESTRUCT* cs = (CREATESTRUCT*)lParam;
            st = (ClBtnState*)cs->lpCreateParams;
            SetWindowLongPtr(hwnd, GWLP_USERDATA, (LONG_PTR)st);
            return TRUE;
        }
        case WM_DESTROY:
            KillTimer(hwnd, kBtnHoverTimerId);
            if (st) delete st;
            return 0;
        case WM_ERASEBKGND: return 1;
        case WM_PAINT: {
            if (!st) return 0;
            PAINTSTRUCT ps;
            HDC hdc = BeginPaint(hwnd, &ps);
            RECT rc; GetClientRect(hwnd, &rc);
            int w = rc.right, h = rc.bottom;

            HDC memDC = CreateCompatibleDC(hdc);
            HBITMAP memBmp = CreateCompatibleBitmap(hdc, w, h);
            HBITMAP oldBmp = (HBITMAP)SelectObject(memDC, memBmp);

            // Фон панели под кнопкой (убирает чёрные углы)
            HBRUSH bgPanel = CreateSolidBrush(Theme::Panel);
            FillRect(memDC, &rc, bgPanel);
            DeleteObject(bgPanel);

            Graphics g(memDC);
            // Включаем максимальное сглаживание
            g.SetSmoothingMode(SmoothingModeAntiAlias);
            g.SetPixelOffsetMode(PixelOffsetModeHalf);
            g.SetCompositingMode(CompositingModeSourceOver);
            g.SetCompositingQuality(CompositingQualityHighQuality);
            g.SetInterpolationMode(InterpolationModeHighQualityBicubic);
            g.SetTextRenderingHint(TextRenderingHintClearTypeGridFit);

            // Цвета
            COLORREF bgCol = st->accent ? Theme::AccentNormalBg : Theme::BtnNormalBg;
            COLORREF borderCol = st->accent ? Theme::AccentNormalBorder : Theme::BtnNormalBorder;
            COLORREF txtCol = st->accent ? Theme::AccentNormalText : Theme::BtnNormalText;

            if (st->pressed) {
                bgCol = st->accent ? Theme::AccentPressedBg : Theme::BtnPressedBg;
                borderCol = st->accent ? Theme::AccentPressedBorder : Theme::BtnPressedBorder;
                txtCol = st->accent ? Theme::AccentNormalText : Theme::BtnHoverText;
            }
            else if (st->hoverAlpha > 0) {
                int t = st->hoverAlpha;
                auto lerp = [](int a, int b, int t) { return a + (b - a) * t / 255; };
                bgCol = RGB(
                    lerp(GetRValue(st->accent ? Theme::AccentNormalBg : Theme::BtnNormalBg), GetRValue(st->accent ? Theme::AccentHoverBg : Theme::BtnHoverBg), t),
                    lerp(GetGValue(st->accent ? Theme::AccentNormalBg : Theme::BtnNormalBg), GetGValue(st->accent ? Theme::AccentHoverBg : Theme::BtnHoverBg), t),
                    lerp(GetBValue(st->accent ? Theme::AccentNormalBg : Theme::BtnNormalBg), GetBValue(st->accent ? Theme::AccentHoverBg : Theme::BtnHoverBg), t)
                );
                borderCol = RGB(
                    lerp(GetRValue(st->accent ? Theme::AccentNormalBorder : Theme::BtnNormalBorder), GetRValue(st->accent ? Theme::AccentHoverBorder : Theme::BtnHoverBorder), t),
                    lerp(GetGValue(st->accent ? Theme::AccentNormalBorder : Theme::BtnNormalBorder), GetGValue(st->accent ? Theme::AccentHoverBorder : Theme::BtnHoverBorder), t),
                    lerp(GetBValue(st->accent ? Theme::AccentNormalBorder : Theme::BtnNormalBorder), GetBValue(st->accent ? Theme::AccentHoverBorder : Theme::BtnHoverBorder), t)
                );
                txtCol = st->accent ? Theme::AccentHoverText : Theme::BtnHoverText;
            }

            // Рисуем путь с отступом 1px от края, чтобы антиалиасинг не обрезался
            REAL inset = 1.0f;
            REAL wReal = (REAL)w - 2.0f * inset;
            REAL hReal = (REAL)h - 2.0f * inset;
            REAL radius = 10.0f;
            REAL d = radius * 2.0f;

            GraphicsPath path;
            path.StartFigure();
            path.AddArc(inset, inset, d, d, 180.0f, 90.0f);
            path.AddLine(inset + radius, inset, inset + wReal - radius, inset);
            path.AddArc(inset + wReal - d, inset, d, d, 270.0f, 90.0f);
            path.AddLine(inset + wReal, inset + radius, inset + wReal, inset + hReal - radius);
            path.AddArc(inset + wReal - d, inset + hReal - d, d, d, 0.0f, 90.0f);
            path.AddLine(inset + wReal - radius, inset + hReal, inset + radius, inset + hReal);
            path.AddArc(inset, inset + hReal - d, d, d, 90.0f, 90.0f);
            path.AddLine(inset, inset + hReal - radius, inset, inset + radius);
            path.CloseFigure();

            // Заливка
            SolidBrush br(Color(255, GetRValue(bgCol), GetGValue(bgCol), GetBValue(bgCol)));
            g.FillPath(&br, &path);

            // Рамка
            if (borderCol != bgCol) {
                Pen pen(Color(255, GetRValue(borderCol), GetGValue(borderCol), GetBValue(borderCol)), 1.0f);
                g.DrawPath(&pen, &path);
            }

            // Текст
            SolidBrush txtBr(Color(255, GetRValue(txtCol), GetGValue(txtCol), GetBValue(txtCol)));
            FontFamily ff(L"Segoe UI");
            Font font(&ff, 14.0f, FontStyleRegular, UnitPixel);
            StringFormat fmt;
            fmt.SetAlignment(StringAlignmentCenter);
            fmt.SetLineAlignment(StringAlignmentCenter);
            RectF rect(0, 0, (REAL)w, (REAL)h);
            g.DrawString(st->text.c_str(), -1, &font, rect, &fmt, &txtBr);

            BitBlt(hdc, 0, 0, w, h, memDC, 0, 0, SRCCOPY);
            SelectObject(memDC, oldBmp);
            DeleteObject(memBmp);
            DeleteDC(memDC);
            EndPaint(hwnd, &ps);
            return 0;
        }
        case WM_TIMER:
            if (wParam == kBtnHoverTimerId && st) {
                if (st->hoverAlpha < st->hoverTarget) {
                    st->hoverAlpha += 45;
                    if (st->hoverAlpha > st->hoverTarget) st->hoverAlpha = st->hoverTarget;
                }
                else if (st->hoverAlpha > st->hoverTarget) {
                    st->hoverAlpha -= 45;
                    if (st->hoverAlpha < st->hoverTarget) st->hoverAlpha = st->hoverTarget;
                }
                if (st->hoverAlpha == st->hoverTarget) KillTimer(hwnd, kBtnHoverTimerId);
                InvalidateRect(hwnd, nullptr, FALSE);
                return 0;
            }
            break;
        case WM_MOUSEMOVE:
            if (st && !st->hover) {
                st->hover = true;
                st->hoverTarget = 255;
                SetTimer(hwnd, kBtnHoverTimerId, kBtnHoverTimerMs, nullptr);
                TRACKMOUSEEVENT tme = { sizeof(tme) };
                tme.dwFlags = TME_LEAVE;
                tme.hwndTrack = hwnd;
                TrackMouseEvent(&tme);
                InvalidateRect(hwnd, nullptr, FALSE);
            }
            return 0;
        case WM_MOUSELEAVE:
            if (st) {
                st->hover = false;
                st->pressed = false;
                st->hoverTarget = 0;
                SetTimer(hwnd, kBtnHoverTimerId, kBtnHoverTimerMs, nullptr);
                InvalidateRect(hwnd, nullptr, FALSE);
            }
            return 0;
        case WM_LBUTTONDOWN:
            if (st) {
                st->pressed = true;
                SetCapture(hwnd);
                InvalidateRect(hwnd, nullptr, FALSE);
            }
            return 0;
        case WM_LBUTTONUP:
            if (st && st->pressed) {
                st->pressed = false;
                ReleaseCapture();
                POINT pt; GetCursorPos(&pt);
                RECT rc; GetWindowRect(hwnd, &rc);
                if (PtInRect(&rc, pt) && st->onClick) st->onClick(st->userData);
                InvalidateRect(hwnd, nullptr, FALSE);
            }
            return 0;
        case WM_SETCURSOR:
            if (LOWORD(lParam) == HTCLIENT) {
                SetCursor(LoadCursor(nullptr, IDC_HAND));
                return TRUE;
            }
            break;
        }
        return DefWindowProc(hwnd, msg, wParam, lParam);
    }

    HWND ClBtn_Create(HWND parent, HINSTANCE hInst, const wchar_t* text,
        int x, int y, int w, int h, void (*onClick)(void*), void* userData,
        bool accent = false)
    {
        static bool registered = false;
        if (!registered) {
            WNDCLASS wc = {};
            wc.lpfnWndProc = ClBtn_WndProc;
            wc.hInstance = hInst;
            wc.lpszClassName = kClBtnClass;
            wc.hCursor = LoadCursor(nullptr, IDC_HAND);
            wc.hbrBackground = nullptr;
            RegisterClass(&wc);
            registered = true;
        }
        ClBtnState* st = new ClBtnState();
        st->text = text;
        st->accent = accent;
        st->onClick = onClick;
        st->userData = userData;
        return CreateWindowEx(0, kClBtnClass, L"", WS_CHILD | WS_VISIBLE,
            x, y, w, h, parent, nullptr, hInst, st);
    }

    // ----- Состояние PinDialog -----
    struct PinState {
        bool createMode = false;
        std::wstring expectedHash;
        std::wstring entered;
        bool confirmed = false;
        bool errorShown = false;
        HFONT hFontTitle = nullptr;
        HFONT hFontBody = nullptr;
        HWND hField = nullptr;
        HWND hBtnOk = nullptr;
        HWND hBtnCancel = nullptr;
        bool borderFlashOn = false;
        int borderFlashLeft = 0;
        // Число неверных попыток ввода PIN — для нарастающей задержки.
        PinAttemptPolicy::State attempts;
        // Текущая серия ввода уже засчитана как одна неудачная попытка:
        // промежуточные префиксы более длинного PIN не считаются отдельно.
    };

    const wchar_t* kPinClass = L"PinDialogClass";
    const wchar_t* kPinFieldClass = L"PinDialogFieldClass";
    const int DLG_W = 420;
    const int DLG_H = 270;
    const int PAD = 28;
    const int LABEL_H = 24;
    const int FIELD_H = 60;
    const int BTN_H = 42;
    const int BTN_W = 150;
    const int PIN_MIN = 4;
    const int PIN_MAX = 8;
    const UINT_PTR kFlashTimerId = 0xB70;
    // Соль PBKDF2 — ровно 16 байт, то есть 32 hex-символа.
    const size_t kPinSaltHexLen = 32;

    // Строка состоит только из hex-цифр (пустая строка — тоже "только из hex").
    bool IsHexDigits(const std::wstring& s) {
        for (wchar_t c : s) {
            const bool hex = (c >= L'0' && c <= L'9') ||
                (c >= L'a' && c <= L'f') || (c >= L'A' && c <= L'F');
            if (!hex) return false;
        }
        return true;
    }

    // Проверка формата соли PIN. Соль другой длины или не hex (в т.ч. пустая,
    // если параметры PIN ещё не созданы) не годится для PBKDF2: такой вход
    // считается неверным, а не «совпавшим по короткой соли».
    bool IsValidPinSalt(const std::wstring& salt) {
        return salt.size() == kPinSaltHexLen && IsHexDigits(salt);
    }

    // Нарастающая задержка после засчитанной неудачной серии ввода PIN.
    void ApplyPinDelay(PinState* st) {
        if (!st) return;
        const int delayMs = PinAttemptPolicy::DelayMs(st->attempts);
        if (delayMs > 0) Sleep((DWORD)delayMs);
    }

    // Новая соль в виде 32 hex-символов. Пустая строка — сбой BCryptGenRandom.
    std::wstring MakePinSalt() {
        const std::string hex = Sha256_MakeSaltHex();
        if (hex.size() != kPinSaltHexLen) return L"";
        return U82W(hex);
    }

    // Хэш введённого PIN: PBKDF2-HMAC-SHA256 с 16-байтной солью из настроек.
    // Если соль отсутствует или её формат неверен, возвращаем пустой хэш:
    // он не совпадёт ни с одним сохранённым, и вход будет отклонён.
    std::string HashPinNow(const std::wstring& entered) {
        if (!IsValidPinSalt(g_pinSalt)) {
            OutputDebugStringW(L"[PinDialog] PIN salt missing or malformed - login rejected\n");
            return "";
        }
        std::string utf8 = W2U8(entered);
        unsigned it = g_pinIterations > 0 ? (unsigned)g_pinIterations : 100000u;
        return Sha256_Pbkdf2Hex(utf8, W2U8(g_pinSalt), it);
    }

    // Ожидаемый хэш хранится как ASCII hex в std::wstring.
    std::string ExpectedHashAscii(const std::wstring& w) {
        return W2U8(w);
    }

    void PinField_Paint(HWND hwnd) {
        PAINTSTRUCT ps; HDC hdc = BeginPaint(hwnd, &ps);
        RECT rc; GetClientRect(hwnd, &rc);
        int w = rc.right, h = rc.bottom;

        HDC memDC = CreateCompatibleDC(hdc);
        HBITMAP memBmp = CreateCompatibleBitmap(hdc, w, h);
        HBITMAP oldBmp = (HBITMAP)SelectObject(memDC, memBmp);

        // Сначала фон панели: иначе в углах скруглённого поля остаются
        // белые артефакты (прямоугольник EditBg за пределами RoundRect).
        HBRUSH bg = CreateSolidBrush(Theme::Panel);
        FillRect(memDC, &rc, bg); DeleteObject(bg);

        PinState* s = (PinState*)GetWindowLongPtr(hwnd, GWLP_USERDATA);
        bool flash = (s && s->borderFlashOn);

        HPEN pen = CreatePen(PS_SOLID, flash ? 2 : 1,
            flash ? Theme::StatusErrorText : Theme::Border);
        HBRUSH editBg = CreateSolidBrush(Theme::EditBg);
        HPEN oldPen = (HPEN)SelectObject(memDC, pen);
        HBRUSH oldBr = (HBRUSH)SelectObject(memDC, editBg);
        RoundRect(memDC, 0, 0, w, h, 20, 20);
        SelectObject(memDC, oldBr);
        SelectObject(memDC, oldPen);
        DeleteObject(pen);
        DeleteObject(editBg);

        if (s) {
            Graphics g(memDC);
            g.SetSmoothingMode(SmoothingModeAntiAlias);
            int n = (int)s->entered.size();
            if (n > 0) {
                const int dotR = 6, gap = 18;
                int startX = (w - (n - 1) * gap) / 2;
                int cy = h / 2;
                SolidBrush dotBr(Color(255, GetRValue(Theme::EditText), GetGValue(Theme::EditText), GetBValue(Theme::EditText)));
                for (int i = 0; i < n; ++i) {
                    int cx = startX + i * gap;
                    g.FillEllipse(&dotBr, (REAL)(cx - dotR), (REAL)(cy - dotR),
                        (REAL)(dotR * 2), (REAL)(dotR * 2));
                }
            }
            if (GetFocus() == hwnd) {
                const int gap = 18;
                int startX = (n == 0) ? (w / 2) : ((w - (n - 1) * gap) / 2 + n * gap);
                int cy = h / 2;
                Pen caretPen(Color(255, GetRValue(Theme::Accent), GetGValue(Theme::Accent), GetBValue(Theme::Accent)), 2.0f);
                g.DrawLine(&caretPen, (REAL)startX, (REAL)(cy - 12), (REAL)startX, (REAL)(cy + 12));
            }
        }
        BitBlt(hdc, 0, 0, w, h, memDC, 0, 0, SRCCOPY);
        SelectObject(memDC, oldBmp); DeleteObject(memBmp); DeleteDC(memDC);
        EndPaint(hwnd, &ps);
    }

    LRESULT CALLBACK PinField_WndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
        PinState* st = (PinState*)GetWindowLongPtr(hwnd, GWLP_USERDATA);
        switch (msg) {
        case WM_NCCREATE: {
            CREATESTRUCT* cs = (CREATESTRUCT*)lParam;
            st = (PinState*)cs->lpCreateParams;
            SetWindowLongPtr(hwnd, GWLP_USERDATA, (LONG_PTR)st);
            return TRUE;
        }
        case WM_ERASEBKGND: return 1;
        case WM_PAINT: PinField_Paint(hwnd); return 0;
        case WM_GETDLGCODE: return DLGC_WANTALLKEYS | DLGC_WANTARROWS | DLGC_WANTCHARS;
        case WM_SETFOCUS: case WM_KILLFOCUS: InvalidateRect(hwnd, nullptr, FALSE); return 0;
        case WM_LBUTTONDOWN: SetFocus(hwnd); return 0;
        case WM_CHAR: {
            if (!st) return 0;
            wchar_t c = (wchar_t)wParam;
            if (c == L'\b') {
                if (!st->entered.empty()) {
                    const bool canVerify = !st->expectedHash.empty();
                    st->entered.pop_back();
                    // Уход ниже PIN_MIN после введённых >= PIN_MIN цифр завершает
                    // серию как неудачную; промежуточные префиксы не считаются.
                    if (PinAttemptPolicy::OnBackspace(st->attempts,
                        (int)st->entered.size(), canVerify, PIN_MIN)) {
                        ApplyPinDelay(st);
                    }
                    st->errorShown = false;
                    InvalidateRect(GetParent(hwnd), nullptr, FALSE);
                    InvalidateRect(hwnd, nullptr, FALSE);
                }
                return 0;
            }
            if (c < L'0' || c > L'9') return 0;
            if ((int)st->entered.size() >= PIN_MAX) {
                st->borderFlashOn = true;
                st->borderFlashLeft = 6;
                SetTimer(hwnd, kFlashTimerId, 100, nullptr);
                InvalidateRect(hwnd, nullptr, FALSE);
                return 0;
            }
            st->entered.push_back(c);
            if (st->errorShown) {
                st->errorShown = false;
                InvalidateRect(GetParent(hwnd), nullptr, FALSE);
            }
            InvalidateRect(hwnd, nullptr, FALSE);
            if (!st->expectedHash.empty()) {
                std::string hash = HashPinNow(st->entered);
                // Пустой хэш = соль PIN неверного формата (или сбой CNG):
                // такой вход не может считаться успешным.
                if (!hash.empty() &&
                    Sha256_ConstEqual(hash, ExpectedHashAscii(st->expectedHash))) {
                    st->confirmed = true;
                    PinAttemptPolicy::OnReset(st->attempts);
                    PostMessageW(GetParent(hwnd), WM_PIN_MATCHED, 1, 0);
                    return 0;
                }
                // Префикс 4..7 цифр не засчитывается: серия ещё может
                // завершиться правильным PIN. Неудача — только PIN_MAX без
                // совпадения (или подтверждение/Backspace ниже PIN_MIN).
                if (PinAttemptPolicy::OnDigit(st->attempts,
                    (int)st->entered.size(), !hash.empty(), PIN_MAX)) {
                    ApplyPinDelay(st);
                }
            }
            else {
                PinAttemptPolicy::OnDigit(st->attempts,
                    (int)st->entered.size(), false, PIN_MAX);
            }
            return 0;
        }
        case WM_TIMER:
            if (wParam == kFlashTimerId && st) {
                st->borderFlashLeft--;
                st->borderFlashOn = !st->borderFlashOn;
                if (st->borderFlashLeft <= 0) {
                    st->borderFlashOn = false;
                    KillTimer(hwnd, kFlashTimerId);
                }
                InvalidateRect(hwnd, nullptr, FALSE);
                return 0;
            }
            break;
        case WM_KEYDOWN: {
            if (!st) return 0;
            if (wParam == VK_RETURN) {
                if ((int)st->entered.size() >= PIN_MIN)
                    PostMessageW(GetParent(hwnd), WM_PIN_CONFIRM, 1, 0);
                return 0;
            }
            if (wParam == VK_ESCAPE) {
                PostMessageW(GetParent(hwnd), WM_PIN_CONFIRM, 0, 0);
                return 0;
            }
            return 0;
        }
        case WM_DESTROY: KillTimer(hwnd, kFlashTimerId); return 0;
        }
        return DefWindowProc(hwnd, msg, wParam, lParam);
    }

    LRESULT CALLBACK Pin_WndProc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
        PinState* st = (PinState*)GetWindowLongPtr(hwnd, GWLP_USERDATA);
        switch (msg) {
        case WM_NCCREATE: {
            CREATESTRUCT* cs = (CREATESTRUCT*)lParam;
            st = (PinState*)cs->lpCreateParams;
            SetWindowLongPtr(hwnd, GWLP_USERDATA, (LONG_PTR)st);
            return TRUE;
        }
        case WM_CREATE: {
            HINSTANCE hInst = (HINSTANCE)GetWindowLongPtr(hwnd, GWLP_HINSTANCE);
            st->hFontTitle = CreateFontW(-22, 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE,
                DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");
            st->hFontBody = CreateFontW(-14, 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE,
                DEFAULT_CHARSET, OUT_DEFAULT_PRECIS, CLIP_DEFAULT_PRECIS,
                CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Segoe UI");

            st->hField = CreateWindowEx(0, kPinFieldClass, L"",
                WS_CHILD | WS_VISIBLE | WS_TABSTOP,
                PAD, 78, DLG_W - PAD * 2, FIELD_H,
                hwnd, nullptr, hInst, st);

            st->hBtnOk = ClBtn_Create(hwnd, hInst,
                (st->createMode ? Tr(L"lng_create") : Tr(L"lng_log_in")).c_str(),
                0, 0, 10, 10,
                [](void* ud) {
                    HWND h = (HWND)ud;
                    PinState* s = (PinState*)GetWindowLongPtr(h, GWLP_USERDATA);
                    if (s && (int)s->entered.size() >= PIN_MIN)
                        PostMessageW(h, WM_PIN_CONFIRM, 1, 0);
                }, hwnd, true);

            st->hBtnCancel = ClBtn_Create(hwnd, hInst, Tr(L"lng_cancel").c_str(),
                0, 0, 10, 10,
                [](void* ud) {
                    PostMessageW((HWND)ud, WM_PIN_CONFIRM, 0, 0);
                }, hwnd, false);

            return 0;
        }
        case WM_PIN_MATCHED:
            st->confirmed = true;
            DestroyWindow(hwnd);
            return 0;
        case WM_SIZE: {
            int w = LOWORD(lParam), h = HIWORD(lParam);
            MoveWindow(st->hField, PAD, 78, w - PAD * 2, FIELD_H, TRUE);
            int btnY = h - PAD - BTN_H;
            MoveWindow(st->hBtnCancel, w - PAD - BTN_W * 2 - 10, btnY, BTN_W, BTN_H, TRUE);
            MoveWindow(st->hBtnOk, w - PAD - BTN_W, btnY,
                BTN_W, BTN_H, TRUE);
            return 0;
        }
        case WM_PAINT: {
            PAINTSTRUCT ps; HDC hdc = BeginPaint(hwnd, &ps);
            RECT rc; GetClientRect(hwnd, &rc);
            HBRUSH bg = CreateSolidBrush(Theme::Panel);
            FillRect(hdc, &rc, bg);
            DeleteObject(bg);
            HPEN pen = CreatePen(PS_SOLID, 1, Theme::Border);
            HPEN oldPen = (HPEN)SelectObject(hdc, pen);
            HBRUSH oldBr = (HBRUSH)SelectObject(hdc, GetStockObject(NULL_BRUSH));
            Rectangle(hdc, 0, 0, rc.right, rc.bottom);
            SelectObject(hdc, oldBr); SelectObject(hdc, oldPen);
            DeleteObject(pen);
            SetBkMode(hdc, TRANSPARENT);
            SetTextColor(hdc, Theme::Text);
            HFONT oldF = (HFONT)SelectObject(hdc, st->hFontTitle);
            RECT titleRc = { PAD, 18, rc.right - PAD, 18 + LABEL_H };
            DrawTextW(hdc,
                (st->createMode ? Tr(L"lng_create_pin") : Tr(L"lng_pin")).c_str(),
                -1, &titleRc, DT_SINGLELINE | DT_VCENTER | DT_LEFT | DT_NOPREFIX);
            SelectObject(hdc, oldF);
            oldF = (HFONT)SelectObject(hdc, st->hFontBody);
            SetTextColor(hdc, Theme::SubText);
            RECT hintRc = { PAD, 48, rc.right - PAD, 48 + LABEL_H };
            DrawTextW(hdc,
                (st->createMode ? Tr(L"lng_choose_pin_4_8_digits")
                                : Tr(L"lng_enter_pin_log")).c_str(),
                -1, &hintRc, DT_SINGLELINE | DT_VCENTER | DT_LEFT | DT_NOPREFIX);
            SetTextColor(hdc, Theme::Text);
            if (st->errorShown) {
                SetTextColor(hdc, Theme::StatusErrorText);
                RECT errRc = { PAD, 148, rc.right - PAD, 148 + LABEL_H };
                DrawTextW(hdc, Tr(L"lng_invalid_pin").c_str(), -1, &errRc,
                    DT_SINGLELINE | DT_VCENTER | DT_LEFT | DT_NOPREFIX);
                SetTextColor(hdc, Theme::Text);
            }
            SelectObject(hdc, oldF);
            EndPaint(hwnd, &ps);
            return 0;
        }
        case WM_ERASEBKGND: return 1;
        case WM_PIN_CONFIRM: {
            bool ok = (wParam != 0);
            if (!ok) { DestroyWindow(hwnd); return 0; }
            if ((int)st->entered.size() < PIN_MIN) return 0;
            if (st->createMode) {
                // Создание PIN всегда фиксирует соль из 16 байт (32 hex-символа):
                // пустую или повреждённую соль из БД заменяем новой.
                if (!IsValidPinSalt(g_pinSalt)) g_pinSalt = MakePinSalt();
                if (g_pinSalt.empty()) {
                    // BCryptGenRandom недоступен: корректную соль создать нельзя,
                    // а писать в настройки заведомо неверную — нельзя тем более.
                    OutputDebugStringW(L"[PinDialog] failed to create PIN salt (BCryptGenRandom)\n");
                    st->errorShown = true;
                    InvalidateRect(hwnd, nullptr, FALSE);
                    return 0;
                }
                st->confirmed = true;
                DestroyWindow(hwnd);
                return 0;
            }
            std::string hash = HashPinNow(st->entered);
            // Пустой хэш = соль PIN неверного формата (или сбой CNG) — вход
            // отклоняется: без действующей соли проверить PIN невозможно.
            if (!hash.empty() &&
                Sha256_ConstEqual(hash, ExpectedHashAscii(st->expectedHash))) {
                st->confirmed = true;
                PinAttemptPolicy::OnReset(st->attempts);
                DestroyWindow(hwnd);
                return 0;
            }
            st->entered.clear();
            st->errorShown = true;
            // PIN — 4-8 цифр, PBKDF2 считается за десятки миллисекунд,
            // поэтому без задержки перебор занимает минуты. После 5 неверных
            // попыток добавляем нарастающую паузу (2 с → 30 с).
            // Та же серия ввода уже засчитана автоматической проверкой —
            // подтверждение не удваивает попытку. Если автопроверка не сработала
            // (например, пустой/неверный хэш), подтверждение учитывает её само.
            // Неудача засчитывается только если серия ещё не была засчитана
            // автоматически (PIN_MAX без совпадения).
            if (PinAttemptPolicy::OnConfirmMismatch(st->attempts)) {
                ApplyPinDelay(st);
            }
            InvalidateRect(hwnd, nullptr, FALSE);
            InvalidateRect(st->hField, nullptr, FALSE);
            SetFocus(st->hField);
            return 0;
        }
        case WM_CLOSE: DestroyWindow(hwnd); return 0;
        case WM_NCHITTEST: {
            LRESULT hit = DefWindowProc(hwnd, msg, wParam, lParam);
            if (hit == HTCLIENT) return HTCAPTION;
            return hit;
        }
        case WM_THEMECHANGED: InvalidateRect(hwnd, nullptr, TRUE); return 0;
        case WM_DESTROY: {
            if (st) {
                if (st->hFontTitle) DeleteObject(st->hFontTitle);
                if (st->hFontBody)  DeleteObject(st->hFontBody);
            }
            return 0;
        }
        }
        return DefWindowProc(hwnd, msg, wParam, lParam);
    }

    void Pin_RegisterClasses(HINSTANCE hInst) {
        static bool done = false;
        if (done) return;
        WNDCLASSEXW wcx = {};
        if (!GetClassInfoExW(hInst, kPinClass, &wcx)) {
            WNDCLASS wc = {};
            wc.lpfnWndProc = Pin_WndProc;
            wc.hInstance = hInst;
            wc.lpszClassName = kPinClass;
            wc.hCursor = LoadCursor(nullptr, IDC_ARROW);
            wc.hbrBackground = nullptr;
            RegisterClass(&wc);

            wc.lpfnWndProc = PinField_WndProc;
            wc.lpszClassName = kPinFieldClass;
            wc.hCursor = LoadCursor(nullptr, IDC_IBEAM);
            wc.hbrBackground = nullptr;
            RegisterClass(&wc);
        }
        done = true;
    }
}

bool PinDialog_Show(HINSTANCE hInst, bool createMode,
    const std::wstring& expectedHash,
    std::wstring& outHash)
{
    Pin_RegisterClasses(hInst);

    PinState st;
    st.createMode = createMode;
    st.expectedHash = expectedHash;

    POINT pt; GetCursorPos(&pt);
    HMONITOR hMon = MonitorFromPoint(pt, MONITOR_DEFAULTTONEAREST);
    MONITORINFO mi = {}; mi.cbSize = sizeof(mi);
    GetMonitorInfoW(hMon, &mi);
    int x = mi.rcWork.left + ((mi.rcWork.right - mi.rcWork.left) - DLG_W) / 2;
    int y = mi.rcWork.top + ((mi.rcWork.bottom - mi.rcWork.top) - DLG_H) / 2;

    HWND hDlg = CreateWindowExW(
        WS_EX_TOOLWINDOW | WS_EX_TOPMOST,
        kPinClass, L"",
        WS_POPUP | WS_VISIBLE,
        x, y, DLG_W, DLG_H,
        nullptr, nullptr, hInst, &st);

    if (!hDlg) return false;

    BOOL dark = (GetRValue(Theme::Bg) < 0x80);
    DwmSetWindowAttribute(hDlg, 20, &dark, sizeof(dark));
    enum { DWMWA_WINDOW_CORNER_PREFERENCE = 33, DWMWCP_ROUND = 2 };
    DWORD corner = DWMWCP_ROUND;
    DwmSetWindowAttribute(hDlg, DWMWA_WINDOW_CORNER_PREFERENCE,
        &corner, sizeof(corner));

    SetForegroundWindow(hDlg);
    SetActiveWindow(hDlg);
    SetFocus(st.hField);

    MSG msg;
    while (IsWindow(hDlg) && GetMessage(&msg, nullptr, 0, 0)) {
        TranslateMessage(&msg);
        DispatchMessage(&msg);
    }

    if (!st.confirmed) return false;

    std::string hash = HashPinNow(st.entered);
    outHash.assign(hash.begin(), hash.end());
    return true;
}
