// NotesStore.h — заметки: метаданные, тексты и папки.
//
// Хранилище — SQLite (см. SqlStore.h): таблицы notes / note_texts /
// note_folders. В памяти остаются те же глобалы (g_notes/g_noteFolders),
// поэтому UI и синхронизация работают без изменений.
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <vector>
#include <functional>

// Надгробие удаления (полное определение — в AppSync.h; здесь только
// объявление, чтобы не тянуть AppSync.h в этот заголовок).
struct Tombstone;

// Заметка: метаданные + текст.
struct Note {
    std::wstring id;         // "YYYY_MM_DD_HH_MM_SS[_mmm]" — дата создания
    std::wstring title;
    std::wstring folderId;   // "" — «Без папки»
    std::wstring modified;   // "YYYY_MM_DD_HH_MM_SS[_mmm]" — дата изменения
    std::wstring text;       // Markdown-содержимое
};

// Папка заметок: parentId == L"" — корень. color — RRGGBB без '#'.
struct NoteFolder {
    std::wstring id;
    std::wstring parentId;
    std::wstring name;
    std::wstring color;
    std::wstring modified;   // "YYYY_MM_DD_HH_MM_SS[_mmm]" — дата изменения
};

extern std::vector<Note>       g_notes;
extern std::vector<NoteFolder> g_noteFolders;
extern std::wstring            g_notesLastModified;

// Идентификатор папки: [A-Za-z0-9_-]{1,64}. Генерируется NotesStore_MakeId().
bool NotesStore_IsValidFolderId(const std::wstring& id);

// Загружает заметки/папки/надгробия из SQLite в память (главный поток).
bool NotesStore_LoadLocal();

// Сохраняет g_notes + g_noteFolders + надгробия в SQLite (одна транзакция).
bool NotesStore_SaveLocal();

std::wstring NotesStore_MakeId();

// Проверка формата id заметки: "YYYY_MM_DD_HH_MM_SS" с необязательным
// суффиксом "_NNN" (миллисекунды/счётчик для уникальности). Нужна, чтобы
// id, пришедший из IPC или с сервера, нельзя было превратить в путь
// с "..\" (path traversal).
bool NotesStore_IsValidId(const std::wstring& id);

// RAW-версии: работают с БД, глобалы не трогают (используются фоновым синком).
bool NotesStore_LoadLocalRaw(std::vector<Note>& out, std::wstring& outTs,
    std::vector<Tombstone>* outDeleted = nullptr,
    std::vector<NoteFolder>* outFolders = nullptr,
    std::vector<Tombstone>* outDeletedFolders = nullptr);
bool NotesStore_SaveLocalRaw(const std::vector<Note>& notes,
    const std::vector<NoteFolder>& folders,
    const std::vector<Tombstone>& deleted,
    const std::vector<Tombstone>& deletedFolders,
    const std::wstring& ts);

// H2 (t34): false — notes_local.json существовал, но не был разобран при
// миграции: перезапись заблокирована (рядом сохранена копия .bad-<дата>).
bool NotesStore_LocalSafeToSave();
// SAFE-01 (t40): true — данные заметок не загружены;
// outMessage — текст для пользователя, outBackupName — имя резервной копии.
bool NotesStore_NotesLocalLoadFailed(std::wstring& outMessage,
    std::wstring& outBackupName);

// Текст заметки хранится в памяти (g_notes), отдельного файлового I/O нет.
// Get — вернуть text из g_notes (true, если заметка найдена);
// Set — обновить text и modified в g_notes.
bool NotesStore_GetLocalText(const std::wstring& id, std::wstring& outText);
bool NotesStore_SetLocalText(const std::wstring& id, const std::wstring& text);
