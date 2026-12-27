<?php

declare(strict_types=1);

require_once __DIR__ . '/db.php';
require_once __DIR__ . '/json.php';
require_once __DIR__ . '/rev.php';

/**
 * lib/files.php — файловое хранилище.
 *
 * Раскладка:
 *   <FILES_DIR>/<sha256>          — содержимое (общее для всех пользователей);
 *   <FILES_DIR>/tmp/<upload_id>.part — незавершённая загрузка;
 *   <FILES_DIR>/tmp/<upload_id>.json — метаданные загрузки.
 *
 * Имя файла пользователя и upload_id никогда не используются как путь:
 * путь строится только из проверенных sha256/upload_id.
 */

const FILE_CHUNK_SIZE = 4_194_304; // 4 МиБ — рекомендуемый размер чанка

/**
 * Корень хранилища; создаётся при необходимости.
 *
 * Хранилище обязано лежать ВНЕ веб-корня: имена blob'ов — это публичные
 * sha256, которые sync раздаёт всем устройствам пользователя, и если каталог
 * доступен как статика, содержимое читается без авторизации. Проверка
 * выполняется при первом обращении, чтобы деплой с FILES_DIR внутри docroot
 * был замечен сразу, а не через утечку.
 */
function files_root(): string
{
    static $root = null;
    if ($root !== null) {
        return $root;
    }

    $dir = (string) cfg('FILES_DIR', '');
    if ($dir === '') {
        error_log('[taskas] FILES_DIR is not configured');
        throw new RuntimeException('Files storage is not available');
    }
    if (!is_dir($dir) && !@mkdir($dir, 0775, true) && !is_dir($dir)) {
        error_log('[taskas] cannot create FILES_DIR: ' . $dir);
        throw new RuntimeException('Files storage is not available');
    }
    $real = realpath($dir);
    if ($real === false) {
        throw new RuntimeException('Files storage is not available');
    }
    if (!is_writable($real)) {
        error_log('[taskas] FILES_DIR is not writable: ' . $real);
        throw new RuntimeException('Files storage is not available');
    }

    $docRoot = files_public_root();
    if ($docRoot !== '' && files_path_within($real, $docRoot)) {
        error_log(sprintf(
            '[taskas] FILES_DIR (%s) is inside the web document root (%s): move it outside the served tree',
            $real,
            $docRoot
        ));
        throw new RuntimeException('Files storage is not available');
    }

    $root = $real;
    return $root;
}

/**
 * Веб-корень текущего запроса, если его удалось определить.
 *
 * DOCUMENT_ROOT задан в веб-сценарии; для CLI (tools/maintenance.php) он пуст,
 * и проверка уступает решение конфигурации оператора.
 */
function files_public_root(): string
{
    $docRoot = (string) ($_SERVER['DOCUMENT_ROOT'] ?? '');
    if ($docRoot === '') {
        return '';
    }
    $real = realpath($docRoot);
    return $real === false ? '' : $real;
}

/** Лежит ли $path внутри $dir (или совпадает с ним). */
function files_path_within(string $path, string $dir): bool
{
    $normDir = rtrim(str_replace('\\', '/', $dir), '/') . '/';
    $normPath = rtrim(str_replace('\\', '/', $path), '/') . '/';
    return strncasecmp($normPath, $normDir, strlen($normDir)) === 0;
}

/** Каталог незавершённых загрузок. */
function files_tmp_root(): string
{
    static $tmp = null;
    if ($tmp !== null) {
        return $tmp;
    }
    $dir = files_root() . '/tmp';
    if (!is_dir($dir) && !@mkdir($dir, 0775, true) && !is_dir($dir)) {
        throw new RuntimeException('Files tmp storage is not available');
    }
    $tmp = $dir;
    return $tmp;
}

/** Путь к содержимому по sha256. */
function file_blob_path(string $sha256): string
{
    return files_root() . '/' . $sha256;
}

/** Путь к .part. */
function file_part_path(string $uploadId): string
{
    return files_tmp_root() . '/' . $uploadId . '.part';
}

/** Путь к .json метаданных. */
function file_meta_path(string $uploadId): string
{
    return files_tmp_root() . '/' . $uploadId . '.json';
}

/** upload_id — 32 hex-символа. */
function is_valid_upload_id(mixed $id): bool
{
    return is_string($id) && preg_match('/\A[0-9a-f]{32}\z/', $id) === 1;
}

/** Короткий код файла: ровно 4 цифры, ведущие нули значимы ("0000".."9999"). */
function is_valid_short_code(mixed $code): bool
{
    return is_string($code) && preg_match('/\A\d{4}\z/', $code) === 1;
}

/**
 * Сгенерировать свободный 4-значный код.
 *
 * Код НЕ переиспользуется никогда: каждая когда-либо выданная пара
 * (пользователь, код) навсегда остаётся в file_code_history (таблица не
 * участвует в prune надгробий), а дополнительно проверяются все строки files —
 * живые и надгробия. Поэтому сохранённый ранее код или QR не может начать
 * указывать на другой файл: старый код либо по-прежнему ведёт на свой файл,
 * либо даёт 404 — даже после физического удаления старой строки.
 * Следствие: на пользователя выдаётся не более 10 000 кодов за всё время.
 *
 * Вызывать ТОЛЬКО внутри транзакции, которая держит user_rev FOR UPDATE
 * (files_commit / sync / prepare-dedup): это сериализует выдачу кодов
 * для одного пользователя и исключает гонку двух одинаковых кодов.
 *
 * Сначала несколько случайных попыток (обычный случай — файлов мало),
 * затем детерминированный проход по всем 10000 кодов: так «кончились коды»
 * сообщается только когда их действительно нет, а не из-за неудачного рандома.
 */
function short_code_generate(PDO $pdo, int $userId, int $randomAttempts = 60): string
{
    for ($i = 0; $i < $randomAttempts; $i++) {
        $code = sprintf('%04d', random_int(0, 9999));
        if (!short_code_reserved($pdo, $userId, $code)) {
            short_code_reserve($pdo, $userId, $code);
            return $code;
        }
    }

    for ($n = 0; $n <= 9999; $n++) {
        $code = sprintf('%04d', $n);
        if (!short_code_reserved($pdo, $userId, $code)) {
            short_code_reserve($pdo, $userId, $code);
            return $code;
        }
    }

    throw new ApiError('codes_exhausted', 'All 4-digit file codes are in use', 507);
}

/** Занят ли код пользователя когда-либо раньше (история выдач или строки files). */
function short_code_reserved(PDO $pdo, int $userId, string $code): bool
{
    $stmt = $pdo->prepare('SELECT 1 FROM file_code_history WHERE user_id = ? AND short_code = ? LIMIT 1');
    $stmt->execute([$userId, $code]);
    if ($stmt->fetchColumn() !== false) {
        return true;
    }
    $stmt = $pdo->prepare('SELECT 1 FROM files WHERE user_id = ? AND short_code = ? LIMIT 1');
    $stmt->execute([$userId, $code]);
    return $stmt->fetchColumn() !== false;
}

/** Навсегда зарезервировать код за пользователем (идемпотентно). */
function short_code_reserve(PDO $pdo, int $userId, string $code): void
{
    $pdo->prepare('INSERT IGNORE INTO file_code_history (user_id, short_code) VALUES (?, ?)')
        ->execute([$userId, $code]);
}

/**
 * Заголовки с именем файла: Content-Disposition (RFC 6266/5987) + X-File-Name.
 *
 * Единая реализация для API (files_get) и панели (download): имя сначала
 * нормализуется sanitize_file_name(), затем получает ASCII-fallback без путей,
 * управляющих символов, ведущих точек и запрещённых в заголовке символов.
 *
 * X-File-Name отдаётся в percent-encoded UTF-8 (rawurlencode) — не-ASCII
 * в значении заголовка невалиден по RFC 7230, поэтому клиент обязан
 * сделать urldecode/percent-decode.
 */
function file_name_headers(string $name, string $fileId): void
{
    $safe = sanitize_file_name($name);
    $ascii = filename_ascii_fallback($safe, $fileId);
    $encoded = rawurlencode($safe);
    header('Content-Disposition: attachment; filename="' . $ascii . '"; filename*=UTF-8\'\'' . $encoded);
    header('X-File-Name: ' . $encoded);
}

/**
 * ASCII-fallback для имени файла: транслитерация + безопасные символы.
 *
 * Нужен для `Content-Disposition: filename="..."`: старые клиенты и браузеры
 * не понимают `filename*`, а не-ASCII в имени ломает разбор. Для полностью
 * «непереводимых» имён (эмодзи, CJK) отдаём `file_<id>` с сохранением
 * расширения, чтобы клиент не получил безымянный файл.
 */
function filename_ascii_fallback(string $name, string $fileId): string
{
    static $map = [
        'а' => 'a', 'б' => 'b', 'в' => 'v', 'г' => 'g', 'д' => 'd', 'е' => 'e', 'ё' => 'e',
        'ж' => 'zh', 'з' => 'z', 'и' => 'i', 'й' => 'y', 'к' => 'k', 'л' => 'l', 'м' => 'm',
        'н' => 'n', 'о' => 'o', 'п' => 'p', 'р' => 'r', 'с' => 's', 'т' => 't', 'у' => 'u',
        'ф' => 'f', 'х' => 'kh', 'ц' => 'ts', 'ч' => 'ch', 'ш' => 'sh', 'щ' => 'shch',
        'ъ' => '', 'ы' => 'y', 'ь' => '', 'э' => 'e', 'ю' => 'yu', 'я' => 'ya',
        'А' => 'A', 'Б' => 'B', 'В' => 'V', 'Г' => 'G', 'Д' => 'D', 'Е' => 'E', 'Ё' => 'E',
        'Ж' => 'Zh', 'З' => 'Z', 'И' => 'I', 'Й' => 'Y', 'К' => 'K', 'Л' => 'L', 'М' => 'M',
        'Н' => 'N', 'О' => 'O', 'П' => 'P', 'Р' => 'R', 'С' => 'S', 'Т' => 'T', 'У' => 'U',
        'Ф' => 'F', 'Х' => 'Kh', 'Ц' => 'Ts', 'Ч' => 'Ch', 'Ш' => 'Sh', 'Щ' => 'Shch',
        'Ъ' => '', 'Ы' => 'Y', 'Ь' => '', 'Э' => 'E', 'Ю' => 'Yu', 'Я' => 'Ya',
        // украинские/белорусские
        'і' => 'i', 'ї' => 'yi', 'є' => 'ye', 'ґ' => 'g',
        'І' => 'I', 'Ї' => 'Yi', 'Є' => 'Ye', 'Ґ' => 'G',
    ];

    $ascii = strtr($name, $map);
    // всё, что осталось за пределами печатного ASCII, — в подчёркивание
    $ascii = preg_replace('/[^\x20-\x7E]/', '_', $ascii) ?? '';
    // запрещённые в заголовке/на ФС символы
    $ascii = str_replace(
        ['"', '\\', '/', ':', '*', '?', '<', '>', '|', "\r", "\n", "\t"],
        '_',
        $ascii
    );
    $ascii = trim(preg_replace('/\s+/', ' ', $ascii) ?? '');
    $ascii = ltrim($ascii, '.');            // никаких «..» и скрытых файлов
    if (strlen($ascii) > 150) {
        $ascii = substr($ascii, 0, 150);
    }

    // «Осмысленность» имени проверяем по ОСНОВЕ, а не по расширению:
    // иначе «📷.jpg» считался бы нормальным из-за букв в «jpg».
    $dot = strrpos($ascii, '.');
    $stem = $dot === false ? $ascii : substr($ascii, 0, $dot);
    if (preg_match('/[A-Za-z0-9]/', $stem) !== 1) {
        $ext = '';
        if (preg_match('/\.([A-Za-z0-9]{1,10})$/', $name, $m) === 1) {
            $ext = '.' . strtolower($m[1]);
        }
        $idPart = preg_replace('/[^A-Za-z0-9]/', '', $fileId) ?? '';
        $idPart = $idPart === '' ? 'download' : substr($idPart, 0, 16);
        return 'file_' . $idPart . $ext;
    }

    return $ascii === '' ? 'file' : $ascii;
}

/**
 * Гарантировать, что у файла есть код: вернуть существующий или выдать новый.
 *
 * Если у строки short_code = NULL (код ещё не назначен), код назначается
 * и строка получает новую ревизию: код — это метаданные файла, и другие
 * устройства должны узнать его через sync (без ревизии они бы его не увидели).
 * Назначается не более одного раза за жизнь файла, поэтому «лишних» ревизий нет.
 *
 * Назначение атомарно — сначала блокируем счётчик ревизий пользователя
 * (`rev_lock_next`), затем перечитываем строку `FOR UPDATE` (код мог быть уже
 * назначен параллельным запросом), и только потом генерируем новый код.
 * UPDATE содержит `AND short_code IS NULL`; если он ничего не обновил —
 * перечитываем и возвращаем фактический код (никогда не перезаписываем чужой).
 *
 * $rev — уже выделенная ревизия вызывающего (files_commit / sync), чтобы не
 * тратить ещё одну; если null, ревизия выделяется здесь.
 *
 * Вызывать внутри транзакции.
 */
function short_code_ensure(PDO $pdo, int $userId, string $fileId, ?string $current, ?int $rev = null): string
{
    if (is_valid_short_code($current)) {
        short_code_reserve($pdo, $userId, (string) $current);
        return (string) $current;
    }
    if (!$pdo->inTransaction()) {
        throw new LogicException('short_code_ensure() must be called inside a transaction');
    }

    // Блокировка счётчика ДО генерации: два параллельных назначения не могут
    // сгенерировать одинаковый код и не перезапишут уже назначенный.
    rev_lock_next($pdo, $userId);

    $sel = $pdo->prepare('SELECT short_code FROM files WHERE user_id = ? AND id = ? FOR UPDATE');
    $sel->execute([$userId, $fileId]);
    $row = $sel->fetch();
    if ($row === false) {
        // Строку успели удалить (ретеншен/конкурентный delete) — кода нет.
        throw new ApiError('file_not_found', 'File not found', 404);
    }
    if (is_valid_short_code($row['short_code'] ?? null)) {
        short_code_reserve($pdo, $userId, (string) $row['short_code']);
        return (string) $row['short_code'];
    }

    $code = short_code_generate($pdo, $userId);
    if ($rev === null) {
        $rev = next_rev($pdo, $userId);
    }
    $upd = $pdo->prepare(
        'UPDATE files SET short_code = ?, rev = ? WHERE user_id = ? AND id = ? AND short_code IS NULL'
    );
    $upd->execute([$code, $rev, $userId, $fileId]);
    if ($upd->rowCount() === 0) {
        // Кто-то успел раньше (или строку удалили) — возвращаем фактическое состояние.
        $sel->execute([$userId, $fileId]);
        $again = $sel->fetch();
        if ($again !== false && is_valid_short_code($again['short_code'] ?? null)) {
            short_code_reserve($pdo, $userId, (string) $again['short_code']);
            return (string) $again['short_code'];
        }
        throw new ApiError('file_not_found', 'File not found', 404);
    }

    return $code;
}

/**
 * Снять с хранения файлы, не использовавшиеся более N дней (ретеншен).
 *
 * Срок считается по `last_used_at` — «последнее использование» продлевается
 * дедуп-ветками files_prepare / files_commit. `updated_at` при этом НЕ
 * двигается: это чистое LWW-поле sync, и его изменение без новой ревизии
 * навсегда блокировало бы правку файла конфликтом server_newer.
 *
 * Удаление — МЯГКОЕ: строка получает deleted = 1, новую ревизию и надгробие,
 * поэтому другие устройства узнают об удалении через sync, а компакция
 * надгробий (lib/retention.php) поднимет prune_before. Физического удаления
 * живой строки здесь нет: оно иначе оставило бы клиентов с локально «живым»
 * файлом, освобождённым коротким кодом и неразрешимым конфликтом.
 *
 * Содержимое освобождается через gc_blob_if_unreferenced() после commit:
 * blob удаляется только если не осталось ЖИВЫХ ссылок (дедупликация между
 * пользователями учитывается). 4-значный код занят навсегда: после физического
 * prune надгробия его удерживает file_code_history — см. short_code_generate().
 *
 * @return array{disabled:bool,candidates:int,rows:int,blobs:int,bytes:int,cutoff:string}
 */
function purge_expired_files(PDO $pdo, int $days, int $limit = 500, bool $dryRun = false): array
{
    $result = ['disabled' => false, 'candidates' => 0, 'rows' => 0, 'blobs' => 0, 'bytes' => 0, 'cutoff' => ''];
    if ($days <= 0) {
        $result['disabled'] = true;
        return $result;
    }
    if ($limit < 1) {
        $limit = 1;
    }

    // Отсечка в UTC. PHP и MySQL в этом проекте живут по UTC (см. SET time_zone='+00:00'
    // в db()), поэтому сравнение эквивалентно UTC_TIMESTAMP() - INTERVAL N DAY.
    $cutoff = gmdate('Y-m-d H:i:s', time() - $days * 86_400);
    $result['cutoff'] = $cutoff;

    $sel = $pdo->prepare(
        'SELECT user_id, id, sha256, size, updated_at, rev FROM files '
        . 'WHERE deleted = 0 AND last_used_at < ? '
        . 'ORDER BY last_used_at ASC, user_id ASC, id ASC LIMIT ?'
    );
    $sel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $sel->bindValue(2, $limit, PDO::PARAM_INT);
    $sel->execute();
    $rows = $sel->fetchAll();
    $result['candidates'] = count($rows);
    if ($rows === []) {
        return $result;
    }

    if ($dryRun) {
        // Уникальные sha256 набора: сколько blob'ов освободится. Dry-run считает
        // blob'ы ровно так же, как реальный GC: «останется ли хоть одна ЖИВАЯ
        // ссылка», а не «останется ли хоть одна строка».
        $bySha = [];
        foreach ($rows as $row) {
            $sha = (string) $row['sha256'];
            if (!isset($bySha[$sha])) {
                $bySha[$sha] = ['live_rows' => 0, 'size' => (int) $row['size']];
            }
            $bySha[$sha]['live_rows']++;
        }

        $liveCnt = $pdo->prepare('SELECT COUNT(*) FROM files WHERE sha256 = ? AND deleted = 0');
        foreach ($bySha as $sha => $info) {
            $liveCnt->execute([$sha]);
            $liveTotal = (int) $liveCnt->fetchColumn();
            if ($liveTotal - $info['live_rows'] > 0) {
                continue; // остаются живые ссылки — blob сохранится (как в реальном GC)
            }
            $path = file_blob_path($sha);
            if (!is_file($path)) {
                continue; // файла уже нет — реальный GC тоже ничего не удалит
            }
            $blobSize = @filesize($path);
            $result['blobs']++;
            $result['bytes'] += $blobSize === false ? $info['size'] : (int) $blobSize;
        }
        return $result; // rows остаётся 0: ничего не меняли
    }

    // Мягкое удаление — по пользователям, в транзакции: сначала user_rev (порядок
    // user_rev → files), затем условный UPDATE с перепроверкой deleted/last_used_at/rev.
    // Строку, которую sync успел восстановить или изменить (дедуп/повторная загрузка
    // продлила last_used_at, либо сменилась rev), не трогаем (rowCount = 0).
    $byUser = [];
    foreach ($rows as $row) {
        $byUser[(int) $row['user_id']][] = $row;
    }
    $expiredRows = 0;
    foreach ($byUser as $uid => $userRows) {
        $userShas = [];
        $expiredRows += db_tx(static function (PDO $pdo) use ($uid, $userRows, $cutoff, &$userShas): int {
            $rev = rev_lock_next($pdo, $uid);
            $now = utc_now();
            $upd = $pdo->prepare(
                'UPDATE files SET deleted = 1, updated_at = GREATEST(updated_at, ?), rev = ? '
                . 'WHERE user_id = ? AND id = ? AND deleted = 0 AND last_used_at < ? AND rev = ?'
            );
            $expired = 0;
            foreach ($userRows as $row) {
                $upd->execute([
                    $now,
                    $rev + $expired,
                    $uid,
                    (string) $row['id'],
                    $cutoff,
                    (int) $row['rev'],
                ]);
                if ($upd->rowCount() !== 1) {
                    continue; // строку изменили (restore/дедуп) — не трогаем и не тратим ревизию
                }
                $expired++;
                $sha = (string) $row['sha256'];
                if (is_valid_sha256($sha)) {
                    $userShas[$sha] = true;
                }
            }
            if ($expired > 0) {
                // Ревизии потрачены ровно на применённые строки.
                $pdo->prepare('UPDATE user_rev SET next_rev = ? WHERE user_id = ?')
                    ->execute([$rev + $expired, $uid]);
            }
            return $expired;
        });

        // GC — строго после commit этого пользователя; gc_blob_if_unreferenced
        // повторно проверяет живые ссылки под своей транзакцией.
        foreach (array_keys($userShas) as $sha) {
            $path = file_blob_path($sha);
            $sizeBefore = @filesize($path);
            gc_blob_if_unreferenced($pdo, $sha);
            if ($sizeBefore !== false && !is_file($path)) {
                $result['blobs']++;
                $result['bytes'] += (int) $sizeBefore;
            }
        }
    }
    $result['rows'] = $expiredRows;

    return $result;
}

/**
 * Найти файл пользователя по 4-значному коду.
 * $onlyLive=true исключает мягко удалённые строки.
 *
 * Возвращает строку files (как есть) или null. Всегда фильтрует по user_id,
 * поэтому чужой код неотличим от несуществующего (404).
 *
 * @return array<string,mixed>|null
 */
function file_row_by_code(PDO $pdo, int $userId, ?string $code, bool $onlyLive): ?array
{
    if (!is_valid_short_code($code)) {
        return null;
    }
    $live = $onlyLive ? ' AND deleted = 0' : '';
    $stmt = $pdo->prepare('SELECT * FROM files WHERE user_id = ? AND short_code = ?' . $live . ' LIMIT 1');
    $stmt->execute([$userId, $code]);
    $row = $stmt->fetch();

    return $row === false ? null : $row;
}

/**
 * Отметить успешное использование файла (выдача/скачивание) для ретеншена.
 *
 * Продлевает только last_used_at: updated_at и rev — чистое LWW-поле sync,
 * их изменение без новой ревизии дало бы конфликт server_newer. Ошибка записи
 * не должна ломать выдачу файла — это обслуживающая отметка (best effort).
 */
function file_touch_last_used(PDO $pdo, int $userId, string $fileId): void
{
    try {
        $pdo->prepare(
            'UPDATE files SET last_used_at = ? WHERE user_id = ? AND id = ? AND deleted = 0'
        )->execute([utc_now(), $userId, $fileId]);
    } catch (Throwable $e) {
        error_log('[taskas] cannot touch file last_used_at: ' . $e->getMessage());
    }
}

/**
 * Безопасное имя файла (без путей и управляющих символов).
 *
 * Применяется на ВСЕХ путях записи (files_prepare, files_commit, sync push),
 * чтобы в БД не попадало имя, из которого потом нельзя собрать безопасный
 * Content-Disposition: пути, управляющие символы, «.»/«..» и ведущие точки
 * (скрытые файлы) отсекаются здесь, а не при выдаче.
 */
function sanitize_file_name(string $name): string
{
    $name = str_replace("\0", '', $name);
    // Оставляем только последнюю компоненту пути (защита от ../ и C:\).
    $name = str_replace('\\', '/', $name);
    $slash = strrpos($name, '/');
    if ($slash !== false) {
        $name = substr($name, $slash + 1);
    }
    $name = preg_replace('/[\x00-\x1F\x7F]/u', '', $name) ?? '';
    $name = trim(preg_replace('/\s+/u', ' ', $name) ?? '');
    // Ведущие точки: «.», «..», «.hidden» — не имена файлов пользователя.
    $name = ltrim($name, '.');
    if ($name === '' || $name === '.' || $name === '..') {
        return 'file';
    }
    if (function_exists('mb_substr')) {
        $name = mb_substr($name, 0, 200, 'UTF-8');
    } else {
        // Усечение по байтам может разрезать многобайтовый символ: откатываемся
        // к последней валидной границе, чтобы в БД не попал битый UTF-8.
        $name = substr($name, 0, 200);
        $name = preg_replace('/[\x80-\xFF]*\z/', '', $name) ?? $name;
    }
    return $name === '' ? 'file' : $name;
}

/**
 * Нормализовать MIME-тип (или отдать application/octet-stream).
 *
 * Итоговая длина гарантированно помещается в files.mime (VARCHAR(128)):
 * два токена по 63 символа + «/» = 127.
 */
function sanitize_mime(string $mime): string
{
    $mime = strtolower(trim($mime));
    $token = '[a-z0-9][a-z0-9!#$&^_.+-]{0,62}';
    if (preg_match('~\A' . $token . '/' . $token . '\z~', $mime) !== 1) {
        return 'application/octet-stream';
    }
    return $mime;
}

/**
 * MIME, который безопасно отдавать браузеру/WebView с того же origin.
 *
 * «Исполняемые в браузере» типы (HTML, XHTML, SVG) приводятся к
 * application/octet-stream: файл остаётся скачиваемым, но не может быть
 * отрендерен как документ. Настройка SERVE_MIME_ALLOW расширяет список.
 */
function serveable_mime(string $mime): string
{
    static $dangerous = [
        'text/html' => true,
        'text/xhtml' => true,
        'application/xhtml+xml' => true,
        'image/svg+xml' => true,
        'text/xml' => true,
        'application/xml' => true,
    ];
    $normalized = sanitize_mime($mime);
    if (isset($dangerous[$normalized])) {
        return 'application/octet-stream';
    }
    $allow = cfg('SERVE_MIME_ALLOW', []);
    if (is_array($allow) && $allow !== [] && !in_array($normalized, array_map('strval', $allow), true)) {
        return 'application/octet-stream';
    }
    return $normalized;
}

/** Записать метаданные загрузки атомарно. */
function upload_meta_write(array $meta): void
{
    $path = file_meta_path((string) $meta['upload_id']);
    $json = json_encode($meta, JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR);
    $temp = $path . '.tmp';
    if (@file_put_contents($temp, $json) === false || !@rename($temp, $path)) {
        @unlink($temp);
        throw new RuntimeException('Cannot write upload metadata');
    }
    @chmod($path, 0640);
}

/**
 * Прочитать метаданные загрузки.
 *
 * @return array{upload_id:string,user_id:int,sha256:string,size:int,name:string,mime:string,created_at:int}
 */
function upload_meta_read(string $uploadId): array
{
    if (!is_valid_upload_id($uploadId)) {
        throw new ApiError('upload_not_found', 'Upload not found', 404);
    }
    $path = file_meta_path($uploadId);
    if (!is_file($path)) {
        throw new ApiError('upload_not_found', 'Upload not found', 404);
    }
    $raw = @file_get_contents($path);
    if ($raw === false) {
        throw new RuntimeException('Cannot read upload metadata');
    }

    try {
        $meta = json_decode($raw, true, 16, JSON_THROW_ON_ERROR);
    } catch (JsonException) {
        throw new RuntimeException('Corrupted upload metadata');
    }
    if (
        !is_array($meta)
        || ($meta['upload_id'] ?? null) !== $uploadId
        || !is_int($meta['user_id'] ?? null)
        || !is_valid_sha256($meta['sha256'] ?? null)
        || !is_int($meta['size'] ?? null)
        || $meta['size'] < 0
    ) {
        throw new RuntimeException('Corrupted upload metadata');
    }

    /** @var array{upload_id:string,user_id:int,sha256:string,size:int,name:string,mime:string,created_at:int} $meta */
    // Commit-запрос: если он не завершится успешным upload_delete(), загрузку
    // удалит shutdown-обработчик (см. upload_abort_guard_*).
    upload_abort_guard_arm($uploadId);
    return $meta;
}

/** Проверить, что загрузка принадлежит пользователю. */
function upload_require_owner(array $meta, int $userId): void
{
    if ((int) $meta['user_id'] !== $userId) {
        // Чужую загрузку не трогаем: аварийная уборка не должна её удалить.
        upload_abort_guard_keep((string) ($meta['upload_id'] ?? ''));
        // Не подтверждаем существование чужой загрузки.
        throw new ApiError('upload_not_found', 'Upload not found', 404);
    }
}

/**
 * Удалить .part и .json загрузки (best effort).
 *
 * Receipt результата commit НЕ удаляется: он нужен для повторного запроса
 * того же upload_id и убирается только уборкой tmp по TTL.
 */
function upload_delete(string $uploadId): void
{
    if (!is_valid_upload_id($uploadId)) {
        return;
    }
    upload_abort_guard_keep($uploadId);
    @unlink(file_part_path($uploadId));
    @unlink(file_meta_path($uploadId));
}

/**
 * Файл результата commit (<upload_id>.result.json).
 *
 * Нужен для идемпотентности: если клиент потерял ответ commit (обрыв сети,
 * таймаут), повторный запрос с тем же upload_id получает прежний результат,
 * а не 404 и не повторную загрузку.
 */
function file_receipt_path(string $uploadId): string
{
    return files_tmp_root() . '/' . $uploadId . '.result.json';
}

/**
 * Записать результат commit атомарно.
 *
 * true — receipt надёжно лежит на диске. false — записать не удалось; вызывающий
 * (files_commit) обязан НЕ удалять метаданные/часть загрузки, чтобы повторный
 * commit с тем же upload_id дошёл до дедупликации по sha256 и вернул тот же
 * код/ревизию, а не 404.
 */
function upload_receipt_write(string $uploadId, array $result): bool
{
    if (!is_valid_upload_id($uploadId)) {
        return false;
    }
    $path = file_receipt_path($uploadId);
    $json = json_encode($result, JSON_UNESCAPED_UNICODE | JSON_THROW_ON_ERROR);
    $temp = $path . '.tmp';
    if (@file_put_contents($temp, $json) === false || !@rename($temp, $path)) {
        @unlink($temp);
        error_log('[taskas] cannot write commit receipt: ' . $path);
        return false;
    }
    @chmod($path, 0640);
    return true;
}

/**
 * Прочитать сохранённый результат commit.
 *
 * @return array{code:string,rev:int,dedup:bool,user_id:int}|null
 */
function upload_receipt_read(string $uploadId): ?array
{
    if (!is_valid_upload_id($uploadId)) {
        return null;
    }
    $path = file_receipt_path($uploadId);
    if (!is_file($path)) {
        return null;
    }
    $raw = @file_get_contents($path);
    if ($raw === false) {
        return null;
    }
    try {
        $data = json_decode($raw, true, 8, JSON_THROW_ON_ERROR);
    } catch (JsonException) {
        return null;
    }
    if (
        !is_array($data)
        || !is_valid_short_code($data['code'] ?? null)
        || !is_int($data['rev'] ?? null)
        || !is_bool($data['dedup'] ?? null)
        || !is_int($data['user_id'] ?? null)
    ) {
        return null;
    }
    /** @var array{code:string,rev:int,dedup:bool,user_id:int} $data */
    return $data;
}

/**
 * Аварийная уборка незавершённых загрузок.
 *
 * Commit читает метаданные (upload_meta_read), после чего может упасть на
 * квоте, БД, install_blob и т.п. Чтобы .part/.json не висели в tmp до TTL и не
 * обходили UPLOAD_TMP_MAX_BYTES, чтение метаданных «заряжает» уборку: если
 * запрос завершится без успешного upload_delete(), файлы будут удалены в
 * shutdown-обработчике. Chunk-запросы и upload_delete() снимают пометку
 * (upload_abort_guard_keep), поэтому обычные загрузки и повторы не страдают.
 *
 * @var array<string,bool>|null
 */
$GLOBALS['taskas_upload_abort_guard'] = [];
$GLOBALS['taskas_upload_abort_guard_registered'] = false;

/** Пометить загрузку как «удалить при аварийном завершении запроса». */
function upload_abort_guard_arm(string $uploadId): void
{
    if (!is_valid_upload_id($uploadId)) {
        return;
    }
    if (($GLOBALS['taskas_upload_abort_guard_registered'] ?? false) !== true) {
        $GLOBALS['taskas_upload_abort_guard_registered'] = true;
        register_shutdown_function('upload_abort_guard_shutdown');
    }
    $GLOBALS['taskas_upload_abort_guard'][$uploadId] = true;
}

/** Снять пометку: загрузка продолжает жить (chunk) или уже удалена (commit). */
function upload_abort_guard_keep(string $uploadId): void
{
    if (isset($GLOBALS['taskas_upload_abort_guard'][$uploadId])) {
        unset($GLOBALS['taskas_upload_abort_guard'][$uploadId]);
    }
}

/** Shutdown-обработчик: удаляет загрузки, не подтверждённые upload_delete(). */
function upload_abort_guard_shutdown(): void
{
    $armed = $GLOBALS['taskas_upload_abort_guard'] ?? [];
    if (!is_array($armed) || $armed === []) {
        return;
    }
    foreach (array_keys($armed) as $uploadId) {
        $uploadId = (string) $uploadId;
        if (!is_valid_upload_id($uploadId)) {
            continue;
        }
        try {
            @unlink(file_part_path($uploadId));
            @unlink(file_meta_path($uploadId));
        } catch (Throwable $e) {
            // Ошибка уборки не должна ронять уже завершившийся запрос.
            error_log('[taskas] upload abort cleanup failed: ' . $e->getMessage());
        }
    }
    $GLOBALS['taskas_upload_abort_guard'] = [];
}

/**
 * Дописать чанк по offset. Возвращает новый размер .part.
 * offset обязан совпадать с текущим размером (последовательная запись).
 */
function append_chunk(string $uploadId, int $offset, string $data): int
{
    $meta = upload_meta_read($uploadId);
    // Chunk-запрос не должен приводить к удалению загрузки при ошибке:
    // клиент может повторить чанк (offset/size) после исправления.
    upload_abort_guard_keep($uploadId);
    $part = file_part_path($uploadId);
    if (!is_file($part)) {
        throw new ApiError('upload_not_found', 'Upload not found', 404);
    }
    if ($data === '') {
        throw new ApiError('bad_request', 'Empty chunk');
    }

    $handle = @fopen($part, 'c+b');
    if ($handle === false) {
        throw new RuntimeException('Cannot open upload file');
    }

    try {
        if (!flock($handle, LOCK_EX)) {
            throw new RuntimeException('Cannot lock upload file');
        }

        $stat = fstat($handle);
        $current = $stat === false ? -1 : (int) $stat['size'];
        if ($current < 0) {
            throw new RuntimeException('Cannot stat upload file');
        }
        if ($offset !== $current) {
            throw new ApiError(
                'offset_mismatch',
                sprintf('Expected offset %d, got %d', $current, $offset),
                409
            );
        }

        $incoming = strlen($data);
        $declared = (int) $meta['size'];
        if ($current + $incoming > $declared) {
            throw new ApiError('size_mismatch', 'Chunk exceeds declared file size', 409);
        }

        // Общий бюджет tmp: сумма всех .part + входящий чанк. Проверка идёт до
        // записи, поэтому при превышении чанк не попадёт на диск (507).
        check_upload_tmp_capacity($incoming);

        if (fseek($handle, 0, SEEK_END) !== 0) {
            throw new RuntimeException('Cannot seek upload file');
        }
        $written = fwrite($handle, $data);
        if ($written === false || $written !== $incoming) {
            // Не оставляем «хвост» от неполной записи.
            ftruncate($handle, $current);
            throw new RuntimeException('Short write to upload file');
        }
        fflush($handle);
        return $current + $written;
    } finally {
        flock($handle, LOCK_UN);
        fclose($handle);
    }
}

/** SHA-256 файла на диске. */
function file_sha256_of(string $path): string
{
    $hash = @hash_file('sha256', $path);
    if ($hash === false) {
        throw new RuntimeException('Cannot hash file');
    }
    return $hash;
}

/** Есть ли уже содержимое с таким sha256. */
function blob_exists(string $sha256): bool
{
    return is_valid_sha256($sha256) && is_file(file_blob_path($sha256));
}

/**
 * Перенести .part в хранилище как <sha256>.
 * Если такой blob уже есть — .part удаляется (дедупликация на диске).
 *
 * Fallback-копирование выполняется во временный файл с последующей сверкой
 * контрольной суммы и атомарным rename: обрыв посреди copy() не может оставить
 * в каталоге blob'ов неполный файл, который выдавался бы всем пользователям,
 * ссылающимся на этот sha256.
 */
function install_blob(string $partPath, string $sha256): void
{
    if (!is_valid_sha256($sha256)) {
        throw new InvalidArgumentException('Invalid sha256');
    }
    $blob = file_blob_path($sha256);

    if (is_file($blob)) {
        @unlink($partPath);
        return;
    }
    if (@rename($partPath, $blob)) {
        @chmod($blob, 0640);
        return;
    }

    // rename не удался (в т.ч. EXDEV — разные ФС): копируем во временный файл
    // рядом с назначением, проверяем хеш и только потом публикуем.
    $temp = $blob . '.installing-' . bin2hex(random_bytes(6));
    if (!@copy($partPath, $temp)) {
        @unlink($temp);
        @unlink($partPath);
        if (is_file($blob)) {
            return; // параллельная загрузка того же содержимого уже завершилась
        }
        throw new RuntimeException('Cannot move uploaded file into storage');
    }

    $hash = @hash_file('sha256', $temp);
    if ($hash === false || !hash_equals($sha256, $hash)) {
        @unlink($temp);
        @unlink($partPath);
        throw new RuntimeException('Uploaded content does not match its sha256 after copy');
    }
    if (!@rename($temp, $blob)) {
        @unlink($temp);
        if (!is_file($blob)) {
            @unlink($partPath);
            throw new RuntimeException('Cannot publish uploaded file into storage');
        }
    }
    @chmod($blob, 0640);
    @unlink($partPath);
}

/** Суммарный размер неудалённых файлов пользователя (по БД). */
function quota_used(PDO $pdo, int $userId): int
{
    $stmt = $pdo->prepare('SELECT COALESCE(SUM(size), 0) FROM files WHERE user_id = ? AND deleted = 0');
    $stmt->execute([$userId]);
    return (int) $stmt->fetchColumn();
}

/** Проверить квоту пользователя перед приёмом ещё $addBytes байт. */
function check_quota(PDO $pdo, int $userId, int $addBytes): void
{
    if ($addBytes <= 0) {
        return;
    }
    $quota = (int) cfg('USER_QUOTA', 1024 * 1024 * 1024);
    if ($quota <= 0) {
        return; // 0/отрицательное — без ограничения
    }
    $used = quota_used($pdo, $userId);
    if ($used + $addBytes > $quota) {
        throw new ApiError('quota_exceeded', 'Storage quota exceeded', 413);
    }
}

/** Сгенерировать свободный file_id (32 hex-символа). */
function new_file_id(PDO $pdo, int $userId): string
{
    $stmt = $pdo->prepare('SELECT 1 FROM files WHERE user_id = ? AND id = ? LIMIT 1');
    for ($attempt = 0; $attempt < 5; $attempt++) {
        $id = bin2hex(random_bytes(16));
        $stmt->execute([$userId, $id]);
        if ($stmt->fetchColumn() === false) {
            return $id;
        }
    }
    throw new RuntimeException('Cannot generate file id');
}

/** Удалить старые незавершённые загрузки и результаты commit (старше $ttlSeconds). */
function cleanup_stale_uploads(int $ttlSeconds = 86_400): void
{
    $tmp = files_tmp_root();
    $deadline = time() - $ttlSeconds;

    // Receipt'ы результатов commit (<id>.result.json) — убираются первыми:
    // они переживают .part/.json и нужны только до следующего прогона уборки.
    $receipts = glob($tmp . '/*.result.json') ?: [];
    foreach ($receipts as $receiptPath) {
        $mtime = @filemtime($receiptPath);
        if ($mtime === false || $mtime > $deadline) {
            continue;
        }
        $uploadId = basename($receiptPath, '.result.json');
        if (is_valid_upload_id($uploadId)) {
            @unlink($receiptPath);
        }
    }

    $metas = glob($tmp . '/*.json') ?: [];
    foreach ($metas as $metaPath) {
        $mtime = @filemtime($metaPath);
        if ($mtime === false || $mtime > $deadline) {
            continue;
        }
        $uploadId = basename($metaPath, '.json');
        if (is_valid_upload_id($uploadId)) {
            upload_delete($uploadId);
        }
    }
    // .part без метаданных.
    $parts = glob($tmp . '/*.part') ?: [];
    foreach ($parts as $partPath) {
        $mtime = @filemtime($partPath);
        if ($mtime !== false && $mtime <= $deadline) {
            @unlink($partPath);
        }
    }
    // Карантин blob'ов (.gc-*), оставшийся после падения процесса между
    // переименованием и unlink: такие файлы уже никому не принадлежат.
    $leftovers = glob($tmp . '/.gc-*') ?: [];
    foreach ($leftovers as $gcPath) {
        $mtime = @filemtime($gcPath);
        if ($mtime !== false && $mtime <= $deadline) {
            @unlink($gcPath);
        }
    }
    // Прерванные install_blob-копии в каталоге blob'ов.
    $installing = glob(files_root() . '/*.installing-*') ?: [];
    foreach ($installing as $tempPath) {
        $mtime = @filemtime($tempPath);
        if ($mtime !== false && $mtime <= $deadline) {
            @unlink($tempPath);
        }
    }
}

/** Маркер последней уборки (внутри tmp, чтобы не попадать в каталог blob'ов). */
function upload_cleanup_marker_path(): string
{
    return files_tmp_root() . '/.cleanup.stamp';
}

/**
 * Уборка брошенных загрузок «раз в $intervalSeconds», без случайности.
 *
 * Здесь достаточно дешёвая защита: stat маркера + glob по tmp.
 */
function cleanup_stale_uploads_throttled(int $intervalSeconds = 60, int $ttlSeconds = 86_400): void
{
    $marker = upload_cleanup_marker_path();
    $mtime = @filemtime($marker);
    if ($mtime !== false && $mtime > time() - $intervalSeconds) {
        return;
    }
    // Трогаем маркер до работы: параллельные запросы не будут дублировать уборку.
    if (@touch($marker) === false) {
        // Не смогли поставить маркер (права/диск) — лучше убрать, чем пропустить.
        error_log('[taskas] cannot touch cleanup marker: ' . $marker);
    }
    cleanup_stale_uploads($ttlSeconds);
}

/** Суммарный объём незавершённых загрузок (.part) в байтах. */
function upload_tmp_bytes(): int
{
    $total = 0;
    $parts = glob(files_tmp_root() . '/*.part') ?: [];
    foreach ($parts as $partPath) {
        $size = @filesize($partPath);
        if ($size !== false) {
            $total += max(0, (int) $size);
        }
    }
    return $total;
}

/**
 * Не дать незавершённым загрузкам занять весь диск.
 *
 * Квота пользователя считается только по строкам БД, поэтому .part до commit
 * ничем не ограничены. Здесь — общий (по всему серверу) потолок объёма tmp:
 * атакующий не может «вылить» диск обрывами загрузок, даже имея валидный аккаунт.
 *
 * $addBytes — сколько ещё байт будет записано (входящий чанк). Prepare лишь
 * открывает пустой .part, поэтому проверка нужна на каждом чанке: иначе много
 * параллельных сессий обходят лимит, пока сумма ещё не превышена.
 */
function check_upload_tmp_capacity(int $addBytes = 0): void
{
    $limit = (int) cfg('UPLOAD_TMP_MAX_BYTES', 2 * 1024 * 1024 * 1024);
    if ($limit <= 0) {
        return; // 0/отрицательное — без ограничения
    }
    $incoming = max(0, $addBytes);
    $current = upload_tmp_bytes();
    if ($current + $incoming > $limit) {
        error_log(sprintf(
            '[taskas] upload tmp capacity exceeded (limit %d, current %d, incoming %d)',
            $limit,
            $current,
            $incoming
        ));
        throw new ApiError('storage_busy', 'Upload storage is temporarily full', 507);
    }
}

/**
 * Есть ли ЖИВАЯ ссылка на blob в files (любого пользователя).
 *
 * Ссылкой считается только строка с deleted = 0: мягко удалённая запись —
 * это надгробие для sync, содержимое ей больше не нужно. Иначе GC никогда бы
 * не срабатывал: после мягкого удаления строка остаётся и продолжает
 * «держать» свой же sha256.
 *
 * Плата за это: восстановить удалённый файл (deleted=0 через sync) без
 * повторной загрузки нельзя — сервер ответит конфликтом missing_blob.
 * Восстановления файлов в UI нет, поэтому это осознанный выбор.
 */
function blob_is_referenced(PDO $pdo, string $sha256): bool
{
    if (!is_valid_sha256($sha256)) {
        return false;
    }
    $stmt = $pdo->prepare('SELECT 1 FROM files WHERE sha256 = ? AND deleted = 0 LIMIT 1');
    $stmt->execute([$sha256]);
    return $stmt->fetchColumn() !== false;
}

/**
 * Удалить blob, если на него больше не ссылается ни одна запись files (любого пользователя).
 *
 * Безопасность при гонках: проверка и изъятие файла выполняются
 * в одной транзакции, причём строки с этим sha256 берутся через
 * SELECT ... FOR UPDATE — это ставит next-key/gap-блокировку на индекс
 * idx_files_sha256, поэтому параллельная вставка ссылки на тот же sha256
 * не сможет «проскочить» между проверкой и переименованием.
 *
 * Сам файл не удаляется под транзакцией: он переименовывается в карантин
 * (<tmp>/.gc-<sha>-<rand>) и удаляется уже после commit. Если commit не удался,
 * файл возвращается на место — данные не теряются.
 *
 * Вызывать ТОЛЬКО вне транзакции: внутри уже открытой транзакции GC
 * пропускается (с записью в error_log), чтобы не ломать её границы.
 */
function gc_blob_if_unreferenced(PDO $pdo, string $sha256): void
{
    if (!is_valid_sha256($sha256)) {
        return;
    }
    $blob = file_blob_path($sha256);
    if (!is_file($blob)) {
        return;
    }
    if ($pdo->inTransaction()) {
        // Внутри чужой транзакции не трогаем файл: карантин после commit невозможен.
        error_log('[taskas] gc_blob_if_unreferenced() skipped: called inside a transaction');
        return;
    }

    $quarantine = null;
    $started = false;
    try {
        $pdo->beginTransaction();
        $started = true;

        // Живые ссылки (deleted = 0) держат blob; надгробия — нет.
        // FOR UPDATE ставит next-key/gap-блокировку по idx_files_sha256:
        // параллельная вставка живой ссылки на тот же sha256 не проскочит.
        $stmt = $pdo->prepare('SELECT 1 FROM files WHERE sha256 = ? AND deleted = 0 LIMIT 1 FOR UPDATE');
        $stmt->execute([$sha256]);
        if ($stmt->fetchColumn() !== false) {
            $pdo->commit();
            return; // ещё есть живые ссылки — blob нужен
        }

        // Ссылок нет: изымаем файл из каталога blob'ов, фиксируем и только потом удаляем.
        $candidate = files_tmp_root() . '/.gc-' . $sha256 . '-' . bin2hex(random_bytes(6));
        if (@rename($blob, $candidate)) {
            $quarantine = $candidate;
        }
        $pdo->commit();
    } catch (Throwable $e) {
        if ($started && $pdo->inTransaction()) {
            $pdo->rollBack();
        }
        if ($quarantine !== null && !is_file($blob)) {
            // Транзакция не зафиксирована — возвращаем файл на место.
            @rename($quarantine, $blob);
            $quarantine = null;
        }
        error_log('[taskas] gc_blob_if_unreferenced failed: ' . $e->getMessage());
        return;
    }

    if ($quarantine !== null) {
        if (!@unlink($quarantine)) {
            error_log('[taskas] cannot unlink quarantined blob: ' . $quarantine);
        }
    }
}

/**
 * Полный обход хранилища: удалить все blob'ы, на которые нет ЖИВЫХ ссылок в files.
 * Для cron/CLI (tools/maintenance.php). Возвращает [удалено, пропущено, ошибок, байт].
 *
 * `kept` — blob'ы, которые ещё используются (это НОРМА, а не ошибка);
 * `failed` — те, что нужно было удалить, но файл остался (реальная проблема).
 *
 * Обход круговой: курсор (последнее обработанное имя) хранится в tmp-маркере,
 * поэтому за $limit проверяются следующие по алфавиту записи, а не всегда одни
 * и те же первые. Иначе при заполненном начале каталога живыми blob'ами хвост
 * не проверялся бы никогда, и сироты копились бессрочно.
 *
 * @return array{deleted:int,kept:int,failed:int,bytes:int,scanned:int}
 */
function gc_orphan_blobs(PDO $pdo, int $limit = 5_000): array
{
    $root = files_root();
    $deleted = 0;
    $kept = 0;
    $failed = 0;
    $bytes = 0;
    $scanned = 0;

    $entries = @scandir($root);
    if ($entries === false) {
        error_log('[taskas] gc_orphan_blobs: cannot scan ' . $root);
        return ['deleted' => 0, 'kept' => 0, 'failed' => 1, 'bytes' => 0, 'scanned' => 0];
    }

    // Только blob'ы (64 hex), в стабильном порядке.
    $blobs = [];
    foreach ($entries as $name) {
        if (is_valid_sha256($name) && is_file($root . '/' . $name)) {
            $blobs[] = $name;
        }
    }
    sort($blobs, SORT_STRING);
    $total = count($blobs);
    if ($total === 0) {
        return ['deleted' => 0, 'kept' => 0, 'failed' => 0, 'bytes' => 0, 'scanned' => 0];
    }

    $cursorPath = files_tmp_root() . '/.gc.cursor';
    $cursor = @file_get_contents($cursorPath);
    $start = 0;
    if (is_string($cursor) && $cursor !== '') {
        $index = array_search($cursor, $blobs, true);
        if ($index !== false) {
            $start = ($index + 1) % $total;
        }
    }

    $budget = max(1, min($limit, $total));
    for ($step = 0; $step < $budget; $step++) {
        $name = $blobs[($start + $step) % $total];
        $scanned++;
        $path = $root . '/' . $name;
        // Сначала дешёвая проверка: если blob ещё используется — это не ошибка,
        // просто пропускаем.
        if (blob_is_referenced($pdo, $name)) {
            $kept++;
            continue;
        }
        $size = @filesize($path);
        gc_blob_if_unreferenced($pdo, $name);
        if (!is_file($path)) {
            $deleted++;
            $bytes += $size === false ? 0 : (int) $size;
        } else {
            $failed++;
        }
    }

    $last = $blobs[($start + $budget - 1) % $total];
    if (@file_put_contents($cursorPath, $last) === false) {
        error_log('[taskas] cannot write gc cursor: ' . $cursorPath);
    }

    return ['deleted' => $deleted, 'kept' => $kept, 'failed' => $failed, 'bytes' => $bytes, 'scanned' => $scanned];
}
