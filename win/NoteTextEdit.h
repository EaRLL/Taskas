// NoteTextEdit.h — применение правки текста (и необязательного заголовка)
// заметки к её состоянию в памяти. Вынесено отдельно, чтобы правила
// «изменилось ли» и откат при ошибке SQLite проверялись тестом.
#pragma once

#include <string>

#include "NotesStore.h"

namespace NoteTextEdit {

// Снимок существующей заметки до правки. existed == false — заметки не было.
struct Backup {
    bool existed = false;
    Note note;
};

// Текст изменился, если он другой или у заметки ещё нет строки текста
// (hasText == false): пустая строка — валидное значение, а не отсутствие.
inline bool TextChanged(const Note& cur, const std::wstring& text) {
    return cur.text != text || !cur.hasText;
}

// Пустой title в SAVE_NOTE_TEXT означает «не менять заголовок».
inline bool TitleChanged(const Note& cur, const std::wstring& title) {
    return !title.empty() && cur.title != title;
}

// Применить правку к существующей заметке. nowTs — UTC-метка изменения
// (NotesStore_MakeId). Возвращает битовые флаги: 1 — изменён текст,
// 2 — изменены метаданные (заголовок). Неизменённая часть не двигается.
inline int Apply(Note& cur, const std::wstring& title, const std::wstring& text,
    const std::wstring& nowTs)
{
    int changed = 0;
    if (TextChanged(cur, text)) {
        cur.text = text;
        cur.textModified = nowTs;
        cur.hasText = true;
        changed |= 1;
    }
    if (TitleChanged(cur, title)) {
        cur.title = title;
        cur.modified = nowTs;
        changed |= 2;
    }
    return changed;
}

// Новая заметка: текст (включая пустой) и метаданные получают одну UTC-метку.
inline Note MakeNew(const std::wstring& id, const std::wstring& title,
    const std::wstring& text, const std::wstring& nowTs)
{
    Note n;
    n.id = id;
    n.title = title;
    n.modified = nowTs;
    n.text = text;
    n.textModified = nowTs;
    n.hasText = true;
    return n;
}

// Вернуть заметку к снимку Backup (ошибка записи). Для новой заметки
// вызывающий удаляет её из g_notes (existed == false).
inline void Restore(Note& cur, const Backup& backup) {
    if (backup.existed) cur = backup.note;
}

} // namespace NoteTextEdit
