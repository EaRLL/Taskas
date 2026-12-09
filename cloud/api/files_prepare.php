<?php

declare(strict_types=1);

/**
 * POST /api/files_prepare.php
 * Тело: {"sha256":"...","size":123,"name":"...","mime":"..."}
 * Ответ (файл уже есть у пользователя): {"ok":true,"dedup":true,"code":"0427"}
 * (32-hex file_id в ответах больше нет — решение владельца «32hex не нужен нигде»)
 * Ответ (нужна загрузка):              {"ok":true,"dedup":false,"upload_id":"...",
 *                                        "chunk_size":4194304,"next_offset":0}
 *
 * При дедупликации возвращается и короткий код (short_code) существующего
 * живого файла. Код выдаётся на commit; у строк, созданных до миграции,
 * он назначается здесь (один раз, с новой ревизией).
 */

require_once dirname(__DIR__) . '/lib/json.php';
require_once dirname(__DIR__) . '/lib/db.php';
require_once dirname(__DIR__) . '/lib/auth.php';
require_once dirname(__DIR__) . '/lib/files.php';

json_endpoint('POST', static function (): void {
    $user = require_auth();
    $userId = (int) $user['id'];
    $body = read_json_body(4_096);

    $sha = $body['sha256'] ?? null;
    if (!is_valid_sha256($sha)) {
        throw new ApiError('bad_request', 'Field "sha256" must be 64 lowercase hex characters');
    }
    $sha = (string) $sha;

    $sizeRaw = $body['size'] ?? null;
    if (is_string($sizeRaw) && preg_match('/\A\d{1,18}\z/', $sizeRaw) === 1) {
        $sizeRaw = (int) $sizeRaw;
    }
    if (!is_int($sizeRaw) || $sizeRaw < 0) {
        throw new ApiError('bad_request', 'Field "size" must be a non-negative integer');
    }
    $size = $sizeRaw;

    $maxFileSize = (int) cfg('MAX_FILE_SIZE', 64 * 1024 * 1024);
    if ($maxFileSize > 0 && $size > $maxFileSize) {
        throw new ApiError('file_too_large', 'File is too large', 413);
    }

    if (!is_string($body['name'] ?? null)) {
        throw new ApiError('bad_request', 'Field "name" is required');
    }
    $name = sanitize_file_name($body['name']);
    $mime = sanitize_mime(is_string($body['mime'] ?? null) ? $body['mime'] : 'application/octet-stream');

    $pdo = db();

    // Дедупликация: такой файл уже есть у пользователя и лежит на диске.
    $stmt = $pdo->prepare(
        'SELECT id, short_code FROM files WHERE user_id = ? AND sha256 = ? AND size = ? AND deleted = 0 LIMIT 1'
    );
    $stmt->execute([$userId, $sha, $size]);
    $existing = $stmt->fetch();
    if ($existing !== false && blob_exists($sha)) {
        $existingId = (string) $existing['id'];
        $existingCode = is_string($existing['short_code'] ?? null) ? (string) $existing['short_code'] : null;
        // N-01: блокируем счётчик ДО назначения кода (short_code_ensure сам
        // берёт строку FOR UPDATE и не перезаписывает уже назначенный код).
        // Заодно продлеваем «последнее использование» — ретеншен считает срок
        // по updated_at, чтобы повторно загруженный файл не сгорал от первой загрузки.
        $code = db_tx(static function (PDO $pdo) use ($userId, $existingId, $existingCode): string {
            rev_lock_next($pdo, $userId);
            $code = short_code_ensure($pdo, $userId, $existingId, $existingCode);
            $pdo->prepare('UPDATE files SET updated_at = ? WHERE user_id = ? AND id = ?')
                ->execute([utc_now(), $userId, $existingId]);
            return $code;
        });
        json_ok(['dedup' => true, 'code' => $code]);
    }

    // Квота проверяется сразу, чтобы не принимать мегабайты впустую.
    check_quota($pdo, $userId, $size);

    // Уборка брошенных загрузок — детерминированно (не чаще раза в минуту),
    // затем проверка общего потолка объёма tmp (SRV-03).
    cleanup_stale_uploads_throttled();
    check_upload_tmp_capacity();

    // Создаём пустой .part и метаданные.
    for ($attempt = 0; $attempt < 5; $attempt++) {
        $uploadId = bin2hex(random_bytes(16));
        $part = file_part_path($uploadId);
        $handle = @fopen($part, 'x+b');
        if ($handle === false) {
            continue;
        }
        fclose($handle);
        @chmod($part, 0640);

        try {
            upload_meta_write([
                'upload_id' => $uploadId,
                'user_id' => $userId,
                'sha256' => $sha,
                'size' => $size,
                'name' => $name,
                'mime' => $mime,
                'created_at' => time(),
            ]);
        } catch (Throwable $e) {
            @unlink($part);
            throw $e;
        }

        json_ok([
            'dedup' => false,
            'upload_id' => $uploadId,
            'chunk_size' => FILE_CHUNK_SIZE,
            'next_offset' => 0,
        ]);
    }

    throw new RuntimeException('Cannot allocate upload id');
});
