// Тесты правил правки/отката текста заметки (F3): win/NoteTextEdit.h.
// Сборка и запуск — см. win/tests/README.md.
#include "../NoteTextEdit.h"

#include <algorithm>
#include <iostream>
#include <string>
#include <vector>

namespace {

    int g_checks = 0;
    int g_failed = 0;

#define CHECK(cond) do { ++g_checks; if (!(cond)) { ++g_failed; \
    std::cerr << "FAIL line " << __LINE__ << ": " << #cond << "\n"; } } while (0)

    const std::wstring T1 = L"2026_12_20_10_00_00_000";
    const std::wstring T2 = L"2026_12_20_10_00_05_000";
    const std::wstring T3 = L"2026_12_20_10_00_10_000";

    Note MakeNote() {
        Note n;
        n.id = L"2026_12_20_09_00_00_000_0123456789abcdef";
        n.title = L"Заголовок";
        n.folderId = L"f1";
        n.modified = T1;
        n.text = L"исходный текст";
        n.textModified = T1;
        n.hasText = true;
        return n;
    }

    bool SameNote(const Note& a, const Note& b) {
        return a.id == b.id && a.title == b.title && a.folderId == b.folderId &&
            a.modified == b.modified && a.text == b.text &&
            a.textModified == b.textModified && a.hasText == b.hasText;
    }

    // Неизменённый текст/заголовок не двигают ни timestamp, ни флаги.
    void UnchangedNoteIsNotTouched() {
        Note n = MakeNote();
        const Note old = n;
        CHECK(!NoteTextEdit::TextChanged(n, L"исходный текст"));
        CHECK(!NoteTextEdit::TitleChanged(n, L""));
        CHECK(!NoteTextEdit::TitleChanged(n, L"Заголовок"));
        CHECK(NoteTextEdit::Apply(n, L"", L"исходный текст", T2) == 0);
        CHECK(NoteTextEdit::Apply(n, L"Заголовок", L"исходный текст", T2) == 0);
        CHECK(SameNote(n, old));
        CHECK(n.modified == T1 && n.textModified == T1);
    }

    // Только текст: textModified меняется, modified метаданных не двигается.
    void TextOnlyChangeUpdatesTextTimestamp() {
        Note n = MakeNote();
        const Note old = n;
        CHECK(NoteTextEdit::TextChanged(n, L"новый текст"));
        const int changed = NoteTextEdit::Apply(n, L"", L"новый текст", T2);
        CHECK(changed == 1);
        CHECK(n.text == L"новый текст");
        CHECK(n.textModified == T2);
        CHECK(n.hasText);
        CHECK(n.modified == old.modified);
        CHECK(n.title == old.title && n.folderId == old.folderId);
        CHECK(!NoteTextEdit::TextChanged(n, L"новый текст"));
        CHECK(NoteTextEdit::Apply(n, L"", L"новый текст", T3) == 0);
        CHECK(n.textModified == T2);
    }

    // Только заголовок: modified меняется, текст и его timestamp не двигаются.
    void TitleOnlyChangeUpdatesMetaTimestamp() {
        Note n = MakeNote();
        const Note old = n;
        CHECK(NoteTextEdit::TitleChanged(n, L"Новый заголовок"));
        const int changed = NoteTextEdit::Apply(n, L"Новый заголовок", L"исходный текст", T2);
        CHECK(changed == 2);
        CHECK(n.title == L"Новый заголовок");
        CHECK(n.modified == T2);
        CHECK(n.text == old.text);
        CHECK(n.textModified == old.textModified);
        CHECK(n.hasText == old.hasText);
    }

    // Текст и заголовок одновременно: обе части получают одну метку.
    void TextAndTitleChange() {
        Note n = MakeNote();
        const int changed = NoteTextEdit::Apply(n, L"Другой", L"другой текст", T2);
        CHECK(changed == 3);
        CHECK(n.title == L"Другой");
        CHECK(n.text == L"другой текст");
        CHECK(n.modified == T2);
        CHECK(n.textModified == T2);
    }

    // Пустая строка при hasText == true — валидное значение (очистка текста).
    void EmptyTextIsValueWhenPresent() {
        Note n = MakeNote();
        n.text = L"";
        n.textModified = T1;
        n.hasText = true;
        CHECK(!NoteTextEdit::TextChanged(n, L""));
        CHECK(NoteTextEdit::Apply(n, L"", L"", T2) == 0);
        CHECK(n.textModified == T1);
    }

    // hasText == false: даже пустая строка — это новое значение (presence).
    void AbsentTextBecomesPresentOnEmptyValue() {
        Note n = MakeNote();
        n.text = L"";
        n.textModified = L"";
        n.hasText = false;
        const Note old = n;
        CHECK(NoteTextEdit::TextChanged(n, L""));
        const int changed = NoteTextEdit::Apply(n, L"", L"", T2);
        CHECK(changed == 1);
        CHECK(n.hasText);
        CHECK(n.text.empty());
        CHECK(n.textModified == T2);
        CHECK(n.modified == old.modified);
    }

    // Новая заметка: пустые title/text валидны, обе метки равны nowTs.
    void NewNoteHasPresenceAndTimestamps() {
        Note n = NoteTextEdit::MakeNew(L"id-new", L"", L"", T2);
        CHECK(n.id == L"id-new");
        CHECK(n.title.empty());
        CHECK(n.hasText);
        CHECK(n.text.empty());
        CHECK(n.modified == T2);
        CHECK(n.textModified == T2);

        Note m = NoteTextEdit::MakeNew(L"id-new2", L"Заголовок", L"текст", T2);
        CHECK(m.hasText && m.text == L"текст");
        CHECK(m.title == L"Заголовок");
        CHECK(!NoteTextEdit::TextChanged(m, L"текст"));
    }

    // F3: ошибка записи → откат к снимку; повтор с тем же текстом снова считается изменением,
    // а не «unchanged», иначе UI получил бы ok=true без записи и dirty.
    void FailedSaveRollsBackSoRetryIsNotUnchanged() {
        Note n = MakeNote();
        const Note old = n;
        NoteTextEdit::Backup backup;
        backup.existed = true;
        backup.note = n;

        const int changed = NoteTextEdit::Apply(n, L"Новый заголовок", L"новый текст", T2);
        CHECK(changed == 3);
        CHECK(NoteTextEdit::TextChanged(n, L"новый текст") == false);

        // Запись в SQLite не удалась — откат.
        NoteTextEdit::Restore(n, backup);
        CHECK(SameNote(n, old));
        CHECK(n.modified == T1 && n.textModified == T1);
        CHECK(n.text == L"исходный текст");

        // Повторная попытка: снова есть что сохранять, в т.ч. заголовок.
        CHECK(NoteTextEdit::TextChanged(n, L"новый текст"));
        CHECK(NoteTextEdit::TitleChanged(n, L"Новый заголовок"));
        const int retry = NoteTextEdit::Apply(n, L"Новый заголовок", L"новый текст", T3);
        CHECK(retry == 3);
        CHECK(n.text == L"новый текст");
        CHECK(n.textModified == T3);
        CHECK(n.modified == T3);

        // Успешная запись: после неё тот же текст — действительно unchanged.
        CHECK(!NoteTextEdit::TextChanged(n, L"новый текст"));
        CHECK(!NoteTextEdit::TitleChanged(n, L"Новый заголовок"));
        CHECK(NoteTextEdit::Apply(n, L"Новый заголовок", L"новый текст", T3) == 0);
    }

    // F3: откат только текста (заголовок не менялся) возвращает и textModified,
    // и hasText (например, был false до правки).
    void FailedTextOnlySaveRestoresPresenceAndTimestamp() {
        Note n = MakeNote();
        n.text = L"";
        n.textModified = L"";
        n.hasText = false;
        const Note old = n;
        NoteTextEdit::Backup backup{ true, n };

        CHECK(NoteTextEdit::Apply(n, L"", L"новый", T2) == 1);
        CHECK(n.hasText && n.text == L"новый" && n.textModified == T2);
        NoteTextEdit::Restore(n, backup);
        CHECK(SameNote(n, old));
        CHECK(!n.hasText && n.text.empty() && n.textModified.empty());
        CHECK(NoteTextEdit::TextChanged(n, L"новый"));
    }

    // F3, новая заметка: после ошибки запись удаляется из памяти; повтор создаёт её снова.
    void FailedNewNoteSaveCanBeRetried() {
        std::vector<Note> notes;
        const Note created = NoteTextEdit::MakeNew(L"id-new", L"Заголовок", L"текст", T2);
        notes.push_back(created);
        // Запись не удалась — обработчик удаляет только что добавленную заметку.
        notes.erase(std::remove_if(notes.begin(), notes.end(),
            [](const Note& x) { return x.id == L"id-new"; }), notes.end());
        CHECK(notes.empty());
        // Повтор: заметки снова нет → создаётся заново (не «unchanged»).
        const Note retry = NoteTextEdit::MakeNew(L"id-new", L"Заголовок", L"текст", T3);
        CHECK(retry.modified == T3 && retry.textModified == T3);
        CHECK(retry.hasText && retry.text == L"текст");
        // Restore по Backup с existed == false состояние не меняет.
        Note keep = MakeNote();
        const Note old = keep;
        NoteTextEdit::Backup none;
        NoteTextEdit::Restore(keep, none);
        CHECK(SameNote(keep, old));
    }

} // namespace

int main() {
    UnchangedNoteIsNotTouched();
    TextOnlyChangeUpdatesTextTimestamp();
    TitleOnlyChangeUpdatesMetaTimestamp();
    TextAndTitleChange();
    EmptyTextIsValueWhenPresent();
    AbsentTextBecomesPresentOnEmptyValue();
    NewNoteHasPresenceAndTimestamps();
    FailedSaveRollsBackSoRetryIsNotUnchanged();
    FailedTextOnlySaveRestoresPresenceAndTimestamp();
    FailedNewNoteSaveCanBeRetried();

    std::cout << "NoteTextEdit: checks=" << g_checks
        << ", failed=" << g_failed << "\n";
    return g_failed == 0 ? 0 : 1;
}
