<?php

declare(strict_types=1);

/**
 * POST /api/sync.php — главный эндпоинт синхронизации.
 *
 * Запрос:
 *   {"base_rev":N,"changes":{"tasks":[...],"note_folders":[...],"notes":[...],"note_texts":[...],"canvases":[...],"files":[...]}}
 * Ответ:
 *   {"rev":M,"up_to_date":bool,"changes":{...},"conflicts":[...],
 *    "has_more":bool,"reset_required":bool,"applied":{...},"server_time":"..."}
 *
 * Модель ревизий:
 *   * у пользователя один монотонный счётчик (user_rev);
 *   * любое изменение получает новую ревизию и пишется в rev строки;
 *   * клиент хранит base_rev и получает все строки с rev > base_rev;
 *   * в ответе rev — «точка, до которой клиент теперь синхронизирован»
 *     (обычно head; меньше head — если ответ порезан окном и has_more=true).
 *
 * Fast-path: changes пустые и base_rev === head → пустой ответ без выборок.
 * Reset: если base_rev < prune_before (клиент отстал больше срока хранения
 * надгробий) или base_rev > head (сервер откатился), push НЕ применяется,
 * ревизии не выделяются; ответ содержит reset_required=true, и клиент
 * перезагружает данные целиком. Pull-окно при этом отдаётся как обычно
 * (has_more), поэтому полная загрузка с base_rev=0 работает и после reset.
 * Конфликты: если серверная updated_at строго новее присланной — элемент
 * не применяется и попадает в conflicts с причиной server_newer.
 * Вся работа — в одной короткой транзакции; счётчик блокируется FOR UPDATE.
 */

require_once dirname(__DIR__) . '/lib/json.php';
require_once dirname(__DIR__) . '/lib/db.php';
require_once dirname(__DIR__) . '/lib/auth.php';
require_once dirname(__DIR__) . '/lib/rev.php';
require_once dirname(__DIR__) . '/lib/files.php';

// Ограничения, чтобы один запрос не съел память/время сервера.
const SYNC_MAX_ITEMS = 5_000;
const SYNC_MAX_TASK_TEXT = 262_144;       // 256 КиБ
const SYNC_MAX_TITLE = 255;
const SYNC_MAX_NOTE_CONTENT = 1_048_576;  // 1 МиБ
const SYNC_MAX_CANVAS_DATA = 4_194_304;   // 4 МиБ JSON на один холст
const SYNC_MAX_EXTRA = 255;
const SYNC_MAX_NAME = 255;
const SYNC_MAX_SETTING_BYTES = 16_384;    // 16 КиБ UTF-8 на значение настройки
const SYNC_REV_WINDOW = 500;              // сколько ревизий максимум отдаём за один pull

/** Элемент не прошёл валидацию (не ошибка запроса — попадает в conflicts). */
final class SyncItemInvalid extends Exception
{
    public function __construct(public readonly string $reason)
    {
        parent::__construct($reason);
    }
}

json_endpoint('POST', static function (): void {
    $user = require_auth();
    $userId = (int) $user['id'];
    $body = read_json_body();

    $baseRev = sync_parse_base_rev($body['base_rev'] ?? null);
    $push = sync_parse_changes($body['changes'] ?? []);

    $response = db_tx(static function (PDO $pdo) use ($userId, $baseRev, $push): array {
        return sync_run($pdo, $userId, $baseRev, $push);
    });

    // Содержимое файлов, помеченных deleted через sync, освобождаем
    // ПОСЛЕ commit и вне транзакции (GC берёт свои блокировки и изымает blob
    // через карантин). Список — служебный, в ответ клиенту не попадает.
    if (!empty($response['_gc_sha256']) && is_array($response['_gc_sha256'])) {
        $gcPdo = db();
        foreach ($response['_gc_sha256'] as $gcSha) {
            try {
                gc_blob_if_unreferenced($gcPdo, (string) $gcSha);
            } catch (Throwable $e) {
                // Удаление содержимого — best effort: не ломаем ответ sync.
                error_log('[taskas] sync blob gc failed: ' . $e->getMessage());
            }
        }
    }
    unset($response['_gc_sha256']);

    json_send(200, $response);
});

// =============================================================
// Запрос
// =============================================================

/** base_rev: неотрицательное целое (число или строка из цифр). */
function sync_parse_base_rev(mixed $value): int
{
    if (is_int($value) && $value >= 0) {
        return $value;
    }
    if (is_string($value) && preg_match('/\A\d{1,18}\z/', $value) === 1) {
        return (int) $value;
    }
    throw new ApiError('bad_request', 'Field "base_rev" must be a non-negative integer');
}

/**
 * Разобрать и проверить структуру changes.
 *
 * @return array{tasks:list<array<string,mixed>>,note_folders:list<array<string,mixed>>,notes:list<array<string,mixed>>,note_texts:list<array<string,mixed>>,files:list<array<string,mixed>>,settings:list<array<string,mixed>>}
 */
function sync_parse_changes(mixed $changes): array
{
    $result = [
        'tasks' => [],
        'note_folders' => [],
        'notes' => [],
        'note_texts' => [],
        'canvases' => [],
        'files' => [],
        'settings' => [],
    ];

    if ($changes === [] || $changes === null) {
        return $result;
    }
    if (!is_array($changes)) {
        throw new ApiError('bad_request', 'Field "changes" must be an object');
    }

    foreach ($changes as $entity => $items) {
        if (!is_string($entity) || !array_key_exists($entity, $result)) {
            throw new ApiError('bad_request', 'Unknown changes section: ' . (string) $entity);
        }
        if (!is_array($items)) {
            throw new ApiError('bad_request', 'Section "' . $entity . '" must be an array');
        }
        if (count($items) > SYNC_MAX_ITEMS) {
            throw new ApiError('payload_too_large', 'Too many items in "' . $entity . '"', 413);
        }
        foreach ($items as $item) {
            if (!is_array($item)) {
                throw new ApiError('bad_request', 'Each item in "' . $entity . '" must be an object');
            }
            $result[$entity][] = $item;
        }
    }

    return $result;
}

// =============================================================
// Основной сценарий
// =============================================================

/**
 * Выполнить синхронизацию в переданной транзакции.
 *
 * @param array{tasks:list<array<string,mixed>>,note_folders:list<array<string,mixed>>,notes:list<array<string,mixed>>,note_texts:list<array<string,mixed>>,files:list<array<string,mixed>>,settings:list<array<string,mixed>>} $push
 * @return array<string,mixed>
 */
function sync_run(PDO $pdo, int $userId, int $baseRev, array $push): array
{
    // Блокируем счётчик ревизий: все записи пользователя сериализуются.
    $next = rev_lock_next($pdo, $userId);
    $headBefore = $next - 1;
    // Водяной знак компакции надгробий. Клиент, отставший ниже него,
    // был офлайн дольше срока хранения надгробий — его локальное состояние может
    // содержать записи, которые сервер уже удалил физически. Такому клиенту
    // сообщаем reset_required, чтобы он перезагрузил данные, а не «воскресил» их.
    $pruneBefore = rev_prune_before($pdo, $userId);

    // Reset-проверка ДО обработки push: если клиент отстал ниже водяного знака
    // (в локальном состоянии есть уже физически удалённое) или его base_rev
    // впереди сервера (откат БД), push применять нельзя — изменения не пишем и
    // ревизии не выделяем. Pull при этом отдаём как обычно: по флагу
    // reset_required клиент сбрасывает состояние и перезагружается с
    // base_rev=0, а страницы полной загрузки (has_more) продолжают работать.
    $resetRequired = $baseRev < $pruneBefore || $baseRev > $headBefore;

    $pushEmpty = true;
    foreach ($push as $items) {
        if ($items !== []) {
            $pushEmpty = false;
            break;
        }
    }

    // Fast-path: делать нечего — ни выгрузки, ни записи (и reset не требуется).
    if (!$resetRequired && $pushEmpty && $baseRev === $headBefore) {
        return [
            'rev' => $headBefore,
            'up_to_date' => true,
            'changes' => new stdClass(),
            'conflicts' => [],
            'has_more' => false,
            'reset_required' => false,
            'applied' => [
                'tasks' => 0, 'note_folders' => 0, 'notes' => 0,
                'note_texts' => 0, 'canvases' => 0, 'files' => 0, 'settings' => 0,
            ],
            'server_time' => utc_now_iso(),
        ];
    }

    // 1. Проверка push-элементов и разрешение конфликтов (без записи).
    // При reset push не проверяем и не применяем: клиент сбросит состояние,
    // поэтому коды не выдаются и конфликты по присланным элементам не считаются.
    $conflicts = [];
    $issuedCodes = []; // Коды, выданные в этом запросе (ещё не видны в БД)
    if ($resetRequired) {
        $toApply = [
            'tasks' => [], 'note_folders' => [], 'notes' => [],
            'note_texts' => [], 'canvases' => [], 'files' => [], 'settings' => [],
        ];
    } else {
        $toApply = [
            'tasks' => sync_check_tasks($pdo, $userId, $push['tasks'], $conflicts),
            'note_folders' => sync_check_note_folders($pdo, $userId, $push['note_folders'], $conflicts),
            'notes' => sync_check_notes($pdo, $userId, $push['notes'], $conflicts),
            'note_texts' => sync_check_note_texts($pdo, $userId, $push['note_texts'], $conflicts),
            'canvases' => sync_check_canvases($pdo, $userId, $push['canvases'], $conflicts),
            'files' => sync_check_files($pdo, $userId, $push['files'], $conflicts, $issuedCodes),
            'settings' => sync_check_settings($pdo, $userId, $push['settings'], $conflicts),
        ];
    }

    $total = 0;
    foreach ($toApply as $items) {
        $total += count($items);
    }

    // 2. Выделяем ревизии и применяем изменения.
    $applied = [
        'tasks' => 0, 'note_folders' => 0, 'notes' => 0,
        'note_texts' => 0, 'canvases' => 0, 'files' => 0, 'settings' => 0,
    ];
    $gcShas = [];
    $headAfter = $headBefore;
    if ($total > 0) {
        $rev = allocate_revs($pdo, $userId, $total);
        $headAfter = $rev - 1 + $total;
        foreach ($toApply['tasks'] as $item) {
            sync_upsert_task($pdo, $userId, $item, $rev++);
            $applied['tasks']++;
        }
        foreach ($toApply['note_folders'] as $item) {
            sync_upsert_note_folder($pdo, $userId, $item, $rev++);
            $applied['note_folders']++;
        }
        foreach ($toApply['notes'] as $item) {
            sync_upsert_note($pdo, $userId, $item, $rev++);
            $applied['notes']++;
        }
        foreach ($toApply['note_texts'] as $item) {
            sync_upsert_note_text($pdo, $userId, $item, $rev++);
            $applied['note_texts']++;
        }
        foreach ($toApply['canvases'] as $item) {
            sync_upsert_canvas($pdo, $userId, $item, $rev++);
            $applied['canvases']++;
        }
        foreach ($toApply['files'] as $item) {
            sync_upsert_file($pdo, $userId, $item, $rev++);
            $applied['files']++;
            if ((int) $item['data']['deleted'] === 1) {
                // Кандидат на освобождение содержимого; реально удалит GC после commit.
                $gcShas[] = (string) $item['data']['sha256'];
            }
        }
        foreach ($toApply['settings'] as $item) {
            sync_upsert_setting($pdo, $userId, $item, $rev++);
            $applied['settings']++;
        }
    }

    // 3. Выдаём все строки в окне (base_rev; windowEnd].
    // В окне не больше SYNC_REV_WINDOW ревизий — большой первый синк идёт порциями.
    $windowEnd = min($headAfter, $baseRev + SYNC_REV_WINDOW);
    if ($windowEnd < 0) {
        $windowEnd = 0;
    }

    $changes = [
        'tasks' => sync_pull_tasks($pdo, $userId, $baseRev, $windowEnd),
        'note_folders' => sync_pull_note_folders($pdo, $userId, $baseRev, $windowEnd),
        'notes' => sync_pull_notes($pdo, $userId, $baseRev, $windowEnd),
        'note_texts' => sync_pull_note_texts($pdo, $userId, $baseRev, $windowEnd),
        'canvases' => sync_pull_canvases($pdo, $userId, $baseRev, $windowEnd),
        'files' => sync_pull_files($pdo, $userId, $baseRev, $windowEnd),
        'settings' => sync_pull_settings($pdo, $userId, $baseRev, $windowEnd),
    ];

    $pulled = 0;
    foreach ($changes as $items) {
        $pulled += count($items);
    }

    $response = [
        'rev' => $windowEnd,
        // true только когда клиенту нечего применять и конфликтов нет
        'up_to_date' => ($pulled === 0 && $conflicts === [] && $windowEnd === $baseRev),
        'changes' => $changes,
        'conflicts' => $conflicts,
        'has_more' => $windowEnd < $headAfter,
        'reset_required' => $baseRev > $headAfter || $baseRev < $pruneBefore,
        'applied' => $applied,
        'server_time' => utc_now_iso(),
    ];
    if ($gcShas !== []) {
        // Служебное поле: обрабатывается эндпоинтом после commit и вырезается
        // из ответа, клиенту не отдаётся.
        $response['_gc_sha256'] = array_values(array_unique($gcShas));
    }

    return $response;
}

// =============================================================
// Проверка и нормализация push-элементов
// =============================================================

/** Первое найденное поле из списка альтернативных имён. */
function sync_pick(array $item, array $keys, mixed $default = null): mixed
{
    foreach ($keys as $key) {
        if (array_key_exists($key, $item)) {
            return $item[$key];
        }
    }
    return $default;
}

/** Идентификатор сущности (обязательный). */
function sync_entity_id(array $item): string
{
    $id = $item['id'] ?? null;
    if (!is_valid_entity_id($id)) {
        throw new SyncItemInvalid('invalid_id');
    }
    return (string) $id;
}

/** id для отчёта о конфликте (может быть мусором). */
function sync_conflict_id(array $item): string
{
    $id = $item['id'] ?? '';
    if (is_string($id) && strlen($id) <= 64) {
        return $id;
    }
    return '';
}

/** Обязательная updated_at в каноническом UTC-виде. */
function sync_required_datetime(array $item): string
{
    $raw = sync_pick($item, ['updated_at', 'updatedAt'], null);
    if (!is_string($raw)) {
        throw new SyncItemInvalid('invalid_updated_at');
    }
    $value = normalize_client_datetime($raw);
    if ($value === null) {
        throw new SyncItemInvalid('invalid_updated_at');
    }
    return $value;
}

/** Строковое поле с ограничением длины (null трактуется как ""). */
function sync_string(array $item, array $keys, int $maxLength, string $default = ''): string
{
    $value = sync_pick($item, $keys, $default);
    if ($value === null) {
        return $default;
    }
    if (!is_string($value)) {
        throw new SyncItemInvalid('invalid_field');
    }
    if (text_length($value) > $maxLength) {
        throw new SyncItemInvalid('field_too_long');
    }
    return $value;
}

/** Целочисленное поле в диапазоне [min, max]. */
function sync_int(array $item, array $keys, int $default, int $min, int $max): int
{
    $value = sync_pick($item, $keys, $default);
    if (is_int($value)) {
        $number = $value;
    } elseif (is_bool($value)) {
        $number = $value ? 1 : 0;
    } elseif (is_string($value) && preg_match('/\A-?\d{1,9}\z/', $value) === 1) {
        $number = (int) $value;
    } else {
        throw new SyncItemInvalid('invalid_field');
    }
    if ($number < $min || $number > $max) {
        throw new SyncItemInvalid('invalid_field');
    }
    return $number;
}

/** due_date: null или "YYYY-MM-DD". */
function sync_due_date(array $item): ?string
{
    $raw = sync_pick($item, ['due_date', 'dueDate'], null);
    if ($raw === null || $raw === '') {
        return null;
    }
    if (!is_string($raw) || preg_match('/\A(\d{4})-(\d{2})-(\d{2})\z/', $raw, $m) !== 1) {
        throw new SyncItemInvalid('invalid_due_date');
    }
    if (!checkdate((int) $m[2], (int) $m[3], (int) $m[1])) {
        throw new SyncItemInvalid('invalid_due_date');
    }
    return $raw;
}

/** Добавить запись в conflicts. */
function sync_add_conflict(array &$conflicts, string $entity, string $id, string $reason, array $extra = []): void
{
    $conflicts[] = ['entity' => $entity, 'id' => $id, 'reason' => $reason] + $extra;
}

/**
 * Совпадает ли присланный элемент с уже сохранённой строкой.
 *
 * Если клиент повторяет push с тем же updated_at и тем же содержимым, писать
 * нечего: строка не перезаписывается и ревизия не тратится. Иначе каждый
 * повторный push (ретрай, повторная отправка набора) раздувал бы rev и заново
 * выталкивал строку во все pull-окна остальным устройствам.
 *
 * @param array<string,mixed> $data   нормализованные данные из запроса
 * @param array<string,mixed> $row    строка из БД (updated_at уже канонизирован)
 * @param list<string>        $fields список сравниваемых полей
 */
function sync_row_unchanged(array $data, array $row, array $fields): bool
{
    foreach ($fields as $field) {
        $have = $row[$field] ?? null;
        $want = $data[$field] ?? null;
        if ($have === null || $want === null) {
            if ($have !== $want) {
                return false;
            }
            continue;
        }
        if (is_int($want)) {
            if ((int) $have !== $want) {
                return false;
            }
            continue;
        }
        if ((string) $have !== (string) $want) {
            return false;
        }
    }
    return true;
}

/** Привести строку из БД к виду, пригодному для sync_row_unchanged(). */
function sync_row_canonical(array $row, string $canonicalUpdatedAt): array
{
    $row['updated_at'] = $canonicalUpdatedAt;
    return $row;
}

/**
 * @return list<array{existing:bool,data:array<string,mixed>}>
 */
function sync_check_tasks(PDO $pdo, int $userId, array $items, array &$conflicts): array
{
    $result = [];
    $seen = [];
    $lookup = $pdo->prepare(
        'SELECT text, state, was_red, has_due, due_date, priority, extra1, extra2, extra3, extra4, extra5, '
        . 'updated_at, deleted, rev FROM tasks WHERE user_id = ? AND id = ? LIMIT 1'
    );

    foreach ($items as $item) {
        try {
            $id = sync_entity_id($item);
            if (isset($seen[$id])) {
                throw new SyncItemInvalid('duplicate_id');
            }
            $updatedAt = sync_required_datetime($item);

            $lookup->execute([$userId, $id]);
            $server = $lookup->fetch();
            $serverAt = $server === false ? null : db_datetime_canonical((string) $server['updated_at']);
            if ($serverAt !== null && strcmp($serverAt, $updatedAt) > 0) {
                sync_add_conflict($conflicts, 'tasks', $id, 'server_newer', [
                    'server_updated_at' => $serverAt,
                    'server_rev' => (int) $server['rev'],
                    'client_updated_at' => $updatedAt,
                ]);
                continue;
            }

            $data = [
                'id' => $id,
                'text' => sync_string($item, ['text'], SYNC_MAX_TASK_TEXT),
                'state' => sync_int($item, ['state'], 1, 0, 2),
                'was_red' => sync_int($item, ['was_red', 'wasRed'], 0, 0, 1),
                'has_due' => sync_int($item, ['has_due', 'hasDue'], 0, 0, 1),
                'due_date' => sync_due_date($item),
                'priority' => sync_int($item, ['priority'], -1, -128, 127),
                'extra1' => sync_string($item, ['extra1'], SYNC_MAX_EXTRA),
                'extra2' => sync_string($item, ['extra2'], SYNC_MAX_EXTRA),
                'extra3' => sync_string($item, ['extra3'], SYNC_MAX_EXTRA),
                'extra4' => sync_string($item, ['extra4'], SYNC_MAX_EXTRA),
                'extra5' => sync_string($item, ['extra5'], SYNC_MAX_EXTRA),
                'updated_at' => $updatedAt,
                'deleted' => sync_int($item, ['deleted'], 0, 0, 1),
            ];
            $seen[$id] = true;
            if ($server !== false && sync_row_unchanged($data, sync_row_canonical($server, (string) $serverAt), [
                'text', 'state', 'was_red', 'has_due', 'due_date', 'priority',
                'extra1', 'extra2', 'extra3', 'extra4', 'extra5', 'updated_at', 'deleted',
            ])) {
                continue; // состояние не изменилось — не пишем и не тратим ревизию
            }
            $result[] = ['existing' => $server !== false, 'data' => $data];
        } catch (SyncItemInvalid $e) {
            sync_add_conflict($conflicts, 'tasks', sync_conflict_id($item), $e->reason);
        }
    }

    return $result;
}

/**
 * Папки заметок: плоские строки с parent_id. Отсутствие parent_id у старого
 * клиента трактуем как корень (папок в старых клиентах не было).
 *
 * @return list<array{existing:bool,data:array<string,mixed>}>
 */
function sync_check_note_folders(PDO $pdo, int $userId, array $items, array &$conflicts): array
{
    $result = [];
    $seen = [];
    $lookup = $pdo->prepare(
        'SELECT parent_id, name, color, updated_at, deleted, rev '
        . 'FROM note_folders WHERE user_id = ? AND id = ? LIMIT 1'
    );
    $childLookup = $pdo->prepare(
        'SELECT 1 FROM note_folders WHERE user_id = ? AND parent_id = ? '
        . 'AND deleted = 0 AND id <> ? LIMIT 1'
    );
    $parentLookup = $pdo->prepare(
        'SELECT parent_id, deleted FROM note_folders WHERE user_id = ? AND id = ? LIMIT 1'
    );

    foreach ($items as $item) {
        try {
            $id = sync_entity_id($item);
            if (isset($seen[$id])) {
                throw new SyncItemInvalid('duplicate_id');
            }
            $updatedAt = sync_required_datetime($item);

            $lookup->execute([$userId, $id]);
            $server = $lookup->fetch();
            $serverAt = $server === false ? null : db_datetime_canonical((string) $server['updated_at']);
            if ($serverAt !== null && strcmp($serverAt, $updatedAt) > 0) {
                sync_add_conflict($conflicts, 'note_folders', $id, 'server_newer', [
                    'server_updated_at' => $serverAt,
                    'server_rev' => (int) $server['rev'],
                    'client_updated_at' => $updatedAt,
                ]);
                continue;
            }

            $parentRaw = sync_pick($item, ['parent_id', 'parentId'], '');
            if ($parentRaw === null) {
                $parentId = '';
            } elseif (is_string($parentRaw)
                && ($parentRaw === '' || is_valid_entity_id($parentRaw))) {
                $parentId = (string) $parentRaw;
            } else {
                throw new SyncItemInvalid('invalid_parent_id');
            }
            if ($parentId === $id) {
                throw new SyncItemInvalid('invalid_parent_id');
            }

            // Цикл: поднимаемся по существующим родителям. Если встречаем
            // саму папку — это попытка сделать её своим предком.
            if ($parentId !== '') {
                $cursor = $parentId;
                for ($depth = 0; $depth < 64 && $cursor !== ''; $depth++) {
                    if ($cursor === $id) {
                        throw new SyncItemInvalid('folder_cycle');
                    }
                    $parentLookup->execute([$userId, $cursor]);
                    $parentRow = $parentLookup->fetch();
                    if ($parentRow === false) {
                        break; // новый родитель в этом же push — проверит клиент
                    }
                    if ((int) $parentRow['deleted'] !== 0) {
                        throw new SyncItemInvalid('invalid_parent_id');
                    }
                    $cursor = (string) $parentRow['parent_id'];
                }
            }

            $deleted = sync_int($item, ['deleted'], 0, 0, 1);
            $name = trim(sync_string($item, ['name'], 255));
            if ($deleted === 0 && $name === '') {
                throw new SyncItemInvalid('empty_name');
            }

            $colorRaw = sync_string($item, ['color'], 6, '4F8C75');
            $color = strtoupper($colorRaw === '' ? '4F8C75' : $colorRaw);
            if (preg_match('/\A[0-9A-F]{6}\z/', $color) !== 1) {
                throw new SyncItemInvalid('invalid_color');
            }

            // Удалять папку с живыми детьми нельзя: сначала их нужно
            // освободить (удалить/перенести). Клиент делает это до запроса,
            // серверная проверка — страховка.
            if ($deleted === 1) {
                $childLookup->execute([$userId, $id, $id]);
                if ($childLookup->fetch() !== false) {
                    sync_add_conflict($conflicts, 'note_folders', $id, 'folder_has_children');
                    continue;
                }
            }

            $data = [
                'id' => $id,
                'parent_id' => $parentId,
                'name' => $name,
                'color' => $color,
                'updated_at' => $updatedAt,
                'deleted' => $deleted,
            ];
            $seen[$id] = true;
            if ($server !== false && sync_row_unchanged($data, sync_row_canonical($server, (string) $serverAt), [
                'parent_id', 'name', 'color', 'updated_at', 'deleted',
            ])) {
                continue;
            }
            $result[] = ['existing' => $server !== false, 'data' => $data];
        } catch (SyncItemInvalid $e) {
            sync_add_conflict($conflicts, 'note_folders', sync_conflict_id($item), $e->reason);
        }
    }

    return $result;
}

/**
 * @return list<array{existing:bool,data:array<string,mixed>}>
 */
function sync_check_notes(PDO $pdo, int $userId, array $items, array &$conflicts): array
{
    $result = [];
    $seen = [];
    $lookup = $pdo->prepare(
        'SELECT title, folder_id, updated_at, deleted, rev FROM notes WHERE user_id = ? AND id = ? LIMIT 1'
    );

    foreach ($items as $item) {
        try {
            $id = sync_entity_id($item);
            if (isset($seen[$id])) {
                throw new SyncItemInvalid('duplicate_id');
            }
            $updatedAt = sync_required_datetime($item);

            $lookup->execute([$userId, $id]);
            $server = $lookup->fetch();
            $serverAt = $server === false ? null : db_datetime_canonical((string) $server['updated_at']);
            if ($serverAt !== null && strcmp($serverAt, $updatedAt) > 0) {
                sync_add_conflict($conflicts, 'notes', $id, 'server_newer', [
                    'server_updated_at' => $serverAt,
                    'server_rev' => (int) $server['rev'],
                    'client_updated_at' => $updatedAt,
                ]);
                continue;
            }

            // folder_id: отсутствие ключа означает «старый клиент» (Android,
            // прежняя Win-сборка). В этом случае НЕ трогаем текущую папку,
            // иначе переименование заметки на Android сбрасывало бы folder_id.
            $hasFolderField = array_key_exists('folder_id', $item)
                || array_key_exists('folderId', $item);
            if ($hasFolderField) {
                $folderRaw = sync_pick($item, ['folder_id', 'folderId'], '');
                if ($folderRaw === null) {
                    $folderId = '';
                } elseif (is_string($folderRaw) && ($folderRaw === '' || is_valid_entity_id($folderRaw))) {
                    $folderId = (string) $folderRaw;
                } else {
                    throw new SyncItemInvalid('invalid_folder_id');
                }
            } else {
                $folderId = $server !== false ? (string) ($server['folder_id'] ?? '') : '';
            }

            $data = [
                'id' => $id,
                'title' => sync_string($item, ['title'], SYNC_MAX_TITLE),
                'folder_id' => $folderId,
                'updated_at' => $updatedAt,
                'deleted' => sync_int($item, ['deleted'], 0, 0, 1),
            ];
            $seen[$id] = true;
            if ($server !== false && sync_row_unchanged($data, sync_row_canonical($server, (string) $serverAt), [
                'title', 'folder_id', 'updated_at', 'deleted',
            ])) {
                continue; // состояние не изменилось — не пишем и не тратим ревизию
            }
            $result[] = ['existing' => $server !== false, 'data' => $data];
        } catch (SyncItemInvalid $e) {
            sync_add_conflict($conflicts, 'notes', sync_conflict_id($item), $e->reason);
        }
    }

    return $result;
}

/**
 * @return list<array{existing:bool,data:array<string,mixed>}>
 */
function sync_check_note_texts(PDO $pdo, int $userId, array $items, array &$conflicts): array
{
    $result = [];
    $seen = [];
    $lookup = $pdo->prepare(
        'SELECT content, updated_at, rev FROM note_texts WHERE user_id = ? AND note_id = ? LIMIT 1'
    );

    foreach ($items as $item) {
        try {
            $noteIdRaw = sync_pick($item, ['note_id', 'noteId'], null);
            if (!is_valid_entity_id($noteIdRaw)) {
                throw new SyncItemInvalid('invalid_id');
            }
            $noteId = (string) $noteIdRaw;
            if (isset($seen[$noteId])) {
                throw new SyncItemInvalid('duplicate_id');
            }
            $updatedAt = sync_required_datetime($item);

            $lookup->execute([$userId, $noteId]);
            $server = $lookup->fetch();
            $serverAt = $server === false ? null : db_datetime_canonical((string) $server['updated_at']);
            if ($serverAt !== null && strcmp($serverAt, $updatedAt) > 0) {
                sync_add_conflict($conflicts, 'note_texts', $noteId, 'server_newer', [
                    'server_updated_at' => $serverAt,
                    'server_rev' => (int) $server['rev'],
                    'client_updated_at' => $updatedAt,
                ]);
                continue;
            }

            $data = [
                'note_id' => $noteId,
                'content' => sync_string($item, ['content'], SYNC_MAX_NOTE_CONTENT),
                'updated_at' => $updatedAt,
            ];
            $seen[$noteId] = true;
            if ($server !== false && sync_row_unchanged($data, sync_row_canonical($server, (string) $serverAt), [
                'content', 'updated_at',
            ])) {
                continue; // состояние не изменилось — не пишем и не тратим ревизию
            }
            $result[] = ['existing' => $server !== false, 'data' => $data];
        } catch (SyncItemInvalid $e) {
            $noteIdRaw = sync_pick($item, ['note_id', 'noteId'], '');
            sync_add_conflict($conflicts, 'note_texts', is_string($noteIdRaw) ? $noteIdRaw : '', $e->reason);
        }
    }

    return $result;
}

/**
 * Холсты: весь документ хранится в data (JSON) и синхронизируется
 * одной строкой. LWW по updated_at; удаление — надгробием deleted=1.
 *
 * @return list<array{existing:bool,data:array<string,mixed>}>
 */
function sync_check_canvases(PDO $pdo, int $userId, array $items, array &$conflicts): array
{
    $result = [];
    $seen = [];
    $lookup = $pdo->prepare(
        'SELECT title, data, updated_at, deleted, rev FROM canvases WHERE user_id = ? AND id = ? LIMIT 1'
    );

    foreach ($items as $item) {
        try {
            $id = sync_entity_id($item);
            if (isset($seen[$id])) {
                throw new SyncItemInvalid('duplicate_id');
            }
            $updatedAt = sync_required_datetime($item);

            $lookup->execute([$userId, $id]);
            $server = $lookup->fetch();
            $serverAt = $server === false ? null : db_datetime_canonical((string) $server['updated_at']);
            if ($serverAt !== null && strcmp($serverAt, $updatedAt) > 0) {
                sync_add_conflict($conflicts, 'canvases', $id, 'server_newer', [
                    'server_updated_at' => $serverAt,
                    'server_rev' => (int) $server['rev'],
                    'client_updated_at' => $updatedAt,
                ]);
                continue;
            }

            $deleted = sync_int($item, ['deleted'], 0, 0, 1);
            $data = $deleted === 1 ? '' : sync_string($item, ['data'], SYNC_MAX_CANVAS_DATA);
            if (strlen($data) > SYNC_MAX_CANVAS_DATA) {
                throw new SyncItemInvalid('field_too_long');
            }
            $data = [
                'id' => $id,
                'title' => sync_string($item, ['title'], SYNC_MAX_TITLE),
                'data' => $data,
                'updated_at' => $updatedAt,
                'deleted' => $deleted,
            ];
            $seen[$id] = true;
            if ($server !== false && sync_row_unchanged($data, sync_row_canonical($server, (string) $serverAt), [
                'title', 'data', 'updated_at', 'deleted',
            ])) {
                continue; // состояние не изменилось — не пишем и не тратим ревизию
            }
            $result[] = ['existing' => $server !== false, 'data' => $data];
        } catch (SyncItemInvalid $e) {
            sync_add_conflict($conflicts, 'canvases', sync_conflict_id($item), $e->reason);
        }
    }

    return $result;
}

/**
 * Владеет ли пользователь содержимым blob'а.
 *
 * Подтверждением служит своя строка `files` с тем же sha256/size: она могла
 * быть создана только через files_commit (включая dedup-ветку) либо более
 * ранним sync этого же пользователя. Строка-надгробие тоже считается
 * подтверждением: содержимое когда-то было получено пользователем.
 */
function sync_user_owns_blob(PDO $pdo, int $userId, string $sha256, int $size): bool
{
    if (!is_valid_sha256($sha256)) {
        return false;
    }
    $stmt = $pdo->prepare(
        'SELECT 1 FROM files WHERE user_id = ? AND sha256 = ? AND size = ? LIMIT 1'
    );
    $stmt->execute([$userId, $sha256, $size]);
    return $stmt->fetchColumn() !== false;
}

/**
 * Файлы: содержимое неизменяемо, поэтому по sync можно менять только
 * name/mime/deleted. Новый file_id принимается только при подтверждённом
 * владении содержимым (своя строка files с тем же sha256/size, см.
 * sync_user_owns_blob) и наличии blob на диске (был загружен через commit).
 *
 * @return list<array{existing:bool,data:array<string,mixed>}>
 */
function sync_check_files(PDO $pdo, int $userId, array $items, array &$conflicts, array &$issuedCodes = []): array
{
    $result = [];
    $seen = [];
    $lookup = $pdo->prepare(
        'SELECT name, mime, size, sha256, short_code, updated_at, deleted, rev FROM files '
        . 'WHERE user_id = ? AND id = ? LIMIT 1'
    );

    foreach ($items as $item) {
        try {
            $id = sync_entity_id($item);
            if (isset($seen[$id])) {
                throw new SyncItemInvalid('duplicate_id');
            }
            $updatedAt = sync_required_datetime($item);

            $lookup->execute([$userId, $id]);
            $server = $lookup->fetch();

            $shaRaw = sync_pick($item, ['sha256'], null);
            if (!is_valid_sha256($shaRaw)) {
                throw new SyncItemInvalid('invalid_sha256');
            }
            $sha = (string) $shaRaw;
            $size = sync_int($item, ['size'], -1, 0, PHP_INT_MAX);
            $deleted = sync_int($item, ['deleted'], 0, 0, 1);
            $name = sync_string($item, ['name'], SYNC_MAX_NAME);
            $mime = sanitize_mime(sync_string($item, ['mime'], 512));

            $serverAt = $server === false ? null : db_datetime_canonical((string) $server['updated_at']);
            if ($serverAt !== null && strcmp($serverAt, $updatedAt) > 0) {
                sync_add_conflict($conflicts, 'files', $id, 'server_newer', [
                    'server_updated_at' => $serverAt,
                    'server_rev' => (int) $server['rev'],
                    'client_updated_at' => $updatedAt,
                ]);
                continue;
            }

            if ($server !== false) {
                // Содержимое файла неизменяемо: id привязан к sha256/size.
                if ((string) $server['sha256'] !== $sha || (int) $server['size'] !== $size) {
                    sync_add_conflict($conflicts, 'files', $id, 'sha_mismatch');
                    continue;
                }
            } else {
                // Новый id: принять строку можно, только если пользователь уже
                // владеет этим содержимым. Проверка идёт до blob_exists, поэтому
                // ответ не раскрывает существование blob'а чужому пользователю.
                if (!sync_user_owns_blob($pdo, $userId, $sha, $size)) {
                    sync_add_conflict($conflicts, 'files', $id, 'blob_not_owned');
                    continue;
                }
                if (!blob_exists($sha)) {
                    sync_add_conflict($conflicts, 'files', $id, 'missing_blob');
                    continue;
                }
                $actualSize = @filesize(file_blob_path($sha));
                if ($actualSize === false || (int) $actualSize !== $size) {
                    sync_add_conflict($conflicts, 'files', $id, 'size_mismatch');
                    continue;
                }
            }

            if ($deleted === 0 && !blob_exists($sha)) {
                sync_add_conflict($conflicts, 'files', $id, 'missing_blob');
                continue;
            }

            // Короткий код: у существующей живой строки сохраняем её код,
            // иначе (новая строка или код ещё не назначен) выдаём новый.
            // Код назначает СЕРВЕР: присланное клиентом поле "code" не используется,
            // чтобы два устройства не принесли конфликтующие коды.
            $existingCode = $server !== false && is_string($server['short_code'] ?? null)
                ? (string) $server['short_code']
                : null;
            if (is_valid_short_code($existingCode)) {
                // При восстановлении надгробия (deleted 1 → 0) код мог быть
                // выдан другому живому файлу — тогда выдаём новый.
                $restoring = $server !== false && (int) $server['deleted'] === 1 && $deleted === 0;
                if ($restoring) {
                    $taken = $pdo->prepare(
                        'SELECT 1 FROM files WHERE user_id = ? AND short_code = ? AND deleted = 0 AND id <> ? LIMIT 1'
                    );
                    $taken->execute([$userId, $existingCode, $id]);
                    if ($taken->fetchColumn() !== false) {
                        $existingCode = null;
                    }
                }
            }
            $code = is_valid_short_code($existingCode) ? $existingCode : short_code_generate($pdo, $userId);
            // Коды, уже выданные в ЭТОМ запросе, ещё не видны в БД —
            // исключаем повторы вручную (проверка занятости смотрит только таблицу).
            $guard = 0;
            while (isset($issuedCodes[$code]) && $guard++ < 100) {
                $code = short_code_generate($pdo, $userId);
            }
            $issuedCodes[$code] = true;

            $data = [
                'id' => $id,
                'name' => $name,
                'mime' => $mime,
                'size' => $size,
                'sha256' => $sha,
                'code' => $code,
                'updated_at' => $updatedAt,
                'deleted' => $deleted,
            ];
            $seen[$id] = true;
            if ($server !== false && sync_row_unchanged($data, sync_row_canonical($server, (string) $serverAt), [
                'name', 'mime', 'size', 'sha256', 'code', 'updated_at', 'deleted',
            ])) {
                continue; // состояние не изменилось — не пишем и не тратим ревизию
            }
            $result[] = ['existing' => $server !== false, 'data' => $data];
        } catch (SyncItemInvalid $e) {
            sync_add_conflict($conflicts, 'files', sync_conflict_id($item), $e->reason);
        }
    }

    // Квота: новые файлы из sync тоже занимают место.
    $quota = (int) cfg('USER_QUOTA', 1024 * 1024 * 1024);
    if ($quota > 0) {
        $used = quota_used($pdo, $userId);
        $kept = [];
        foreach ($result as $entry) {
            if ($entry['existing'] || $entry['data']['deleted'] === 1) {
                $kept[] = $entry;
                continue;
            }
            $used += (int) $entry['data']['size'];
            if ($used > $quota) {
                sync_add_conflict($conflicts, 'files', (string) $entry['data']['id'], 'quota_exceeded');
                continue;
            }
            $kept[] = $entry;
        }
        $result = $kept;
    }

    return $result;
}

/**
 * Настройки: last-write-wins, без конфликтной логики.
 *
 * Клиент присылает только id/value; updated_at ставит сервер, rev берётся из
 * общего счётчика пользователя. Одинаковые id в одном пакете — побеждает
 * последний (дедуп без лишней ревизии).
 *
 * @return list<array{existing:bool,data:array{id:string,value:string}}>
 */
function sync_check_settings(PDO $pdo, int $userId, array $items, array &$conflicts): array
{
    $result = [];
    foreach ($items as $item) {
        try {
            $id = sync_entity_id($item);
            $value = $item['value'] ?? null;
            if (!is_string($value)) {
                throw new SyncItemInvalid('invalid_field');
            }
            if (strlen($value) > SYNC_MAX_SETTING_BYTES) {
                throw new SyncItemInvalid('field_too_long');
            }
            $result[$id] = [
                'existing' => true,
                'data' => ['id' => $id, 'value' => $value],
            ];
        } catch (SyncItemInvalid $e) {
            sync_add_conflict($conflicts, 'settings', sync_conflict_id($item), $e->reason);
        }
    }

    return array_values($result);
}

// =============================================================
// Запись (upsert)
// =============================================================

function sync_upsert_task(PDO $pdo, int $userId, array $entry, int $rev): void
{
    $d = $entry['data'];
    if ($entry['existing']) {
        $stmt = $pdo->prepare(
            'UPDATE tasks SET text = ?, state = ?, was_red = ?, has_due = ?, due_date = ?, priority = ?, '
            . 'extra1 = ?, extra2 = ?, extra3 = ?, extra4 = ?, extra5 = ?, updated_at = ?, deleted = ?, rev = ? '
            . 'WHERE user_id = ? AND id = ?'
        );
        $stmt->execute([
            $d['text'], $d['state'], $d['was_red'], $d['has_due'], $d['due_date'], $d['priority'],
            $d['extra1'], $d['extra2'], $d['extra3'], $d['extra4'], $d['extra5'],
            $d['updated_at'], $d['deleted'], $rev, $userId, $d['id'],
        ]);
        return;
    }

    $stmt = $pdo->prepare(
        'INSERT INTO tasks (user_id, id, text, state, was_red, has_due, due_date, priority, '
        . 'extra1, extra2, extra3, extra4, extra5, updated_at, deleted, rev) '
        . 'VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
    );
    $stmt->execute([
        $userId, $d['id'], $d['text'], $d['state'], $d['was_red'], $d['has_due'], $d['due_date'],
        $d['priority'], $d['extra1'], $d['extra2'], $d['extra3'], $d['extra4'], $d['extra5'],
        $d['updated_at'], $d['deleted'], $rev,
    ]);
}

function sync_upsert_note(PDO $pdo, int $userId, array $entry, int $rev): void
{
    $d = $entry['data'];
    if ($entry['existing']) {
        $pdo->prepare(
            'UPDATE notes SET title = ?, folder_id = ?, updated_at = ?, deleted = ?, rev = ? '
            . 'WHERE user_id = ? AND id = ?'
        )->execute([
            $d['title'], $d['folder_id'], $d['updated_at'], $d['deleted'], $rev,
            $userId, $d['id'],
        ]);
        return;
    }
    $pdo->prepare(
        'INSERT INTO notes (user_id, id, title, folder_id, updated_at, deleted, rev) '
        . 'VALUES (?, ?, ?, ?, ?, ?, ?)'
    )->execute([
        $userId, $d['id'], $d['title'], $d['folder_id'], $d['updated_at'],
        $d['deleted'], $rev,
    ]);
}

function sync_upsert_note_folder(PDO $pdo, int $userId, array $entry, int $rev): void
{
    $d = $entry['data'];
    if ($entry['existing']) {
        $pdo->prepare(
            'UPDATE note_folders SET parent_id = ?, name = ?, color = ?, updated_at = ?, '
            . 'deleted = ?, rev = ? WHERE user_id = ? AND id = ?'
        )->execute([
            $d['parent_id'], $d['name'], $d['color'], $d['updated_at'],
            $d['deleted'], $rev, $userId, $d['id'],
        ]);
        return;
    }
    $pdo->prepare(
        'INSERT INTO note_folders (user_id, id, parent_id, name, color, updated_at, deleted, rev) '
        . 'VALUES (?, ?, ?, ?, ?, ?, ?, ?)'
    )->execute([
        $userId, $d['id'], $d['parent_id'], $d['name'], $d['color'],
        $d['updated_at'], $d['deleted'], $rev,
    ]);
}

function sync_upsert_note_text(PDO $pdo, int $userId, array $entry, int $rev): void
{
    $d = $entry['data'];
    if ($entry['existing']) {
        $pdo->prepare('UPDATE note_texts SET content = ?, updated_at = ?, rev = ? WHERE user_id = ? AND note_id = ?')
            ->execute([$d['content'], $d['updated_at'], $rev, $userId, $d['note_id']]);
        return;
    }
    $pdo->prepare(
        'INSERT INTO note_texts (user_id, note_id, content, updated_at, rev) VALUES (?, ?, ?, ?, ?)'
    )->execute([$userId, $d['note_id'], $d['content'], $d['updated_at'], $rev]);
}

function sync_upsert_canvas(PDO $pdo, int $userId, array $entry, int $rev): void
{
    $d = $entry['data'];
    if ($entry['existing']) {
        $pdo->prepare(
            'UPDATE canvases SET title = ?, data = ?, updated_at = ?, deleted = ?, rev = ? '
            . 'WHERE user_id = ? AND id = ?'
        )->execute([
            $d['title'], $d['data'], $d['updated_at'], $d['deleted'], $rev,
            $userId, $d['id'],
        ]);
        return;
    }
    $pdo->prepare(
        'INSERT INTO canvases (user_id, id, title, data, updated_at, deleted, rev) '
        . 'VALUES (?, ?, ?, ?, ?, ?, ?)'
    )->execute([
        $userId, $d['id'], $d['title'], $d['data'], $d['updated_at'],
        $d['deleted'], $rev,
    ]);
}

function sync_upsert_file(PDO $pdo, int $userId, array $entry, int $rev): void
{
    $d = $entry['data'];
    if ($entry['existing']) {
        $pdo->prepare(
            'UPDATE files SET name = ?, mime = ?, short_code = ?, updated_at = ?, deleted = ?, rev = ? '
            . 'WHERE user_id = ? AND id = ?'
        )->execute([
            $d['name'], $d['mime'], $d['code'], $d['updated_at'], $d['deleted'], $rev, $userId, $d['id'],
        ]);
        return;
    }
    $pdo->prepare(
        'INSERT INTO files (user_id, id, name, mime, size, sha256, short_code, created_at, updated_at, deleted, rev) '
        . 'VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
    )->execute([
        $userId, $d['id'], $d['name'], $d['mime'], $d['size'], $d['sha256'], $d['code'],
        substr(utc_now(), 0, 19), $d['updated_at'], $d['deleted'], $rev,
    ]);
}

/**
 * Настройка: last-write-wins. updated_at — серверное время приёма, rev — из
 * общего счётчика пользователя (выделен в sync_run).
 */
function sync_upsert_setting(PDO $pdo, int $userId, array $entry, int $rev): void
{
    $d = $entry['data'];
    $now = utc_now();
    $pdo->prepare(
        'INSERT INTO user_settings (user_id, id, value, updated_at, rev) VALUES (?, ?, ?, ?, ?) '
        . 'ON DUPLICATE KEY UPDATE value = ?, updated_at = ?, rev = ?'
    )->execute([$userId, $d['id'], $d['value'], $now, $rev, $d['value'], $now, $rev]);
}

// =============================================================
// Pull: строки с rev > base_rev, включая deleted
// =============================================================

function sync_pull_tasks(PDO $pdo, int $userId, int $fromRev, int $toRev): array
{
    if ($toRev <= $fromRev) {
        return [];
    }
    $stmt = $pdo->prepare(
        'SELECT id, text, state, was_red, has_due, due_date, priority, extra1, extra2, extra3, extra4, extra5, '
        . 'updated_at, deleted, rev FROM tasks '
        . 'WHERE user_id = ? AND rev > ? AND rev <= ? ORDER BY rev ASC'
    );
    $stmt->execute([$userId, $fromRev, $toRev]);

    $result = [];
    foreach ($stmt as $row) {
        $result[] = [
            'id' => (string) $row['id'],
            'text' => (string) $row['text'],
            'state' => (int) $row['state'],
            'was_red' => (int) $row['was_red'],
            'has_due' => (int) $row['has_due'],
            'due_date' => $row['due_date'] === null ? null : (string) $row['due_date'],
            'priority' => (int) $row['priority'],
            'extra1' => (string) $row['extra1'],
            'extra2' => (string) $row['extra2'],
            'extra3' => (string) $row['extra3'],
            'extra4' => (string) $row['extra4'],
            'extra5' => (string) $row['extra5'],
            'updated_at' => db_datetime_canonical((string) $row['updated_at']),
            'deleted' => (int) $row['deleted'],
            'rev' => (int) $row['rev'],
        ];
    }
    return $result;
}

function sync_pull_note_folders(PDO $pdo, int $userId, int $fromRev, int $toRev): array
{
    if ($toRev <= $fromRev) {
        return [];
    }
    $stmt = $pdo->prepare(
        'SELECT id, parent_id, name, color, updated_at, deleted, rev FROM note_folders '
        . 'WHERE user_id = ? AND rev > ? AND rev <= ? ORDER BY rev ASC'
    );
    $stmt->execute([$userId, $fromRev, $toRev]);

    $result = [];
    foreach ($stmt as $row) {
        $result[] = [
            'id' => (string) $row['id'],
            'parent_id' => (string) $row['parent_id'],
            'name' => (string) $row['name'],
            'color' => (string) $row['color'],
            'updated_at' => db_datetime_canonical((string) $row['updated_at']),
            'deleted' => (int) $row['deleted'],
            'rev' => (int) $row['rev'],
        ];
    }
    return $result;
}

function sync_pull_notes(PDO $pdo, int $userId, int $fromRev, int $toRev): array
{
    if ($toRev <= $fromRev) {
        return [];
    }
    $stmt = $pdo->prepare(
        'SELECT id, title, folder_id, updated_at, deleted, rev FROM notes '
        . 'WHERE user_id = ? AND rev > ? AND rev <= ? ORDER BY rev ASC'
    );
    $stmt->execute([$userId, $fromRev, $toRev]);

    $result = [];
    foreach ($stmt as $row) {
        $result[] = [
            'id' => (string) $row['id'],
            'title' => (string) $row['title'],
            'folder_id' => (string) ($row['folder_id'] ?? ''),
            'updated_at' => db_datetime_canonical((string) $row['updated_at']),
            'deleted' => (int) $row['deleted'],
            'rev' => (int) $row['rev'],
        ];
    }
    return $result;
}

function sync_pull_note_texts(PDO $pdo, int $userId, int $fromRev, int $toRev): array
{
    if ($toRev <= $fromRev) {
        return [];
    }
    $stmt = $pdo->prepare(
        'SELECT note_id, content, updated_at, rev FROM note_texts '
        . 'WHERE user_id = ? AND rev > ? AND rev <= ? ORDER BY rev ASC'
    );
    $stmt->execute([$userId, $fromRev, $toRev]);

    $result = [];
    foreach ($stmt as $row) {
        $result[] = [
            'note_id' => (string) $row['note_id'],
            'content' => (string) $row['content'],
            'updated_at' => db_datetime_canonical((string) $row['updated_at']),
            'rev' => (int) $row['rev'],
        ];
    }
    return $result;
}

function sync_pull_canvases(PDO $pdo, int $userId, int $fromRev, int $toRev): array
{
    if ($toRev <= $fromRev) {
        return [];
    }
    $stmt = $pdo->prepare(
        'SELECT id, title, data, updated_at, deleted, rev FROM canvases '
        . 'WHERE user_id = ? AND rev > ? AND rev <= ? ORDER BY rev ASC'
    );
    $stmt->execute([$userId, $fromRev, $toRev]);

    $result = [];
    foreach ($stmt as $row) {
        $result[] = [
            'id' => (string) $row['id'],
            'title' => (string) $row['title'],
            'data' => (string) $row['data'],
            'updated_at' => db_datetime_canonical((string) $row['updated_at']),
            'deleted' => (int) $row['deleted'],
            'rev' => (int) $row['rev'],
        ];
    }
    return $result;
}

function sync_pull_files(PDO $pdo, int $userId, int $fromRev, int $toRev): array
{
    if ($toRev <= $fromRev) {
        return [];
    }
    $stmt = $pdo->prepare(
        'SELECT name, mime, size, sha256, short_code, updated_at, deleted, rev FROM files '
        . 'WHERE user_id = ? AND rev > ? AND rev <= ? ORDER BY rev ASC'
    );
    $stmt->execute([$userId, $fromRev, $toRev]);

    $result = [];
    foreach ($stmt as $row) {
        // 32-hex file_id в дельты НЕ отдаём: единственный
        // публичный идентификатор файла — 4-значный `code`. Внутренний PK
        // (user_id, id) остаётся только на сервере; push по-прежнему принимает
        // `id` для совместимости с существующими БД-строками.
        $result[] = [
            'name' => (string) $row['name'],
            'mime' => (string) $row['mime'],
            'size' => (int) $row['size'],
            'sha256' => (string) $row['sha256'],
            // 4-значный код файла; null только у строк, которым код ещё не назначен.
            'code' => $row['short_code'] === null ? null : (string) $row['short_code'],
            'updated_at' => db_datetime_canonical((string) $row['updated_at']),
            'deleted' => (int) $row['deleted'],
            'rev' => (int) $row['rev'],
        ];
    }
    return $result;
}

function sync_pull_settings(PDO $pdo, int $userId, int $fromRev, int $toRev): array
{
    if ($toRev <= $fromRev) {
        return [];
    }
    $stmt = $pdo->prepare(
        'SELECT id, value, updated_at, rev FROM user_settings '
        . 'WHERE user_id = ? AND rev > ? AND rev <= ? ORDER BY rev ASC'
    );
    $stmt->execute([$userId, $fromRev, $toRev]);

    $result = [];
    foreach ($stmt as $row) {
        $result[] = [
            'id' => (string) $row['id'],
            'value' => (string) $row['value'],
            'updated_at' => db_datetime_canonical((string) $row['updated_at']),
            'rev' => (int) $row['rev'],
        ];
    }
    return $result;
}
