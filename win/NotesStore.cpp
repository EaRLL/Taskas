// NotesStore.cpp — заметки: идентификаторы, память и слой SQLite.
//
// Формат хранения: таблицы notes / note_texts / note_folders (см. SqlStore).
#define NOMINMAX
#include "NotesStore.h"
#include "AppSettings.h"
#include "AppSync.h"
#include "SqlStore.h"

#include <algorithm>
#include <bcrypt.h>

#pragma comment(lib, "bcrypt.lib")

std::vector<Note>       g_notes;
std::vector<NoteFolder> g_noteFolders;

// =============================================================
// Проверка формата id: "YYYY_MM_DD_HH_MM_SS", "..._NNN" или "..._<16 hex>".
// =============================================================
bool NotesStore_IsValidId(const std::wstring& id) {
    auto digits = [&](size_t start, size_t count) {
        if (start + count > id.size()) return false;
        for (size_t i = start; i < start + count; ++i) {
            if (id[i] < L'0' || id[i] > L'9') return false;
        }
        return true;
        };
    const size_t kBaseLen = 19; // 14 цифр + 5 '_'
    if (id.size() < kBaseLen) return false;
    if (!digits(0, 4) || id[4] != L'_') return false;
    if (!digits(5, 2) || id[7] != L'_') return false;
    if (!digits(8, 2) || id[10] != L'_') return false;
    if (!digits(11, 2) || id[13] != L'_') return false;
    if (!digits(14, 2) || id[16] != L'_') return false;
    if (!digits(17, 2)) return false;
    if (id.size() == kBaseLen) return true;
    if (id[kBaseLen] != L'_' || id.size() == kBaseLen + 1) return false;
    const size_t suffixLen = id.size() - kBaseLen - 1;
    if (digits(kBaseLen + 1, suffixLen)) return true;   // "_NNN"
    if (suffixLen != 16) return false;
    for (size_t i = kBaseLen + 1; i < id.size(); ++i) {
        const wchar_t c = id[i];
        const bool ok = (c >= L'0' && c <= L'9') || (c >= L'a' && c <= L'f');
        if (!ok) return false;
    }
    return true;
}

// =============================================================
// id
// =============================================================
std::wstring NotesStore_MakeId() {
    SYSTEMTIME st; GetSystemTime(&st);
    wchar_t buf[64];
    swprintf_s(buf, L"%04d_%02d_%02d_%02d_%02d_%02d_%03d",
        st.wYear, st.wMonth, st.wDay,
        st.wHour, st.wMinute, st.wSecond, st.wMilliseconds);
    return buf;
}

std::wstring NotesStore_MakeEntityId() {
    BYTE rnd[8] = {};
    if (BCryptGenRandom(nullptr, rnd, sizeof(rnd), BCRYPT_USE_SYSTEM_PREFERRED_RNG) != 0)
        return L"";
    SYSTEMTIME st; GetSystemTime(&st);
    wchar_t prefix[32];
    swprintf_s(prefix, L"%04d_%02d_%02d_%02d_%02d_%02d",
        st.wYear, st.wMonth, st.wDay, st.wHour, st.wMinute, st.wSecond);
    static const wchar_t* kHex = L"0123456789abcdef";
    std::wstring suffix;
    suffix.reserve(16);
    for (BYTE b : rnd) {
        suffix.push_back(kHex[b >> 4]);
        suffix.push_back(kHex[b & 0x0F]);
    }
    return std::wstring(prefix) + L"_" + suffix;
}

bool NotesStore_IsValidFolderId(const std::wstring& id) {
    // Тот же алфавит, что у сервера: [A-Za-z0-9_-]{1,64}. Папка не является
    // путём на диске, но единая проверка защищает от мусора из IPC и с сервера.
    if (id.empty() || id.size() > 64) return false;
    for (wchar_t c : id) {
        const bool ok = (c >= L'a' && c <= L'z') || (c >= L'A' && c <= L'Z') ||
            (c >= L'0' && c <= L'9') || c == L'_' || c == L'-';
        if (!ok) return false;
    }
    return true;
}

// =============================================================
// Память
// =============================================================
static Note* FindNote(std::vector<Note>& v, const std::wstring& id) {
    for (auto& n : v) if (n.id == id) return &n;
    return nullptr;
}
bool NotesStore_LoadLocal() {
    g_notes.clear();
    g_noteFolders.clear();
    g_deletedNotes.clear();
    g_deletedNoteFolders.clear();

    if (!SqlStore::IsReady()) {
        OutputDebugStringW(L"[NotesStore] Load: DB unavailable\n");
        return false;
    }
    if (!SqlStore::LoadNotesIntoMemory()) {
        OutputDebugStringW(L"[NotesStore] Load: SQLite read error\n");
        return false;
    }
    return true;
}

bool NotesStore_SaveLocal() {
    std::wstring now = NotesStore_MakeId();
    return SqlStore::SaveNotes(g_notes, g_noteFolders,
        g_deletedNotes, g_deletedNoteFolders, now);
}

// =============================================================
// raw-версии (без глобалов, для фонового синка)
// =============================================================
bool NotesStore_LoadLocalRaw(std::vector<Note>& out, std::wstring& outTs,
    std::vector<Tombstone>* outDeleted,
    std::vector<NoteFolder>* outFolders,
    std::vector<Tombstone>* outDeletedFolders)
{
    out.clear();
    outTs.clear();
    if (outDeleted) outDeleted->clear();
    if (outFolders) outFolders->clear();
    if (outDeletedFolders) outDeletedFolders->clear();

    if (!SqlStore::IsReady()) return false;

    std::vector<Note> notes;
    std::vector<NoteFolder> folders;
    std::vector<Tombstone> deletedNotes;
    std::vector<Tombstone> deletedFolders;
    if (!SqlStore::LoadNotes(notes, folders, deletedNotes, deletedFolders, outTs))
        return false;

    out = std::move(notes);
    if (outDeleted) *outDeleted = std::move(deletedNotes);
    if (outFolders) *outFolders = std::move(folders);
    if (outDeletedFolders) *outDeletedFolders = std::move(deletedFolders);
    return true;
}

bool NotesStore_SaveLocalRaw(const std::vector<Note>& notes,
    const std::vector<NoteFolder>& folders,
    const std::vector<Tombstone>& deleted,
    const std::vector<Tombstone>& deletedFolders,
    const std::wstring& ts)
{
    return SqlStore::SaveNotes(notes, folders, deleted, deletedFolders, ts);
}

// =============================================================
// Тексты заметок — в памяти (g_notes); в БД уходят через SaveNotes.
// =============================================================
bool NotesStore_GetLocalText(const std::wstring& id, std::wstring& outText) {
    outText.clear();
    if (id.empty()) return false;
    const Note* n = FindNote(g_notes, id);
    if (!n) return false;
    outText = n->text;
    return true;
}

bool NotesStore_SetLocalText(const std::wstring& id, const std::wstring& text) {
    if (id.empty()) return false;
    Note* n = FindNote(g_notes, id);
    if (!n) return false;
    n->text = text;
    n->textModified = NotesStore_MakeId();
    n->hasText = true;
    return true;
}
