#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>

void NativeNoteWindow_Register(HINSTANCE hInst);
// Главное окно приложения — получатель отложенных служебных сообщений
// (освобождение WebView2-контроллеров закрытых окон заметок).
void NativeNoteWindow_SetHostWindow(HWND hWnd);
void NativeNoteWindow_Open(HWND parent, const std::wstring& noteId, const std::wstring& noteTitle);
// Отдельное окно поиска заметок по хештегу (без сохранения и без резерва).
void NativeNoteWindow_OpenTagSearch(HWND parent, const std::wstring& tag);
// Скрытое окно для прогрева WebView2: после загрузки UI остаётся в резерве
// и используется при следующем открытии заметки.
void NativeNoteWindow_Prewarm(HWND parent, const std::wstring& noteId, const std::wstring& noteTitle);

// Обработка отложенного освобождения контроллера WebView2 закрытого
// окна заметки. Вызывается из MainWndProc по WM_APP_NOTE_RELEASE (lParam —
// std::shared_ptr<NoteState>*); без этого сообщение уходило в DefWindowProc,
// shared_ptr утекал, а controller->Close() не вызывался никогда.
void NativeNoteWindow_HandleRelease(LPARAM lParam);

// Закрыть все окна заметок, дав им сохранить текст (WM_CLOSE → флаш).
// force=true — повторный проход для «зависших» окон (закрыть немедленно).
// Скрытые окна закрываются сразу, без флаша. Возвращает число окон,
// которым отправлено сообщение о закрытии (включая скрытые).
int NativeNoteWindow_CloseAll(bool force);

// Закрыть окно конкретной заметки (например, при её удалении из списка).
// discard=true — сразу и без сохранения текста (заметка удаляется, иначе
// окно «воскресило» бы её обратной записью).
void NativeNoteWindow_CloseByNoteId(const std::wstring& noteId, bool discard);

// Сколько окон заметок сейчас открыто.
int NativeNoteWindow_OpenCount();

// Разослать LANG_CHANGED во все открытые окна заметок (в их WebView2).
void NativeNoteWindow_BroadcastLangChanged();

constexpr UINT WM_APP_NOTE_THEME_CHANGED = WM_APP + 700;
// Смена языка интерфейса: окно рассылает LANG_CHANGED в свой WebView2.
constexpr UINT WM_APP_NOTE_LANG_CHANGED = WM_APP + 706;
// Инициализация WebView2 откладывается на отдельное сообщение: создавать
// контроллер внутри WM_CREATE нельзя (окно ещё не досоздано).
constexpr UINT WM_APP_NOTE_INIT_WEBVIEW = WM_APP + 701;
// Отложенное освобождение контроллера WebView2 после закрытия окна заметки.
// 702 занят WM_APP_NOTE_SYNCED (AppSync.h).
constexpr UINT WM_APP_NOTE_RELEASE = WM_APP + 703;
