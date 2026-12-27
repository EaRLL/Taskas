// SnapshotOverlayPolicy.h — F-01: server_newer-конфликты при полной сверке.
//
// Чистые правила (без Win32), используемые AppSync.cpp и тестируемые отдельно:
//   * exclusions — id, которым на текущем push сервер ответил server_newer;
//     их локальная dirty-версия НЕ должна перекрывать серверный полный снимок
//     (базой становится серверное состояние, иначе более новая серверная
//     правка молча теряется, а dirty затем снимается CommitDirty);
//   * MergeEntities — полная сверка задач/папок/холстов: база — серверный
//     снимок, поверх только dirty, кроме excluded; для excluded id не
//     выдаются и acks (dirty остаётся до повторного push/подтверждения).
#pragma once

#include <algorithm>
#include <cstdint>
#include <map>
#include <set>
#include <string>
#include <utility>
#include <vector>

namespace SnapshotOverlayPolicy {

struct Exclusions {
    std::set<std::wstring> tasks;
    std::set<std::wstring> noteMeta;
    std::set<std::wstring> noteText;
    std::set<std::wstring> folders;
    std::set<std::wstring> canvases;

    bool empty() const {
        return tasks.empty() && noteMeta.empty() && noteText.empty() &&
            folders.empty() && canvases.empty();
    }
    void clear() {
        tasks.clear(); noteMeta.clear(); noteText.clear();
        folders.clear(); canvases.clear();
    }
};

struct ConflictRef {
    std::wstring entity; // "tasks" | "notes" | "note_texts" | "note_folders" | "canvases" | ...
    std::wstring id;
    std::wstring reason; // "server_newer" | ...
};

// Только server_newer и только непустые id; прочие причины (invalid_*, ...)
// не исключаются — они остаются rejected и dirty.
inline Exclusions FromServerNewerConflicts(const std::vector<ConflictRef>& conflicts) {
    Exclusions ex;
    for (const auto& c : conflicts) {
        if (c.reason != L"server_newer" || c.id.empty()) continue;
        if (c.entity == L"tasks") ex.tasks.insert(c.id);
        else if (c.entity == L"notes") ex.noteMeta.insert(c.id);
        else if (c.entity == L"note_texts") ex.noteText.insert(c.id);
        else if (c.entity == L"note_folders") ex.folders.insert(c.id);
        else if (c.entity == L"canvases") ex.canvases.insert(c.id);
        // settings полную сверку сущностей не затрагивает.
    }
    return ex;
}

// W-1: исключения, привязанные к поколению dirty на момент конфликта.
// Исключение действует, только пока текущее поколение dirty совпадает с
// зафиксированным: новая правка того же id (новое поколение) не теряется,
// даже если recovery-сверка задержалась/повторяется после ошибки.
struct BoundExclusions {
    std::map<std::wstring, uint64_t> tasks;
    std::map<std::wstring, uint64_t> noteMeta;
    std::map<std::wstring, uint64_t> noteText;
    std::map<std::wstring, uint64_t> folders;
    std::map<std::wstring, uint64_t> canvases;

    bool empty() const {
        return tasks.empty() && noteMeta.empty() && noteText.empty() &&
            folders.empty() && canvases.empty();
    }
    void clear() {
        tasks.clear(); noteMeta.clear(); noteText.clear();
        folders.clear(); canvases.clear();
    }
};

inline uint64_t GenerationOf(
    const std::vector<std::pair<std::wstring, uint64_t>>& gens,
    const std::wstring& id)
{
    for (const auto& kv : gens) {
        if (kv.first == id) return kv.second;
    }
    return 0;
}

// Привязать server_newer-конфликты к поколениям отправленного пакета
// (g_serverPendingDirty): id без поколения в пакете не исключается.
inline BoundExclusions BindFromServerNewerConflicts(
    const std::vector<ConflictRef>& conflicts,
    const std::vector<std::pair<std::wstring, uint64_t>>& taskGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& noteMetaGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& noteTextGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& folderGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& canvasGens)
{
    const Exclusions ex = FromServerNewerConflicts(conflicts);
    BoundExclusions bound;
    auto bind = [](const std::set<std::wstring>& ids,
        const std::vector<std::pair<std::wstring, uint64_t>>& gens,
        std::map<std::wstring, uint64_t>& out) {
        for (const auto& id : ids) {
            const uint64_t gen = GenerationOf(gens, id);
            if (gen != 0) out[id] = gen;
        }
    };
    bind(ex.tasks, taskGens, bound.tasks);
    bind(ex.noteMeta, noteMetaGens, bound.noteMeta);
    bind(ex.noteText, noteTextGens, bound.noteText);
    bind(ex.folders, folderGens, bound.folders);
    bind(ex.canvases, canvasGens, bound.canvases);
    return bound;
}

// Актуальные исключения на момент сверки: только id, у которых текущее
// поколение dirty совпадает с зафиксированным при конфликте. Новое поколение
// (правка после конфликта/во время recovery) не исключается и перекрывает снимок.
inline Exclusions ActiveExclusions(
    const BoundExclusions& bound,
    const std::vector<std::pair<std::wstring, uint64_t>>& curTaskGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& curNoteMetaGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& curNoteTextGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& curFolderGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& curCanvasGens)
{
    Exclusions active;
    auto collect = [](const std::map<std::wstring, uint64_t>& boundGens,
        const std::vector<std::pair<std::wstring, uint64_t>>& curGens,
        std::set<std::wstring>& out) {
        for (const auto& b : boundGens) {
            if (GenerationOf(curGens, b.first) == b.second) out.insert(b.first);
        }
    };
    collect(bound.tasks, curTaskGens, active.tasks);
    collect(bound.noteMeta, curNoteMetaGens, active.noteMeta);
    collect(bound.noteText, curNoteTextGens, active.noteText);
    collect(bound.folders, curFolderGens, active.folders);
    collect(bound.canvases, curCanvasGens, active.canvases);
    return active;
}

// W1-R1: id server_newer-конфликтов, которые нельзя подтверждать (Committing),
// если needsFullRepull пришёл при уже израсходованном g_serverConflictRetry.
// Такие id/generation остаются dirty, а recovery повторяется.
struct ConflictIds {
    std::vector<std::wstring> tasks;
    std::vector<std::wstring> noteMeta;
    std::vector<std::wstring> noteText;
    std::vector<std::wstring> folders;
    std::vector<std::wstring> canvases;
    bool empty() const {
        return tasks.empty() && noteMeta.empty() && noteText.empty() &&
            folders.empty() && canvases.empty();
    }
};

inline ConflictIds ServerNewerConflictIds(const std::vector<ConflictRef>& conflicts) {
    const Exclusions ex = FromServerNewerConflicts(conflicts);
    ConflictIds ids;
    ids.tasks.assign(ex.tasks.begin(), ex.tasks.end());
    ids.noteMeta.assign(ex.noteMeta.begin(), ex.noteMeta.end());
    ids.noteText.assign(ex.noteText.begin(), ex.noteText.end());
    ids.folders.assign(ex.folders.begin(), ex.folders.end());
    ids.canvases.assign(ex.canvases.begin(), ex.canvases.end());
    return ids;
}

// W1-R1: разрешён ли запуск полной recovery-сверки по needsFullRepull и
// однократному флагу g_serverConflictRetry. После успешного persist
// форсированной pull-сверки флаг сбрасывается, поэтому новый server_newer
// (например, для новой правки g2) снова запускает recovery.
inline bool CanStartFullRepull(bool needsFullRepull, bool conflictRetry) {
    return needsFullRepull && !conflictRetry;
}

// W1-R1: защита при исчерпанном retry — needsFullRepull и конфликтные
// server_newer id есть, но CanStartFullRepull уже false. Их нельзя коммитить:
// dirty остаётся, recovery повторяется.
inline bool MustRetryExhaustedRepull(bool needsFullRepull, bool conflictRetry,
    bool hasServerNewerConflicts)
{
    return needsFullRepull && conflictRetry && hasServerNewerConflicts;
}

// F-01 для заметок: dirty-наборы для NoteSnapshotMerge::Merge. Метаданные и
// текст исключаются раздельно (notes / note_texts); excluded id не попадают
// в dirty-набор, поэтому Merge берёт для них базой серверный снимок и не
// выдаёт clearMeta/clearText — dirty остаётся до повторного push.
inline void FilterNoteDirty(
    const std::vector<std::pair<std::wstring, uint64_t>>& noteMetaGens,
    const std::vector<std::pair<std::wstring, uint64_t>>& noteTextGens,
    const Exclusions& ex,
    std::set<std::wstring>& dirtyMeta,
    std::set<std::wstring>& dirtyText)
{
    dirtyMeta.clear();
    dirtyText.clear();
    for (const auto& kv : noteMetaGens) {
        if (!ex.noteMeta.count(kv.first)) dirtyMeta.insert(kv.first);
    }
    for (const auto& kv : noteTextGens) {
        if (!ex.noteText.count(kv.first)) dirtyText.insert(kv.first);
    }
}

template <class T, class Tomb>
struct MergeResult {
    std::vector<T> live;
    std::vector<Tomb> deleted;
    std::vector<std::wstring> acks; // dirty id, которые можно снять (серверная версия стала локальной)
};

// Полная сверка одной сущности (Task/NoteFolder/Canvas + Tombstone{id,modified}).
//   serverLive/serverDeleted — полный снимок сервера;
//   localLive/localDeleted   — текущее локальное состояние;
//   excluded                 — server_newer id текущего recovery-push;
//   isDirty                  — dirty-статус локального id на момент сверки;
//   beforeGens               — id dirty-набора до сверки (для осиротевших пометок).
template <class T, class Tomb, class IsDirty>
MergeResult<T, Tomb> MergeEntities(
    const std::vector<T>& serverLive,
    const std::vector<Tomb>& serverDeleted,
    const std::vector<T>& localLive,
    const std::vector<Tomb>& localDeleted,
    const std::set<std::wstring>& excluded,
    IsDirty isDirty,
    const std::vector<std::pair<std::wstring, uint64_t>>& beforeGens)
{
    std::map<std::wstring, T> srvLive, locLive, outLive;
    std::map<std::wstring, Tomb> srvDel, locDel, outDel;
    for (const auto& x : serverLive) srvLive[x.id] = x;
    for (const auto& t : serverDeleted) srvDel[t.id] = t;
    for (const auto& x : localLive) locLive[x.id] = x;
    for (const auto& t : localDeleted) locDel[t.id] = t;
    outLive = srvLive;
    outDel = srvDel;
    MergeResult<T, Tomb> result;

    // Dirty-живые поверх серверной базы; excluded id не перекрываются.
    for (const auto& kv : locLive) {
        if (excluded.count(kv.first)) continue;
        if (!isDirty(kv.first)) continue;
        outDel.erase(kv.first);
        outLive[kv.first] = kv.second;
    }
    // Dirty-надгробия; excluded id не перекрывают серверную базу и не
    // подтверждаются здесь (dirty остаётся до повторного push).
    for (const auto& kv : locDel) {
        if (excluded.count(kv.first)) continue;
        if (!isDirty(kv.first)) continue;
        auto sd = srvDel.find(kv.first);
        if (sd != srvDel.end()) {
            if (sd->second.modified >= kv.second.modified) {
                outDel[kv.first] = sd->second;
                result.acks.push_back(kv.first);
            }
            else {
                outDel[kv.first] = kv.second;
            }
            continue;
        }
        outLive.erase(kv.first);
        outDel[kv.first] = kv.second;
    }

    for (auto& kv : outLive) result.live.push_back(std::move(kv.second));
    for (auto& kv : outDel) result.deleted.push_back(std::move(kv.second));
    // Осиротевшие dirty-пометки (без локальной сущности) подтверждаем, кроме
    // excluded: для них dirty должен пережить сверку до повторного push.
    for (const auto& kv : beforeGens) {
        if (excluded.count(kv.first)) continue;
        if (!locLive.count(kv.first) && !locDel.count(kv.first))
            result.acks.push_back(kv.first);
    }
    return result;
}

} // namespace SnapshotOverlayPolicy
