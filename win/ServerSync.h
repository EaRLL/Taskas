// ServerSync.h — движок синхронизации с собственным сервером Taskas (taskas_server).
//
// Серверный режим идёт своим циклом (оффлайн-режим сети не требует):
//   pull (дельты по base_rev) → применение к g_tasks/g_notes на главном
//   потоке → push накопленных dirty-сущностей → применение ответа.
//
// ПОТОКИ: Pull/Push — сетевые, вызываются из фонового потока и НЕ трогают
// g_tasks/g_notes. Dirty-наборы и base_rev защищены мьютексом. Применение
// локального состояния — только на главном потоке (AppSync.cpp).
//
// dirty-наборы дублируются в таблицу outbox (SQLite): пометки переживают
// перезапуск, поэтому первый синк процесса отправляет только накопленные
// изменения.
//
// Форматы времени:
//   клиент ("YYYY_MM_DD_HH_MM_SS[_mmm]", UTC-момент)
//   сервер ("YYYY-MM-DD HH:MM:SS.mmm", UTC по договорённости)
// Конвертация — только форматирование UTC в этом модуле (без внешних библиотек).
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

    // Контракт идентификатора сущности на сервере: [A-Za-z0-9_-]{1,64}.
    // Клиент обязан проверять id тем же правилом: иначе сервер такой элемент
    // не примет, а локальная правка потерялась бы молча (см. Push → skipped).
    bool IsValidEntityId(const std::wstring& id);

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
    // Метаданные (notes) и текст (note_texts) помечаются и подтверждаются раздельно.
    void MarkNoteMetaDirty(const std::wstring& id);
    void MarkNoteTextDirty(const std::wstring& id);
    void MarkNoteDirty(const std::wstring& id);   // обе части (новая заметка)
    void MarkFolderDirty(const std::wstring& id);
    void MarkCanvasDirty(const std::wstring& id);
    // Пометить всё локальное (первый синк в режиме Server).
    void MarkAllDirty();
    void UnmarkTaskDirty(const std::wstring& id);
    void UnmarkNoteMetaDirty(const std::wstring& id);
    void UnmarkNoteTextDirty(const std::wstring& id);
    void UnmarkNoteDirty(const std::wstring& id);   // обе части
    void UnmarkFolderDirty(const std::wstring& id);
    void UnmarkCanvasDirty(const std::wstring& id);

    bool IsTaskDirty(const std::wstring& id);
    bool IsNoteMetaDirty(const std::wstring& id);
    bool IsNoteTextDirty(const std::wstring& id);
    bool IsFolderDirty(const std::wstring& id);
    bool IsCanvasDirty(const std::wstring& id);

    // ---- Настройки: quick_search (сущность setting/quick_search) ----
    // Пометка переживает перезапуск (outbox). Старт/MarkAllDirty НЕ помечают
    // настройки: новый ПК должен сначала забрать серверное значение pull'ом.
    void MarkSettingsDirty();
    void UnmarkSettingsDirty();
    bool IsSettingsDirty();

    bool HasDirty();

    struct DirtySets {
        std::vector<std::wstring> taskIds;     // изменённые/удалённые задачи
        std::vector<std::wstring> noteMetaIds; // изменённые notes (meta/tombstone)
        std::vector<std::wstring> noteTextIds; // изменённые note_texts
        std::vector<std::wstring> folderIds;
        std::vector<std::wstring> canvasIds;
        bool settings = false;                 // quick_search изменён локально
    };

    // Снимок dirty-набора вместе с поколениями: CommitDirty удалит только
    // те id, которые не успели пометить заново, пока шёл push.
    struct DirtySnapshot {
        DirtySets ids;
        std::vector<std::pair<std::wstring, uint64_t>> taskGens;
        std::vector<std::pair<std::wstring, uint64_t>> noteMetaGens;
        std::vector<std::pair<std::wstring, uint64_t>> noteTextGens;
        std::vector<std::pair<std::wstring, uint64_t>> folderGens;
        std::vector<std::pair<std::wstring, uint64_t>> canvasGens;
        uint64_t settingsGen = 0;              // поколение на момент снимка
    };
    DirtySnapshot SnapshotDirty();
    // Снимает dirty/outbox только если данные и ревизия успешно сохранены.
    void CommitDirty(const DirtySnapshot& snapshot, bool persistedOk);

    // Выбрать из снимка очередной пакет push: не более SYNC_MAX_ITEMS элементов
    // в каждой секции и фактический UTF-8 размер JSON в пределах бюджета.
    // Пара заметка+текст не разрывается. hasMore — остались невыбранные
    // валидные элементы (будут отправлены следующим пакетом).
    DirtySnapshot SelectPushBatch(const DirtySnapshot& all,
        const std::wstring& quickSearch,
        const std::vector<Task>& tasks, const std::vector<Tombstone>& delTasks,
        const std::vector<Note>& notes, const std::vector<Tombstone>& delNotes,
        const std::vector<NoteFolder>& folders, const std::vector<Tombstone>& delFolders,
        const std::vector<Canvas>& canvases, const std::vector<Tombstone>& delCanvases,
        bool& hasMore);

    // ---- Pull ----
    struct PullResult {
        std::vector<Task>              tasks;         // изменённые/новые задачи
        std::vector<Tombstone>         deletedTasks;
        std::vector<Note>              notes;         // полные заметки (совместимость)
        std::vector<ServerNoteDelta>   noteDeltas;    // заметки с признаком «пришёл текст»
        std::vector<Tombstone>         deletedNotes;
        std::vector<NoteFolder>        folders;       // папки заметок
        std::vector<Tombstone>         deletedFolders;
        std::vector<Canvas>            canvases;      // холсты
        std::vector<Tombstone>         deletedCanvases;
        // quick_search с сервера (локально применяет AppSync, если нет dirty).
        bool                           hasQuickSearch = false;
        std::wstring                   quickSearch;
        std::wstring                   quickSearchModified; // клиентский UTC-формат
        std::wstring rev;
        bool resetRequired = false;
        std::wstring error;
    };

    // Скачать все дельты с сервера (цикл по has_more) с явно заданной base_rev.
    bool PullFrom(const taskas_server::Config& cfg, const std::wstring& baseRev,
        PullResult& out);

    // ---- Push ----
    // Элементы, которые локальная сериализация не отправила (невалидный id,
    // запись отсутствует в снимке, превышен лимит размера заметки). Сервер о
    // них не узнает, поэтому подтверждать их нельзя: AppSync оставит их
    // dirty/outbox и покажет пользователю причину.
    struct SkippedIds {
        std::vector<std::wstring> taskIds;
        std::vector<std::wstring> noteMetaIds;
        std::vector<std::wstring> noteTextIds;
        std::vector<std::wstring> folderIds;
        std::vector<std::wstring> canvasIds;
        std::wstring reason;   // первая причина — для сообщения пользователю
    };

    struct PushOutcome {
        std::vector<Task>               tasks;         // дельты из ответа
        std::vector<Tombstone>          deletedTasks;
        std::vector<ServerNoteDelta>    noteDeltas;
        std::vector<Tombstone>          deletedNotes;
        std::vector<NoteFolder>         folders;
        std::vector<Tombstone>          deletedFolders;
        std::vector<Canvas>             canvases;
        std::vector<Tombstone>          deletedCanvases;
        // quick_search из ответа push (если сервер прислал новее base_rev).
        bool                            hasQuickSearch = false;
        std::wstring                    quickSearch;
        std::wstring                    quickSearchModified;
        std::vector<ServerConflictInfo> conflicts;
        SkippedIds                      skipped;       // не отправлено локально
        // Есть конфликт server_newer, но сервер не прислал версию элемента —
        // нужна полная сверка (pull с base_rev = 0) на следующем цикле.
        bool needsFullRepull = false;
        // true — push был отклонён reset_required; клиент перезагрузил полный
        // снимок (base_rev=0) и успешно повторил push. Изменения этого цикла
        // подтверждает обычный путь CommitDirty; если повтор тоже отклонён,
        // Push вернёт false, а dirty/outbox останутся.
        bool resetRequired = false;
    };

    // Отправить изменения (полные объекты по id) и собрать ответ.
    // quickSearch передаётся снимком с главного потока: при dirty.settings
    // уходит changes.settings=[{id:"quick_search",value:...}].
    // outRev — ревизия, до которой клиент синхронизирован после push.
    bool Push(const taskas_server::Config& cfg, const DirtySets& dirty,
        const std::wstring& quickSearch,
        const std::wstring& quickSearchModified,
        const std::vector<Task>& tasks, const std::vector<Tombstone>& delTasks,
        const std::vector<Note>& notes, const std::vector<Tombstone>& delNotes,
        const std::vector<NoteFolder>& folders,
        const std::vector<Tombstone>& delFolders,
        const std::vector<Canvas>& canvases,
        const std::vector<Tombstone>& delCanvases,
        std::wstring& outRev, std::wstring& outError,
        PushOutcome* out = nullptr);

    // ---- Конверсия времени/дат ----
    // Клиентское UTC "YYYY_MM_DD_HH_MM_SS[_mmm]" → UTC
    // "YYYY-MM-DD HH:MM:SS.mmm". false — строка не разобралась.
    bool ClientTimeToServer(const std::wstring& clientTs, std::wstring& outServerUtc);
    // UTC "YYYY-MM-DD HH:MM:SS[.mmm]" → клиентский UTC-формат.
    bool ServerTimeToClient(const std::wstring& serverUtc, std::wstring& outClientLocal);
    // SYSTEMTIME (год/месяц/день) → "YYYY-MM-DD".
    bool ClientDueToServer(const SYSTEMTIME& due, std::wstring& outDate);
    // "YYYY-MM-DD" → SYSTEMTIME (только дата, время 0).
    bool ServerDueToClient(const std::wstring& date, SYSTEMTIME& outDue);

} // namespace ServerSync
