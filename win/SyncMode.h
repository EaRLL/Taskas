// SyncMode.h — режим синхронизации приложения
#pragma once
#define NOMINMAX
#include <string>

// =============================================================
// Режим синхронизации (хранится в SQLite -> settings.system.sync).
// 0 — Offline (только локальная база SQLite, без сети).
// 2 — Собственный сервер Taskas (taskas_server, движок ServerSync).
//
// Режим 1 не поддерживается: при чтении настроек любое значение, кроме 2,
// приводится к Offline (SyncMode_Clamp).
// =============================================================
enum class SyncMode : int {
    Offline = 0,
    Server = 2,
};

inline int SyncMode_Clamp(int v) {
    // Всё, что не 2, — оффлайн (режим 1 не поддерживается).
    return v == 2 ? 2 : 0;
}
