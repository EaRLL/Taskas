// NoteSnapshotMerge.h — полная сверка заметок (reset_required / форсированный
// полный pull): база — снимок сервера, поверх него остаются только настоящие
// локальные dirty-операции.
#pragma once

#include <map>
#include <set>
#include <string>
#include <utility>
#include <vector>

namespace NoteSnapshotMerge {

// Локальная заметка (те же поля, что Note; отдельное определение, чтобы
// алгоритм не зависел от Win32-заголовков и проверялся отдельным тестом).
struct Note {
    std::wstring id;
    std::wstring title;
    std::wstring folderId;
    std::wstring modified;
    std::wstring text;
    std::wstring textModified;
    bool hasText = false;
};

struct Tombstone {
    std::wstring id;
    std::wstring modified;
};

// Элемент снимка сервера: notes (hasMeta) и/или note_texts (hasText).
struct ServerNote {
    std::wstring id;
    std::wstring title;
    std::wstring folderId;
    std::wstring modified;
    std::wstring text;
    std::wstring textModified;
    bool hasMeta = false;
    bool hasText = false;
};

struct Result {
    std::vector<Note> notes;             // новое содержимое g_notes
    std::vector<Tombstone> deletedNotes; // новое содержимое g_deletedNotes
    std::vector<std::wstring> clearMeta; // снять dirty метаданных (после сохранения)
    std::vector<std::wstring> clearText; // снять dirty текста (после сохранения)
    // Метаданные, которые нужно пометить dirty: текстовая правка заметки,
    // которой нет в снимке сервера, отправляется вместе с её метаданными.
    std::vector<std::wstring> markMeta;
};

// dirtyMeta / dirtyText — id, помеченные на момент начала сверки.
inline Result Merge(const std::vector<ServerNote>& serverNotes,
    const std::vector<Tombstone>& serverDeleted,
    const std::vector<Note>& localNotes,
    const std::vector<Tombstone>& localDeleted,
    const std::set<std::wstring>& dirtyMeta,
    const std::set<std::wstring>& dirtyText)
{
    Result out;
    std::map<std::wstring, const ServerNote*> srvMeta;
    std::map<std::wstring, const ServerNote*> srvText;
    for (const auto& d : serverNotes) {
        if (d.id.empty()) continue;
        if (d.hasMeta) srvMeta[d.id] = &d;
        if (d.hasText) srvText[d.id] = &d;
    }
    std::map<std::wstring, Tombstone> srvDel;
    std::map<std::wstring, Tombstone> locDel;
    for (const auto& t : serverDeleted) srvDel[t.id] = t;
    for (const auto& t : localDeleted) locDel[t.id] = t;
    std::map<std::wstring, Note> locLive;
    for (const auto& n : localNotes) locLive[n.id] = n;
    std::map<std::wstring, Note> outLive;
    std::map<std::wstring, Tombstone> outDel = srvDel;

    // База — живые заметки снимка сервера. Серверная живая заметка обязана
    // существовать локально и после сверки, даже если локально её не было
    // или она была clean-надгробием.
    for (const auto& kv : srvMeta) {
        const std::wstring& id = kv.first;
        const ServerNote& sm = *kv.second;
        Note r;
        r.id = id;
        r.title = sm.title;
        r.folderId = sm.folderId;
        r.modified = sm.modified;
        auto st = srvText.find(id);
        if (st != srvText.end()) {
            r.text = st->second->text;
            r.textModified = st->second->textModified;
            r.hasText = true;
        }
        outLive[id] = std::move(r);
    }

    // Поверх базы — только настоящие локальные dirty-операции.
    for (const auto& kv : locLive) {
        const std::wstring& id = kv.first;
        const Note& loc = kv.second;
        const bool dMeta = dirtyMeta.count(id) != 0;
        const bool dText = dirtyText.count(id) != 0;
        const bool serverLive = srvMeta.count(id) != 0;
        if (dMeta) {
            outDel.erase(id);
            Note r;
            r.id = id;
            r.title = loc.title;
            r.folderId = loc.folderId;
            r.modified = loc.modified;
            if (dText) {
                r.text = loc.text;
                r.textModified = loc.textModified;
                r.hasText = loc.hasText;
            }
            else if (serverLive) {
                auto st = srvText.find(id);
                if (st != srvText.end()) {
                    r.text = st->second->text;
                    r.textModified = st->second->textModified;
                    r.hasText = true;
                }
            }
            outLive[id] = std::move(r);
            continue;
        }
        if (dText) {
            if (serverLive) {
                // Метаданные — из снимка, текст — локальная dirty-правка.
                Note& r = outLive[id];
                r.text = loc.text;
                r.textModified = loc.textModified;
                r.hasText = loc.hasText;
            }
            else if (srvDel.count(id) == 0) {
                // Заметки нет в снимке (и нет надгробия), но правка текста —
                // настоящая dirty-операция: сохраняем заметку целиком и
                // помечаем метаданные к отправке, иначе текст не примут.
                outLive[id] = loc;
                out.markMeta.push_back(id);
            }
            else {
                // Серверное надгробие — база; текстовая правка уходит вместе с заметкой.
                out.clearText.push_back(id);
            }
            continue;
        }
        // Чистая локальная строка заменяется состоянием снимка: она уже есть
        // в outLive (если жива на сервере), в outDel (если есть надгробие) или
        // отсутствует в снимке и поэтому удаляется.
    }

    // Локальные надгробия: clean — по состоянию снимка; dirty — операция поверх базы.
    for (const auto& kv : locDel) {
        const std::wstring& id = kv.first;
        if (dirtyMeta.count(id) == 0) continue;
        outLive.erase(id);
        auto sd = srvDel.find(id);
        if (sd != srvDel.end()) {
            if (sd->second.modified >= kv.second.modified) {
                outDel[id] = sd->second;
                out.clearMeta.push_back(id);
            }
            else {
                outDel[id] = kv.second;
            }
            out.clearText.push_back(id);
            continue;
        }
        outDel[id] = kv.second;
        out.clearText.push_back(id);
    }

    // Пометки outbox без локальной сущности (осиротевшие) подтверждаем, чтобы
    // они не застревали в очереди.
    for (const auto& id : dirtyMeta) {
        if (!locLive.count(id) && !locDel.count(id)) out.clearMeta.push_back(id);
    }
    for (const auto& id : dirtyText) {
        if (!locLive.count(id)) out.clearText.push_back(id);
    }

    for (auto& kv : outLive) out.notes.push_back(std::move(kv.second));
    for (auto& kv : outDel) out.deletedNotes.push_back(std::move(kv.second));
    return out;
}

} // namespace NoteSnapshotMerge
