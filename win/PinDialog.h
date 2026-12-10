// PinDialog.h — публичный API окна ввода PIN
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>

// =============================================================
// Сообщения (используются внутри PinDialog.cpp, но вынесены —
// чтобы не было magic numbers)
// =============================================================
const UINT WM_PIN_CONFIRM = WM_APP + 30;   // wParam: 1 = OK, 0 = Cancel
const UINT WM_PIN_MATCHED = WM_APP + 31;   // PIN совпал с expectedHash

// =============================================================
// Публичный API
// =============================================================
// createMode = true  — создать PIN (первый запуск).
// createMode = false — ввести существующий (сверяется с expectedHash).
// Возвращает true, если пользователь ввёл корректный PIN.
// outHash — PBKDF2-HMAC-SHA256 (hex) от введённого PIN (для сохранения
//            в настройках вместе с солью g_pinSalt).
bool PinDialog_Show(HINSTANCE hInst, bool createMode,
    const std::wstring& expectedHash,
    std::wstring& outHash);