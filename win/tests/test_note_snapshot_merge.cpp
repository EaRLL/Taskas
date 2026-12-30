// Тесты полной сверки заметок (reset_required / форсированный полный pull):
// win/NoteSnapshotMerge.h. Сборка и запуск — см. win/tests/README.md.
#include "../NoteSnapshotMerge.h"

#include <iostream>
#include <string>
#include <vector>

using namespace NoteSnapshotMerge;

namespace {

    int g_checks = 0;
    int g_failed = 0;

#define CHECK(cond) do { ++g_checks; if (!(cond)) { ++g_failed; \
    std::cerr << "FAIL line " << __LINE__ << ": " << #cond << "\n"; } } while (0)

    Note LNote(const std::wstring& id, const std::wstring& title,
        const std::wstring& modified, const std::wstring& text,
        const std::wstring& textModified, bool hasText = true,
        const std::wstring& folderId = L"")
    {
        Note n;
        n.id = id; n.title = title; n.folderId = folderId; n.modified = modified;
        n.text = text; n.textModified = textModified; n.hasText = hasText;
        return n;
    }

    ServerNote SNote(const std::wstring& id, const std::wstring& title,
        const std::wstring& modified, const std::wstring& text,
        const std::wstring& textModified, bool hasMeta = true, bool hasText = true,
        const std::wstring& folderId = L"")
    {
        ServerNote n;
        n.id = id; n.title = title; n.folderId = folderId; n.modified = modified;
        n.text = text; n.textModified = textModified;
        n.hasMeta = hasMeta; n.hasText = hasText;
        return n;
    }

    const Note* FindNote(const Result& r, const std::wstring& id) {
        for (const auto& n : r.notes) if (n.id == id) return &n;
        return nullptr;
    }
    const Tombstone* FindTomb(const Result& r, const std::wstring& id) {
        for (const auto& t : r.deletedNotes) if (t.id == id) return &t;
        return nullptr;
    }
    bool HasId(const std::vector<std::wstring>& ids, const std::wstring& id) {
        for (const auto& x : ids) if (x == id) return true;
        return false;
    }

    const std::wstring T1 = L"2026_12_20_10_00_00_000";
    const std::wstring T2 = L"2026_12_20_11_00_00_000";
    const std::wstring T3 = L"2026_12_20_12_00_00_000";

    // F1: серверная живая заметка, которой нет локально, появляется после снимка.
    void ServerLiveNoteAppearsWhenAbsentLocally() {
        std::vector<ServerNote> srv = { SNote(L"srv1", L"Заголовок", T1, L"тело", T2, true, true, L"f1") };
        Result r = Merge(srv, {}, {}, {}, {}, {});
        CHECK(r.notes.size() == 1);
        const Note* n = FindNote(r, L"srv1");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"Заголовок");
            CHECK(n->folderId == L"f1");
            CHECK(n->modified == T1);
            CHECK(n->text == L"тело");
            CHECK(n->textModified == T2);
            CHECK(n->hasText);
        }
        CHECK(r.deletedNotes.empty());
        CHECK(r.clearMeta.empty() && r.clearText.empty() && r.markMeta.empty());
    }

    // F1: локальная clean-надгробие заменяется живой серверной заметкой.
    void CleanTombstoneReplacedByServerLiveNote() {
        std::vector<ServerNote> srv = { SNote(L"n1", L"Сервер", T1, L"серверный текст", T1) };
        std::vector<Tombstone> locDel = { { L"n1", T3 } };
        Result r = Merge(srv, {}, {}, locDel, {}, {});
        const Note* n = FindNote(r, L"n1");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"Сервер");
            CHECK(n->text == L"серверный текст");
            CHECK(n->hasText);
        }
        CHECK(FindTomb(r, L"n1") == nullptr);
        CHECK(r.deletedNotes.empty());
        CHECK(r.clearMeta.empty() && r.clearText.empty());
    }

    // F1/F4: clean-строка с тем же id становится серверной, даже если локальное время новее.
    void CleanLocalNoteReplacedByServerSnapshot() {
        std::vector<ServerNote> srv = { SNote(L"k", L"серверное", T1, L"серверный текст", T1) };
        std::vector<Note> loc = { LNote(L"k", L"новое локальное", T3, L"локальный текст", T3) };
        Result r = Merge(srv, {}, loc, {}, {}, {});
        const Note* n = FindNote(r, L"k");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"серверное");
            CHECK(n->modified == T1);
            CHECK(n->text == L"серверный текст");
            CHECK(n->textModified == T1);
        }
        CHECK(r.clearMeta.empty() && r.clearText.empty());
    }

    // Clean-строки и clean-надгробия, отсутствующие в снимке, удаляются.
    void CleanRowsAbsentFromSnapshotAreRemoved() {
        std::vector<Note> loc = { LNote(L"gone", L"t", T1, L"x", T1) };
        std::vector<Tombstone> locDel = { { L"goneTomb", T1 } };
        Result r = Merge({}, {}, loc, locDel, {}, {});
        CHECK(r.notes.empty());
        CHECK(r.deletedNotes.empty());
        CHECK(r.clearMeta.empty() && r.clearText.empty());
    }

    // Clean-надгробие при серверном надгробии остаётся серверным (более старый серверный вариант).
    void CleanTombstoneTakesServerState() {
        std::vector<Tombstone> srvDel = { { L"nX", T1 } };
        std::vector<Tombstone> locDel = { { L"nX", T3 } };
        Result r = Merge({}, srvDel, {}, locDel, {}, {});
        const Tombstone* t = FindTomb(r, L"nX");
        CHECK(t != nullptr && t->modified == T1);
        CHECK(r.clearMeta.empty());
    }

    // F4 (Windows overlay): dirty метаданные поверх снимка сервера — локальное
    // значение остаётся до push, dirty сохраняется (не попадает в clearMeta).
    void DirtyMetaOverServerLiveKeepsLocalMetaAndServerText() {
        std::vector<ServerNote> srv = { SNote(L"n1", L"серверный заголовок", T1, L"серверный текст", T1) };
        std::vector<Note> loc = { LNote(L"n1", L"локальный заголовок", T3, L"устаревший локальный текст", T1) };
        Result r = Merge(srv, {}, loc, {}, { L"n1" }, {});
        const Note* n = FindNote(r, L"n1");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"локальный заголовок");   // pending dirty-операция
            CHECK(n->modified == T3);
            CHECK(n->text == L"серверный текст");        // clean-текст — из снимка
            CHECK(n->textModified == T1);
            CHECK(n->hasText);
        }
        CHECK(!HasId(r.clearMeta, L"n1"));
        CHECK(!HasId(r.clearText, L"n1"));
    }

    // dirty метаданные, а серверного текста нет: clean-текст отсутствует в снимке → hasText=false.
    void DirtyMetaOverServerLiveWithoutText() {
        std::vector<ServerNote> srv = { SNote(L"n1", L"старый", T1, L"", L"", true, false) };
        std::vector<Note> loc = { LNote(L"n1", L"новый", T3, L"локальный текст", T1, true) };
        Result r = Merge(srv, {}, loc, {}, { L"n1" }, {});
        const Note* n = FindNote(r, L"n1");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"новый");
            CHECK(!n->hasText);
            CHECK(n->text.empty());
        }
        CHECK(!HasId(r.clearMeta, L"n1"));
    }

    // dirty только текст: метаданные берутся из снимка, текст — локальная правка.
    void DirtyTextOnlyOverServerLiveTakesServerMeta() {
        std::vector<ServerNote> srv = { SNote(L"n1", L"серверный новый заголовок", T2, L"серверный старый текст", T1, true, true, L"f2") };
        std::vector<Note> loc = { LNote(L"n1", L"старый заголовок", T1, L"локальная правка текста", T3) };
        Result r = Merge(srv, {}, loc, {}, {}, { L"n1" });
        const Note* n = FindNote(r, L"n1");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"серверный новый заголовок");
            CHECK(n->modified == T2);
            CHECK(n->folderId == L"f2");
            CHECK(n->text == L"локальная правка текста");
            CHECK(n->textModified == T3);
            CHECK(n->hasText);
        }
        CHECK(!HasId(r.clearText, L"n1"));
        CHECK(r.clearMeta.empty() && r.markMeta.empty());
    }

    // F1: dirty только текст, сервер заметки не знает (и нет надгробия) —
    // правка не теряется; заметка сохраняется, метаданные помечаются к отправке.
    void DirtyTextOnlyOnNoteUnknownToServerKeptAndMetaMarked() {
        std::vector<Note> loc = { LNote(L"n2", L"локальный заголовок", T2, L"локальная правка", T3,
            true, L"folder-local") };
        Result r = Merge({}, {}, loc, {}, {}, { L"n2" });
        const Note* n = FindNote(r, L"n2");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"локальный заголовок");
            CHECK(n->folderId == L"folder-local");
            CHECK(n->modified == T2);
            CHECK(n->text == L"локальная правка");
            CHECK(n->textModified == T3);
            CHECK(n->hasText);
        }
        CHECK(HasId(r.markMeta, L"n2"));
        CHECK(!HasId(r.clearText, L"n2"));
        CHECK(r.clearMeta.empty());
        CHECK(r.deletedNotes.empty());
    }

    // dirty только текст против серверного надгробия: надгробие — база, текст уходит с заметкой.
    void DirtyTextOnlyAgainstServerTombstoneDroppedAndTextCleared() {
        std::vector<Tombstone> srvDel = { { L"n3", T2 } };
        std::vector<Note> loc = { LNote(L"n3", L"t", T1, L"dirty text", T3) };
        Result r = Merge({}, srvDel, loc, {}, {}, { L"n3" });
        CHECK(r.notes.empty());
        const Tombstone* t = FindTomb(r, L"n3");
        CHECK(t != nullptr && t->modified == T2);
        CHECK(HasId(r.clearText, L"n3"));
        CHECK(r.clearMeta.empty());
        CHECK(r.markMeta.empty());
    }

    // dirty метаданные и dirty текст одновременно — обе части локальные.
    void DirtyMetaAndTextOverServerLiveBothLocal() {
        std::vector<ServerNote> srv = { SNote(L"n1", L"server", T1, L"server text", T1) };
        std::vector<Note> loc = { LNote(L"n1", L"local title", T2, L"local text", T3) };
        Result r = Merge(srv, {}, loc, {}, { L"n1" }, { L"n1" });
        const Note* n = FindNote(r, L"n1");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"local title");
            CHECK(n->modified == T2);
            CHECK(n->text == L"local text");
            CHECK(n->textModified == T3);
        }
        CHECK(r.clearMeta.empty() && r.clearText.empty());
    }

    // dirty живая заметка поверх серверного надгробия: локальная операция побеждает,
    // надгробие из снимка убирается.
    void DirtyLiveOverServerTombstoneResurrects() {
        std::vector<Tombstone> srvDel = { { L"n1", T1 } };
        std::vector<Note> loc = { LNote(L"n1", L"локально восстановлена", T3, L"текст", T3) };
        Result r = Merge({}, srvDel, loc, {}, { L"n1" }, { L"n1" });
        const Note* n = FindNote(r, L"n1");
        CHECK(n != nullptr);
        if (n) CHECK(n->title == L"локально восстановлена");
        CHECK(r.deletedNotes.empty());
        CHECK(r.clearMeta.empty() && r.clearText.empty());
    }

    // clean живая заметка против серверного надгробия: побеждает сервер (удаление).
    void CleanLiveAgainstServerTombstoneRemoved() {
        std::vector<Tombstone> srvDel = { { L"n1", T2 } };
        std::vector<Note> loc = { LNote(L"n1", L"t", T1, L"x", T1) };
        Result r = Merge({}, srvDel, loc, {}, {}, {});
        CHECK(r.notes.empty());
        const Tombstone* t = FindTomb(r, L"n1");
        CHECK(t != nullptr && t->modified == T2);
        CHECK(r.clearMeta.empty() && r.clearText.empty());
    }

    // dirty локальное надгробие новее серверного: остаётся локальное, dirty сохраняется.
    void DirtyLocalTombstoneNewerThanServerTombstone() {
        std::vector<Tombstone> srvDel = { { L"n4", T1 } };
        std::vector<Tombstone> locDel = { { L"n4", T3 } };
        Result r = Merge({}, srvDel, {}, locDel, { L"n4" }, {});
        const Tombstone* t = FindTomb(r, L"n4");
        CHECK(t != nullptr && t->modified == T3);
        CHECK(!HasId(r.clearMeta, L"n4"));
        CHECK(HasId(r.clearText, L"n4"));
    }

    // dirty локальное надгробие старее серверного: побеждает сервер, dirty снимается.
    void DirtyLocalTombstoneOlderThanServerTombstone() {
        std::vector<Tombstone> srvDel = { { L"n4", T3 } };
        std::vector<Tombstone> locDel = { { L"n4", T1 } };
        Result r = Merge({}, srvDel, {}, locDel, { L"n4" }, {});
        const Tombstone* t = FindTomb(r, L"n4");
        CHECK(t != nullptr && t->modified == T3);
        CHECK(HasId(r.clearMeta, L"n4"));
        CHECK(HasId(r.clearText, L"n4"));
    }

    // dirty локальное надгробие против живой серверной заметки: заметка удаляется локально.
    void DirtyLocalTombstoneAgainstServerLive() {
        std::vector<ServerNote> srv = { SNote(L"n5", L"server", T1, L"text", T1) };
        std::vector<Tombstone> locDel = { { L"n5", T2 } };
        Result r = Merge(srv, {}, {}, locDel, { L"n5" }, {});
        CHECK(r.notes.empty());
        const Tombstone* t = FindTomb(r, L"n5");
        CHECK(t != nullptr && t->modified == T2);
        CHECK(!HasId(r.clearMeta, L"n5"));
        CHECK(HasId(r.clearText, L"n5"));
    }

    // Осиротевшие dirty-пометки (нет локальной сущности) подтверждаются.
    void OrphanDirtyIdsCleared() {
        Result r = Merge({}, {}, {}, {}, { L"ghostMeta" }, { L"ghostText" });
        CHECK(r.notes.empty() && r.deletedNotes.empty());
        CHECK(HasId(r.clearMeta, L"ghostMeta"));
        CHECK(HasId(r.clearText, L"ghostText"));
    }

    // Пустой title — валидное значение снимка; meta-only заметка не получает текст.
    void EmptyTitleAndMetaOnlyPreserved() {
        std::vector<ServerNote> srv = { SNote(L"s2", L"", T1, L"", L"", true, false) };
        Result r = Merge(srv, {}, {}, {}, {}, {});
        const Note* n = FindNote(r, L"s2");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title.empty());
            CHECK(n->modified == T1);
            CHECK(!n->hasText);
        }
    }

    // Текст без метаданных не создаёт заметку (осиротевшая строка note_texts).
    void ServerTextWithoutMetaDoesNotCreateNote() {
        std::vector<ServerNote> srv = { SNote(L"s3", L"", L"", L"orphan text", T1, false, true) };
        Result r = Merge(srv, {}, {}, {}, {}, {});
        CHECK(r.notes.empty());
        CHECK(r.deletedNotes.empty());
    }

    // Пометки не доживают до clear, если сущность осталась локально.
    void DirtyPreservedIsNotCleared() {
        std::vector<ServerNote> srv = { SNote(L"a", L"srv", T1, L"srv text", T1) };
        std::vector<Note> loc = { LNote(L"a", L"local", T2, L"local text", T2) };
        Result r = Merge(srv, {}, loc, {}, { L"a" }, { L"a" });
        CHECK(!HasId(r.clearMeta, L"a"));
        CHECK(!HasId(r.clearText, L"a"));
        CHECK(r.markMeta.empty());
        const Note* n = FindNote(r, L"a");
        CHECK(n != nullptr);
        if (n) {
            CHECK(n->title == L"local");
            CHECK(n->text == L"local text");
        }
    }

} // namespace

int main() {
    ServerLiveNoteAppearsWhenAbsentLocally();
    CleanTombstoneReplacedByServerLiveNote();
    CleanLocalNoteReplacedByServerSnapshot();
    CleanRowsAbsentFromSnapshotAreRemoved();
    CleanTombstoneTakesServerState();
    DirtyMetaOverServerLiveKeepsLocalMetaAndServerText();
    DirtyMetaOverServerLiveWithoutText();
    DirtyTextOnlyOverServerLiveTakesServerMeta();
    DirtyTextOnlyOnNoteUnknownToServerKeptAndMetaMarked();
    DirtyTextOnlyAgainstServerTombstoneDroppedAndTextCleared();
    DirtyMetaAndTextOverServerLiveBothLocal();
    DirtyLiveOverServerTombstoneResurrects();
    CleanLiveAgainstServerTombstoneRemoved();
    DirtyLocalTombstoneNewerThanServerTombstone();
    DirtyLocalTombstoneOlderThanServerTombstone();
    DirtyLocalTombstoneAgainstServerLive();
    OrphanDirtyIdsCleared();
    EmptyTitleAndMetaOnlyPreserved();
    ServerTextWithoutMetaDoesNotCreateNote();
    DirtyPreservedIsNotCleared();

    std::wcout << L"NoteSnapshotMerge: checks=" << g_checks
        << L", failed=" << g_failed << L"\n";
    return g_failed == 0 ? 0 : 1;
}
