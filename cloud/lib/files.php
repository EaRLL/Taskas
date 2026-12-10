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

/** Корень хранилища; создаётся при необходимости. */
function files_root(): string
{
    static $root = null;
    if ($root !== null) {
        return $root;
    }

    $dir = (string) cfg('FILES_DIR', dirname(__DIR__) . '/files');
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
    $root = $real;
    return $root;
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
 * Сгенерировать свободный 4-значный код среди ЖИВЫХ файлов пользователя.
 *
 * Занятость проверяется только по строкам `deleted = 0`: после мягкого
 * удаления код освобождается и может быть выдан повторно.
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
    $stmt = $pdo->prepare('SELECT 1 FROM files WHERE user_id = ? AND short_code = ? AND deleted = 0 LIMIT 1');

    for ($i = 0; $i < $randomAttempts; $i++) {
        $code = sprintf('%04d', random_int(0, 9999));
        $stmt->execute([$userId, $code]);
        if ($stmt->fetchColumn() === false) {
            return $code;
        }
    }

    for ($n = 0; $n <= 9999; $n++) {
        $code = sprintf('%04d', $n);
        $stmt->execute([$userId, $code]);
        if ($stmt->fetchColumn() === false) {
            return $code;
        }
    }

    throw new ApiError('codes_exhausted', 'All 4-digit file codes are in use', 507);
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
            return (string) $again['short_code'];
        }
        throw new ApiError('file_not_found', 'File not found', 404);
    }

    return $code;
}

/**
 * Физически удалить файлы, не использовавшиеся более N дней (ретеншен).
 *
 * Политика — «по последнему использованию»: срок считается от `updated_at`,
 * который продлевается при повторной загрузке того же содержимого (дедуп в
 * files_prepare / files_commit), чтобы повторно загруженный файл не «сгорал»
 * от даты первой загрузки. `created_at` остаётся фактическим временем первой
 * загрузки и для ретеншена не используется. Удаляются и живые строки, и уже
 * мягко удалённые (надгробия). Ревизию НЕ двигаем и tombstone НЕ пишем
 * осознанно: клиенты не синхронизируют `files` через sync —
 * desktop игнорирует секцию `files` в ответе и отправляет пустой массив
 * (`ServerSync.cpp`: «files на клиенте пока не синхронизируются — секцию
 * игнорируем»), Android 2.x работает только через `files_*` API. Для клиента
 * исчезнувший файл выглядит как обычный 404 на `files_get`, что и ожидаемо.
 *
 * Содержимое освобождается через `gc_blob_if_unreferenced()` уже после commit:
 * blob удаляется только если не осталось ЖИВЫХ ссылок (дедупликация между
 * пользователями учитывается). 4-значные коды после удаления строк свободны
 * автоматически — уникальность проверяется среди `deleted = 0`.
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
    // Политика «по последнему использованию»: срок считается от `updated_at`,
    // который продлевается при повторной загрузке/дедупе (см. files_prepare/commit).
    $cutoff = gmdate('Y-m-d H:i:s', time() - $days * 86_400);
    $result['cutoff'] = $cutoff;

    $sel = $pdo->prepare(
        'SELECT user_id, id, sha256, size, deleted, rev, updated_at FROM files WHERE updated_at < ? '
        . 'ORDER BY updated_at ASC, user_id ASC, id ASC LIMIT ?'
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
        // Уникальные sha256 набора: сколько строк всего и сколько из них ЖИВЫЕ.
        // Dry-run должен считать blob'ы ровно так же, как реальный GC —
        // «останется ли хоть одна ЖИВАЯ ссылка», а не «останется ли хоть одна строка».
        $bySha = [];
        foreach ($rows as $row) {
            $sha = (string) $row['sha256'];
            if (!isset($bySha[$sha])) {
                $bySha[$sha] = ['rows' => 0, 'live_rows' => 0, 'size' => (int) $row['size']];
            }
            $bySha[$sha]['rows']++;
            if ((int) $row['deleted'] === 0) {
                $bySha[$sha]['live_rows']++;
            }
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
        return $result; // rows остаётся 0: ничего не удаляли
    }

    // Удаление — по пользователям, в транзакции: сначала user_rev (порядок
    // user_rev → files), затем условный DELETE с перепроверкой deleted/updated_at/rev.
    // Строку, которую sync восстановил (deleted 1→0), дедуп/повторная загрузка
    // продлила updated_at или сменила rev, не трогаем (rowCount = 0).
    $byUser = [];
    foreach ($rows as $row) {
        $byUser[(int) $row['user_id']][] = $row;
    }
    $deletedRows = 0;
    foreach ($byUser as $uid => $userRows) {
        $userShas = [];
        $deletedRows += db_tx(static function (PDO $pdo) use ($uid, $userRows, &$userShas): int {
            rev_lock_next($pdo, $uid);
            $del = $pdo->prepare(
                'DELETE FROM files WHERE user_id = ? AND id = ? AND deleted = ? AND updated_at = ? AND rev = ?'
            );
            $deleted = 0;
            foreach ($userRows as $row) {
                $del->execute([
                    $uid,
                    (string) $row['id'],
                    (int) $row['deleted'],
                    (string) $row['updated_at'],
                    (int) $row['rev'],
                ]);
                if ($del->rowCount() !== 1) {
                    continue; // строку изменили (restore/дедуп) — не удаляем
                }
                $deleted++;
                $sha = (string) $row['sha256'];
                if (is_valid_sha256($sha)) {
                    $userShas[$sha] = true;
                }
            }
            return $deleted;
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
    $result['rows'] = $deletedRows;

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

/** Безопасное имя файла (без путей и управляющих символов). */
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
    if ($name === '' || $name === '.' || $name === '..') {
        return 'file';
    }
    if (function_exists('mb_substr')) {
        $name = mb_substr($name, 0, 200, 'UTF-8');
    } else {
        $name = substr($name, 0, 200);
    }
    return $name;
}

/** Нормализовать MIME-тип (или отдать application/octet-stream). */
function sanitize_mime(string $mime): string
{
    $mime = strtolower(trim($mime));
    $token = '[a-z0-9][a-z0-9!#$&^_.+-]{0,63}';
    if (preg_match('~\A' . $token . '/' . $token . '\z~', $mime) !== 1) {
        return 'application/octet-stream';
    }
    return $mime;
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

/** Удалить .part и .json загрузки (best effort). */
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
    if (!@rename($partPath, $blob)) {
        // Гонка с параллельной загрузкой того же содержимого: файл уже появился.
        if (is_file($blob)) {
            @unlink($partPath);
            return;
        }
        if (!@copy($partPath, $blob)) {
            @unlink($partPath);
            throw new RuntimeException('Cannot move uploaded file into storage');
        }
        @unlink($partPath);
    }
    @chmod($blob, 0640);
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

/** Удалить старые незавершённые загрузки (старше $ttlSeconds). */
function cleanup_stale_uploads(int $ttlSeconds = 86_400): void
{
    $tmp = files_tmp_root();
    $deadline = time() - $ttlSeconds;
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
 * @return array{deleted:int,kept:int,failed:int,bytes:int}
 */
function gc_orphan_blobs(PDO $pdo, int $limit = 5_000): array
{
    $root = files_root();
    $deleted = 0;
    $kept = 0;
    $failed = 0;
    $bytes = 0;
    $checked = 0;

    $entries = @scandir($root);
    if ($entries === false) {
        error_log('[taskas] gc_orphan_blobs: cannot scan ' . $root);
        return ['deleted' => 0, 'kept' => 0, 'failed' => 1, 'bytes' => 0];
    }

    foreach ($entries as $name) {
        if ($checked >= $limit) {
            break;
        }
        if ($name === '.' || $name === '..' || $name === 'tmp') {
            continue;
        }
        if (!is_valid_sha256($name)) {
            continue; // .gitkeep и прочий мусор не трогаем
        }
        $checked++;
        $path = $root . '/' . $name;
        if (!is_file($path)) {
            continue;
        }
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

    return ['deleted' => $deleted, 'kept' => $kept, 'failed' => $failed, 'bytes' => $bytes];
}
