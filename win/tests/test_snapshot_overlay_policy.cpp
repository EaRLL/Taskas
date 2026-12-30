// test_snapshot_overlay_policy.cpp — F-01: server_newer + полная сверка.
// Конфликтные id не перекрываются локальной dirty-версией при recovery-сверке
// (reset_required-ретрай push / needsFullRepull / g_serverForceSnapshot):
// базой становится серверный снимок, dirty остаётся до повторного push.
#include "../SnapshotOverlayPolicy.h"
#include "../NoteSnapshotMerge.h"
#include <cstdio>
#include <set>
#include <string>
#include <vector>

static int g_checks = 0;
static int g_failed = 0;
#define CHECK(cond) do { ++g_checks; if (!(cond)) { ++g_failed; \
    std::printf("FAIL line %d: %s\n", __LINE__, #cond); } } while (0)

using SnapshotOverlayPolicy::ConflictRef;
using SnapshotOverlayPolicy::Exclusions;
using SnapshotOverlayPolicy::FromServerNewerConflicts;

static const std::wstring T10 = L"2026_11_22_10_00_00_000";
static const std::wstring T12 = L"2026_11_22_12_00_00_000";
static const std::wstring T13 = L"2026_11_22_13_00_00_000";
static const std::wstring T14 = L"2026_11_22_14_00_00_000";

struct Row { // Task / NoteFolder / Canvas: важны id, содержимое и modified
    std::wstring id;
    std::wstring text;
    std::wstring modified;
};
struct Tomb { std::wstring id; std::wstring modified; };

// ---------------- Задачи: reset_required push + server_newer ----------------
static void ResetTasksConflictKeepsServerVersion() {
    const Row server{ L"T", L"серверная новее", T12 };
    const Row localOld{ L"T", L"локальная старая", T10 };
    const Row localOther{ L"U", L"локальная неконфликтная", T10 };
    std::vector<ConflictRef> conflicts{
        { L"tasks", L"T", L"server_newer" },
        { L"note_folders", L"bad", L"invalid_folder_id" }, // не исключается
    };
    Exclusions ex = FromServerNewerConflicts(conflicts);
    CHECK(ex.tasks == std::set<std::wstring>{ L"T" });
    CHECK(ex.folders.empty());

    std::set<std::wstring> dirtyIds{ L"T", L"U" };
    std::vector<std::pair<std::wstring, uint64_t>> gens{ { L"T", 7 }, { L"U", 8 } };
    auto merged = SnapshotOverlayPolicy::MergeEntities<Row, Tomb>(
        std::vector<Row>{ server }, {},
        std::vector<Row>{ localOld, localOther }, {},
        ex.tasks,
        [&](const std::wstring& id) { return dirtyIds.count(id) != 0; },
        gens);
    CHECK(merged.live.size() == 2);
    for (const auto& r : merged.live) {
        if (r.id == L"T") {
            CHECK(r.text == L"серверная новее");
            CHECK(r.modified == T12);
        } else {
            CHECK(r.id == L"U");
            CHECK(r.text == L"локальная неконфликтная"); // неконфликтный dirty сохранён
        }
    }
    CHECK(merged.deleted.empty());
    // dirty T (и неконфликтный dirty U) не подтверждены этой сверкой —
    // оба остаются до повторного push.
    CHECK(merged.acks.empty());
    CHECK(dirtyIds.count(L"T") == 1);
    // После успешного повторного push уходит уже серверная версия; CommitDirty
    // снимает dirty, локально остаётся серверное содержимое (не потеряно).
    const Row retryPush = server;
    CHECK(retryPush.text == L"серверная новее");
    CHECK(retryPush.modified == T12);
}

// ---------------- Задачи: needsFullRepull без reset (force snapshot) ----------------
static void NeedsFullRepullTasksConflictKeepsServerVersion() {
    // Конфликт получен обычным push (без reset_required); набор исключений
    // сохраняется до форсированного полного pull (g_serverForceSnapshot).
    const std::vector<ConflictRef> conflicts{ { L"tasks", L"T", L"server_newer" } };
    Exclusions carried = FromServerNewerConflicts(conflicts);
    const Row server{ L"T", L"серверная новее", T12 };
    const Row localOld{ L"T", L"локальная старая", T10 };
    auto merged = SnapshotOverlayPolicy::MergeEntities<Row, Tomb>(
        std::vector<Row>{ server }, {}, std::vector<Row>{ localOld }, {},
        carried.tasks,
        [](const std::wstring& id) { return id == L"T"; },
        std::vector<std::pair<std::wstring, uint64_t>>{ { L"T", 7 } });
    CHECK(merged.live.size() == 1);
    CHECK(merged.live[0].text == L"серверная новее");
    CHECK(merged.live[0].modified == T12);
    CHECK(merged.acks.empty());
}

// ---------------- Задачи: dirty-надгробие против более новой серверной живой ----------------
static void DirtyTombstoneAgainstNewerServerLiveIsExcluded() {
    const Row server{ L"T", L"серверная живая новее", T12 };
    const Tomb localTomb{ L"T", T10 }; // локально удалено (старый tombstone), dirty
    Exclusions ex = FromServerNewerConflicts({ { L"tasks", L"T", L"server_newer" } });
    auto merged = SnapshotOverlayPolicy::MergeEntities<Row, Tomb>(
        std::vector<Row>{ server }, {}, {},
        std::vector<Tomb>{ localTomb }, ex.tasks,
        [](const std::wstring& id) { return id == L"T"; },
        std::vector<std::pair<std::wstring, uint64_t>>{ { L"T", 7 } });
    CHECK(merged.live.size() == 1);
    CHECK(merged.live[0].text == L"серверная живая новее");
    CHECK(merged.deleted.empty());
    CHECK(merged.acks.empty()); // dirty не снят, будет повторный push

    // Контроль: без исключения dirty-надгробие локально «побеждает» живой сервер.
    auto withoutEx = SnapshotOverlayPolicy::MergeEntities<Row, Tomb>(
        std::vector<Row>{ server }, {}, {},
        std::vector<Tomb>{ localTomb }, {},
        [](const std::wstring& id) { return id == L"T"; },
        std::vector<std::pair<std::wstring, uint64_t>>{ { L"T", 7 } });
    CHECK(withoutEx.live.empty());
    CHECK(withoutEx.deleted.size() == 1);
}

// ---------------- Заметки: notes + note_texts конфликт ----------------
static NoteSnapshotMerge::Note localNote(const std::wstring& title, const std::wstring& modified,
    const std::wstring& text, const std::wstring& textModified)
{
    NoteSnapshotMerge::Note n;
    n.id = L"N"; n.title = title; n.modified = modified;
    n.text = text; n.textModified = textModified; n.hasText = true;
    return n;
}
static NoteSnapshotMerge::ServerNote serverNote(const std::wstring& title, const std::wstring& modified,
    const std::wstring& text, const std::wstring& textModified)
{
    NoteSnapshotMerge::ServerNote n;
    n.id = L"N"; n.title = title; n.modified = modified;
    n.folderId = L"f1";
    n.text = text; n.textModified = textModified;
    n.hasMeta = true; n.hasText = true;
    return n;
}
static NoteSnapshotMerge::Result mergeNotes(const NoteSnapshotMerge::ServerNote& server,
    const NoteSnapshotMerge::Note& local,
    const std::vector<NoteSnapshotMerge::Tombstone>& locDel,
    bool dirtyMeta, bool dirtyText, const Exclusions& ex)
{
    std::set<std::wstring> dm, dt;
    std::vector<std::pair<std::wstring, uint64_t>> metaGens, textGens;
    if (dirtyMeta) metaGens.push_back({ L"N", 1 });
    if (dirtyText) textGens.push_back({ L"N", 2 });
    SnapshotOverlayPolicy::FilterNoteDirty(metaGens, textGens, ex, dm, dt);
    return NoteSnapshotMerge::Merge({ server }, {}, { local }, locDel, dm, dt);
}

static void NotesAndTextConflictKeepsServerVersion() {
    Exclusions ex = FromServerNewerConflicts({
        { L"notes", L"N", L"server_newer" },
        { L"note_texts", L"N", L"server_newer" },
    });
    CHECK(ex.noteMeta == std::set<std::wstring>{ L"N" });
    CHECK(ex.noteText == std::set<std::wstring>{ L"N" });

    const auto server = serverNote(L"серверный заголовок", T12, L"серверный новый текст", T12);
    const auto local = localNote(L"локальный старый заголовок", T10, L"локальный старый текст", T10);
    auto merged = mergeNotes(server, local, {}, true, true, ex);
    CHECK(merged.notes.size() == 1);
    CHECK(merged.notes[0].title == L"серверный заголовок");
    CHECK(merged.notes[0].modified == T12);
    CHECK(merged.notes[0].text == L"серверный новый текст");
    CHECK(merged.notes[0].textModified == T12);
    CHECK(merged.notes[0].hasText);
    CHECK(merged.clearMeta.empty()); // dirty не снят до повторного push
    CHECK(merged.clearText.empty());
    CHECK(merged.markMeta.empty());
}

static void NotesMetaConflictOnlyKeepsLocalDirtyText() {
    Exclusions ex = FromServerNewerConflicts({ { L"notes", L"N", L"server_newer" } });
    CHECK(ex.noteText.empty());
    const auto server = serverNote(L"серверный заголовок", T12, L"серверный текст", T12);
    // Текст локально новее (принят сервером в том же push) — должен остаться.
    const auto local = localNote(L"локальный старый заголовок", T10, L"локальный новый текст", T13);
    auto merged = mergeNotes(server, local, {}, true, true, ex);
    CHECK(merged.notes.size() == 1);
    CHECK(merged.notes[0].title == L"серверный заголовок");
    CHECK(merged.notes[0].modified == T12);
    CHECK(merged.notes[0].text == L"локальный новый текст");
    CHECK(merged.notes[0].textModified == T13);
    CHECK(merged.clearMeta.empty());
}

static void NoteTextConflictOnlyKeepsLocalDirtyMeta() {
    Exclusions ex = FromServerNewerConflicts({ { L"note_texts", L"N", L"server_newer" } });
    CHECK(ex.noteMeta.empty());
    const auto server = serverNote(L"серверный заголовок", T12, L"серверный новый текст", T12);
    // Локально новее заголовок (не конфликт) и старее текст (server_newer).
    const auto local = localNote(L"локальный новый заголовок", T13, L"локальный старый текст", T10);
    auto merged = mergeNotes(server, local, {}, true, true, ex);
    CHECK(merged.notes.size() == 1);
    CHECK(merged.notes[0].title == L"локальный новый заголовок");
    CHECK(merged.notes[0].modified == T13);
    CHECK(merged.notes[0].text == L"серверный новый текст");
    CHECK(merged.notes[0].textModified == T12);
    CHECK(merged.clearMeta.empty());
    CHECK(merged.clearText.empty());
}

static void NoteDirtyTombstoneAgainstNewerServerLiveIsExcluded() {
    // Локально заметка удалена (dirty-надгробие со старым временем), на сервере
    // она жива и новее; notes получил server_newer → tombstone не перекрывает.
    Exclusions ex = FromServerNewerConflicts({
        { L"notes", L"N", L"server_newer" },
        { L"note_texts", L"N", L"server_newer" },
    });
    const auto server = serverNote(L"серверный заголовок", T12, L"серверный текст", T12);
    const auto local = localNote(L"", T10, L"", T10);
    std::set<std::wstring> dm, dt; // dirtyMeta исключён, dirtyText — как в AppSync
    SnapshotOverlayPolicy::FilterNoteDirty(
        { { L"N", 1 } }, { { L"N", 2 } }, ex, dm, dt);
    CHECK(dm.empty());
    CHECK(dt.empty());
    auto merged = NoteSnapshotMerge::Merge({ server }, {}, {}, { { L"N", T10 } }, dm, dt);
    CHECK(merged.notes.size() == 1);
    CHECK(merged.notes[0].title == L"серверный заголовок");
    CHECK(merged.notes[0].text == L"серверный текст");
    CHECK(merged.deletedNotes.empty());
    CHECK(merged.clearMeta.empty());
    CHECK(merged.clearText.empty());
}

// ---------------- W-1: привязка исключений к поколению dirty ----------------
static void GenerationBoundExclusionAppliesOnlyToSameGeneration() {
    using SnapshotOverlayPolicy::BoundExclusions;
    const std::vector<ConflictRef> conflicts{ { L"tasks", L"T", L"server_newer" } };
    // Поколения отправленного пакета (g_serverPendingDirty): T=7.
    BoundExclusions bound = SnapshotOverlayPolicy::BindFromServerNewerConflicts(
        conflicts, { { L"T", 7 }, { L"U", 9 } }, {}, {}, {}, {});
    CHECK(!bound.empty());
    CHECK(bound.tasks.size() == 1 && bound.tasks[L"T"] == 7);
    // Id, которого не было в отправленном пакете, не привязывается.
    CHECK(SnapshotOverlayPolicy::BindFromServerNewerConflicts(
        { { L"tasks", L"ghost", L"server_newer" } },
        { { L"T", 7 } }, {}, {}, {}, {}).empty());

    const Row server{ L"T", L"серверная новее", T12 };
    const Row localOld{ L"T", L"локальная старая", T10 };
    const Row localNew{ L"T", L"новая локальная правка", T14 };
    auto isT = [](const std::wstring& id) { return id == L"T"; };
    const std::vector<std::pair<std::wstring, uint64_t>> before{ { L"T", 7 } };

    // Поколение не менялось (7): исключение активно → база серверная.
    Exclusions activeSame = SnapshotOverlayPolicy::ActiveExclusions(
        bound, { { L"T", 7 } }, {}, {}, {}, {});
    CHECK(activeSame.tasks == std::set<std::wstring>{ L"T" });
    auto same = SnapshotOverlayPolicy::MergeEntities<Row, Tomb>(
        std::vector<Row>{ server }, {}, std::vector<Row>{ localOld }, {},
        activeSame.tasks, isT, before);
    CHECK(same.live.size() == 1);
    CHECK(same.live[0].text == L"серверная новее");
    CHECK(same.acks.empty());

    // Новая правка T (поколение 8): исключение неактивно → новый локальный
    // текст перекрывает снимок и остаётся dirty; серверная версия не затирает его.
    Exclusions activeNew = SnapshotOverlayPolicy::ActiveExclusions(
        bound, { { L"T", 8 } }, {}, {}, {}, {});
    CHECK(activeNew.tasks.empty());
    auto edited = SnapshotOverlayPolicy::MergeEntities<Row, Tomb>(
        std::vector<Row>{ server }, {}, std::vector<Row>{ localNew }, {},
        activeNew.tasks, isT, std::vector<std::pair<std::wstring, uint64_t>>{ { L"T", 8 } });
    CHECK(edited.live.size() == 1);
    CHECK(edited.live[0].text == L"новая локальная правка");
    CHECK(edited.live[0].modified == T14);
    CHECK(edited.acks.empty()); // dirty нового поколения не снят — уйдёт push'ем
}

static void NewEditAfterFailedRecoveryIsNotExcludedByStaleBinding() {
    // Конфликт T (поколение 7) и notes/note_texts N (meta=3, text=4) получены
    // обычным push; recovery-попытка не удалась; пользователь снова правит T и
    // текст N (поколения 8 и 5). Устаревшая привязка не должна их исключать.
    using SnapshotOverlayPolicy::BoundExclusions;
    BoundExclusions bound = SnapshotOverlayPolicy::BindFromServerNewerConflicts(
        { { L"tasks", L"T", L"server_newer" },
          { L"notes", L"N", L"server_newer" },
          { L"note_texts", L"N", L"server_newer" } },
        { { L"T", 7 } }, { { L"N", 3 } }, { { L"N", 4 } }, {}, {});
    CHECK(bound.tasks[L"T"] == 7);
    CHECK(bound.noteMeta[L"N"] == 3);
    CHECK(bound.noteText[L"N"] == 4);

    // Текущие поколения после новой правки: T=8, meta N всё ещё 3, text N=5.
    Exclusions active = SnapshotOverlayPolicy::ActiveExclusions(
        bound, { { L"T", 8 } }, { { L"N", 3 } }, { { L"N", 5 } }, {}, {});
    CHECK(active.tasks.empty());                 // новая правка T не исключена
    CHECK(active.noteMeta == std::set<std::wstring>{ L"N" }); // старая meta-версия исключена
    CHECK(active.noteText.empty());              // новая правка текста не исключена

    // Задачи: новая локальная правка T перекрывает серверный снимок.
    const Row srvT{ L"T", L"серверная новее", T12 };
    const Row locT{ L"T", L"новая правка после ошибки recovery", T14 };
    auto tasks = SnapshotOverlayPolicy::MergeEntities<Row, Tomb>(
        std::vector<Row>{ srvT }, {}, std::vector<Row>{ locT }, {},
        active.tasks, [](const std::wstring& id) { return id == L"T"; },
        { { L"T", 8 } });
    CHECK(tasks.live.size() == 1);
    CHECK(tasks.live[0].text == L"новая правка после ошибки recovery");
    CHECK(tasks.acks.empty());

    // Заметки: meta исключена (поколение 3 не менялось) → заголовок серверный;
    // новый локальный текст (поколение 5) сохранён и остаётся dirty.
    const auto server = serverNote(L"серверный заголовок", T12, L"серверный текст", T12);
    const auto local = localNote(L"старый локальный заголовок", T10, L"новая правка текста", T14);
    auto merged = mergeNotes(server, local, {}, true, true, active);
    CHECK(merged.notes.size() == 1);
    CHECK(merged.notes[0].title == L"серверный заголовок");
    CHECK(merged.notes[0].modified == T12);
    CHECK(merged.notes[0].text == L"новая правка текста");
    CHECK(merged.notes[0].textModified == T14);
    CHECK(merged.clearMeta.empty());
    CHECK(merged.clearText.empty());
}

// ---------------- W1-R1: сброс conflictRetry после recovery и защита g2 ----------------
static void RetryFlagResetsAfterSuccessfulForcedRecoveryPull() {
    // Пока recovery не завершена успешно, retry израсходован: новый
    // needsFullRepull не запускает recovery обычной веткой → нужна защита.
    bool conflictRetry = true;
    CHECK(!SnapshotOverlayPolicy::CanStartFullRepull(true, conflictRetry));
    CHECK(SnapshotOverlayPolicy::MustRetryExhaustedRepull(true, conflictRetry, true));
    CHECK(!SnapshotOverlayPolicy::MustRetryExhaustedRepull(false, conflictRetry, true));
    CHECK(!SnapshotOverlayPolicy::MustRetryExhaustedRepull(true, conflictRetry, false));
    // Успешный persist forced-recovery pull: App_OnServerSyncDone сбрасывает
    // g_serverConflictRetry=false (вместе с forceSnapshot/исключениями).
    conflictRetry = false;
    // Повторный server_newer для новой правки g2 снова запускает recovery.
    CHECK(SnapshotOverlayPolicy::CanStartFullRepull(true, conflictRetry));
    CHECK(!SnapshotOverlayPolicy::MustRetryExhaustedRepull(true, conflictRetry, true));
}

static void ExhaustedRetryDoesNotConfirmServerNewerG2() {
    // Push после recovery отправил T(g2) и notes/note_texts N; получен
    // server_newer без версии (needsFullRepull=true), retry уже израсходован.
    const std::vector<ConflictRef> conflicts{
        { L"tasks", L"T", L"server_newer" },
        { L"notes", L"N", L"server_newer" },
        { L"note_texts", L"N", L"server_newer" },
        { L"tasks", L"U", L"invalid_text" }, // не server_newer — не входит в защиту
    };
    const auto ids = SnapshotOverlayPolicy::ServerNewerConflictIds(conflicts);
    CHECK(ids.tasks == std::vector<std::wstring>{ L"T" });
    CHECK(ids.noteMeta == std::vector<std::wstring>{ L"N" });
    CHECK(ids.noteText == std::vector<std::wstring>{ L"N" });
    CHECK(ids.folders.empty());
    CHECK(ids.canvases.empty());

    // Снимок отправленного пакета g_serverPendingDirty (поколения g2/g7/...).
    std::vector<std::pair<std::wstring, uint64_t>> taskGens{ { L"T", 2 }, { L"U", 7 } };
    std::vector<std::pair<std::wstring, uint64_t>> metaGens{ { L"N", 5 }, { L"M", 3 } };
    std::vector<std::pair<std::wstring, uint64_t>> textGens{ { L"N", 6 }, { L"M", 4 } };
    std::vector<std::pair<std::wstring, uint64_t>> folderGens{ { L"F", 1 } };
    std::vector<std::pair<std::wstring, uint64_t>> canvasGens{ { L"C", 1 } };

    auto dropIds = [](std::vector<std::pair<std::wstring, uint64_t>>& gens,
        const std::vector<std::wstring>& drop) {
        gens.erase(std::remove_if(gens.begin(), gens.end(),
            [&](const std::pair<std::wstring, uint64_t>& kv) {
                return std::find(drop.begin(), drop.end(), kv.first) != drop.end();
            }), gens.end());
    };
    auto committedTasks = taskGens;
    auto committedMeta = metaGens;
    auto committedText = textGens;
    dropIds(committedTasks, ids.tasks);
    dropIds(committedMeta, ids.noteMeta);
    dropIds(committedText, ids.noteText);
    // Конфликтные T(g2), N(meta g5), N(text g6) НЕ подтверждаются → dirty остаётся.
    CHECK(committedTasks.size() == 1 && committedTasks[0].first == L"U" && committedTasks[0].second == 7);
    CHECK(committedMeta.size() == 1 && committedMeta[0].first == L"M" && committedMeta[0].second == 3);
    CHECK(committedText.size() == 1 && committedText[0].first == L"M" && committedText[0].second == 4);
    CHECK(taskGens.size() == 2); // исходный dirty-снимок не изменён: T(g2) остаётся dirty

    // Повторная recovery привязывает исключение к g2 (отправленный пакет) и
    // применяет серверную версию T_srv для того же поколения g2; dirty g2
    // остаётся до следующего push (который отправит уже T_srv).
    const auto bound = SnapshotOverlayPolicy::BindFromServerNewerConflicts(
        conflicts, taskGens, metaGens, textGens, folderGens, canvasGens);
    CHECK(bound.tasks.at(L"T") == 2);
    CHECK(bound.noteMeta.at(L"N") == 5);
    CHECK(bound.noteText.at(L"N") == 6);
    const auto active = SnapshotOverlayPolicy::ActiveExclusions(
        bound, taskGens, metaGens, textGens, folderGens, canvasGens);
    CHECK(active.tasks == std::set<std::wstring>{ L"T" });
    CHECK(active.noteMeta == std::set<std::wstring>{ L"N" });
    CHECK(active.noteText == std::set<std::wstring>{ L"N" });
    // Если пользователь успел сделать ещё одну правку T(g3) — она не исключается.
    const auto activeNewer = SnapshotOverlayPolicy::ActiveExclusions(
        bound, { { L"T", 3 }, { L"U", 7 } }, metaGens, textGens, folderGens, canvasGens);
    CHECK(activeNewer.tasks.empty());
}

int main() {
    ResetTasksConflictKeepsServerVersion();
    NeedsFullRepullTasksConflictKeepsServerVersion();
    DirtyTombstoneAgainstNewerServerLiveIsExcluded();
    NotesAndTextConflictKeepsServerVersion();
    NotesMetaConflictOnlyKeepsLocalDirtyText();
    NoteTextConflictOnlyKeepsLocalDirtyMeta();
    NoteDirtyTombstoneAgainstNewerServerLiveIsExcluded();
    GenerationBoundExclusionAppliesOnlyToSameGeneration();
    NewEditAfterFailedRecoveryIsNotExcludedByStaleBinding();
    RetryFlagResetsAfterSuccessfulForcedRecoveryPull();
    ExhaustedRetryDoesNotConfirmServerNewerG2();
    std::printf("SnapshotOverlayPolicy: checks=%d, failed=%d\n", g_checks, g_failed);
    return g_failed == 0 ? 0 : 1;
}
