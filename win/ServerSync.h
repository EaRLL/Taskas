// ServerSync.h — движок синхронизации с собственным сервером Taskas (taskas_server).
//
// Серверный режим идёт своим циклом (оффлайн-режим сети не требует):
//   pull (дельты по base_rev) → применение к g_tasks/g_notes на главном
//   потоке → push накопленных dirty-сущностей → применение ответа.
//
// ПОТОКИ: Pull/Push — сетевые, вызываются из фонового потока и НЕ трогают
// g_tasks/g_notes. Dirty-наборы и lastRev защищены мьютексом. Применение
// локального состояния — только на главном потоке (AppSync.cpp).
//
// dirty-наборы дублируются в таблицу outbox (SQLite): пометки переживают
// перезапуск, поэтому первый синк процесса больше не отправляет всё заново.
//
// Форматы времени:
//   клиент ("YYYY_MM_DD_HH_MM_SS[_mmm]", локальное время)
//   сервер ("YYYY-MM-DD HH:MM:SS.mmm", UTC по договорённости)
// Конвертация — в этом модуле (без внешних библиотек).
#pragma once
#define NOMINMAX
#include <windows.h>
#include <cstdint>
#include <map>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "AppSync.h"        // Task, Tombstone, Note, ServerNoteDelta, ServerConflictInfo
#include "ServerClient.h"   // taskas_server::Config

namespace ServerSync {

    // Конфиг из глобальных настроек (копия: безопасно читать в фоне).
    taskas_server::Config MakeConfig();

    // url + login + password непусты.
    bool IsConfigured();

    // ---- Ревизия последней синхронизации ----
    // Главный поток задаёт после применения/пуша, фоновый — читает.
    void SetBaseRev(const std::wstring& rev);
    std::wstring GetBaseRev();
    // Восстановить base_rev и dirty-наборы из SQLite (sync_state/outbox).
    // Вызывается один раз при старте, после SqlStore::Init.
    void RestoreFromStore();

    // ---- Dirty-наборы (изменённые/удалённые сущности) ----
    // Пометки ставятся на главном потоке (IPC), читаются в фоне.
    void MarkTaskDirty(const std::wstring& id);
    void MarkNoteDirty(const std::wstring& id);
    void MarkFolderDirty(const std::wstring& id);
    // Пометить всё локальное (первый синк в режиме Server).
    void MarkAllDirty();
    void ClearDirty();
    void UnmarkTaskDirty(const std::wstring& id);
    void UnmarkNoteDirty(const std::wstring& id);
    void UnmarkFolderDirty(const std::wstring& id);
    bool HasDirty();

    struct DirtySets {
        std::vector<std::wstring> taskIds;     // изменённые/удалённые задачи
        std::vector<std::wstring> noteIds;
        std::vector<std::wstring> folderIds;
    };

    // Снимок dirty-набора вместе с поколениями: CommitDirty удалит только
    // те id, которые не успели пометить заново, пока шёл push.
    struct DirtySnapshot {
        DirtySets ids;
        std::vector<std::pair<std::wstring, uint64_t>> taskGens;
        std::vector<std::pair<std::wstring, uint64_t>> noteGens;
        std::vector<std::pair<std::wstring, uint64_t>> folderGens;
    };
    DirtySnapshot SnapshotDirty();
    void CommitDirty(const DirtySnapshot& snapshot);

    // ---- Pull ----
    struct PullResult {
        std::vector<Task>              tasks;         // изменённые/новые задачи
        std::vector<Tombstone>         deletedTasks;
        std::vector<Note>              notes;         // полные заметки (совместимость)
        std::vector<ServerNoteDelta>   noteDeltas;    // заметки с признаком «пришёл текст»
        std::vector<Tombstone>         deletedNotes;
        std::vector<NoteFolder>        folders;       // папки заметок
        std::vector<Tombstone>         deletedFolders;
        std::wstring rev;
        bool resetRequired = false;
        std::wstring error;
    };

    // Скачать все дельты с сервера (цикл по has_more) с явно заданной base_rev.
    bool PullFrom(const taskas_server::Config& cfg, const std::wstring& baseRev,
        PullResult& out);

    // ---- Push ----
    struct PushOutcome {
        std::vector<Task>               tasks;         // дельты из ответа
        std::vector<Tombstone>          deletedTasks;
        std::vector<ServerNoteDelta>    noteDeltas;
        std::vector<Tombstone>          deletedNotes;
        std::vector<NoteFolder>         folders;
        std::vector<Tombstone>          deletedFolders;
        std::vector<ServerConflictInfo> conflicts;
        // Есть конфликт server_newer, но сервер не прислал версию элемента —
        // нужна полная сверка (pull с base_rev = 0) на следующем цикле.
        bool needsFullRepull = false;
        bool resetRequired = false;
    };

    // Отправить изменения (полные объекты по id) и собрать ответ.
    // outRev — ревизия, до которой клиент теперь синхронизирован.
    bool Push(const taskas_server::Config& cfg, const DirtySets& dirty,
        const std::vector<Task>& tasks, const std::vector<Tombstone>& delTasks,
        const std::vector<Note>& notes, const std::vector<Tombstone>& delNotes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& delFolders,
        std::wstring& outRev, std::wstring& outError,
        PushOutcome* out = nullptr);

    // ---- Конверсия времени/дат ----
    // Клиентское локальное "YYYY_MM_DD_HH_MM_SS[_mmm]" → UTC
    // "YYYY-MM-DD HH:MM:SS.mmm". false — строка не разобралась.
    bool ClientTimeToServer(const std::wstring& clientTs, std::wstring& outServerUtc);
    // UTC "YYYY-MM-DD HH:MM:SS[.mmm]" → клиентское локальное.
    bool ServerTimeToClient(const std::wstring& serverUtc, std::wstring& outClientLocal);
    // SYSTEMTIME (год/месяц/день) → "YYYY-MM-DD".
    bool ClientDueToServer(const SYSTEMTIME& due, std::wstring& outDate);
    // "YYYY-MM-DD" → SYSTEMTIME (только дата, время 0).
    bool ServerDueToClient(const std::wstring& date, SYSTEMTIME& outDue);

} // namespace ServerSync
