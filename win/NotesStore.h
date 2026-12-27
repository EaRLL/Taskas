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
    std::wstring id;
    std::wstring title;
    std::wstring folderId;   // "" — «Без папки»
    // Метаданные (title/folder/удаление): UTC-момент "YYYY_MM_DD_HH_MM_SS[_mmm]".
    std::wstring modified;
    std::wstring text;       // Markdown-содержимое
    // Текст (note_texts): собственный UTC-момент. Пустая строка — строки текста
    // локально нет (hasText == false); пустой текст при hasText == true — значение.
    std::wstring textModified;
    bool hasText = false;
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

// Идентификатор папки: [A-Za-z0-9_-]{1,64}. Генерируется NotesStore_MakeEntityId().
bool NotesStore_IsValidFolderId(const std::wstring& id);

// Загружает заметки/папки/надгробия из SQLite в память (главный поток).
bool NotesStore_LoadLocal();

// Сохраняет g_notes + g_noteFolders + надгробия в SQLite (одна транзакция).
bool NotesStore_SaveLocal();

// Текущий UTC-момент в клиентском формате (также для modified/надгробий).
std::wstring NotesStore_MakeId();

// Новый идентификатор сущности: "<UTC YYYY_MM_DD_HH_MM_SS>_<16 hex lowercase>".
// Случайный суффикс не зависит от локально известных id.
std::wstring NotesStore_MakeEntityId();

// Формат id заметки: "YYYY_MM_DD_HH_MM_SS" + необязательный суффикс:
// старый "_NNN" (цифры) или новый "_<16 hex lowercase>". Только цифры, '_' и
// hex в фиксированных позициях — путь наружу из id собрать нельзя.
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

// Текст заметки хранится в памяти (g_notes) и уходит в БД через SaveNotes.
// Get — вернуть text из g_notes (true, если заметка найдена);
// Set — обновить text и textModified в g_notes (метаданные не меняются).
bool NotesStore_GetLocalText(const std::wstring& id, std::wstring& outText);
bool NotesStore_SetLocalText(const std::wstring& id, const std::wstring& text);
