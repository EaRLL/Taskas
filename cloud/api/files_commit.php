<?php

declare(strict_types=1);

/**
 * POST /api/files_commit.php
 * Тело: {"upload_id":"..."}
 * Ответ: {"ok":true,"code":"0427","rev":N,"dedup":bool}
 *
 * Проверяет размер и SHA-256, переносит содержимое в files/<sha256>,
 * вставляет/обновляет запись в files (новая ревизия) и выдаёт 4-значный
 * короткий код (short_code), уникальный среди живых файлов пользователя:
 *   - новая строка — код сразу генерируется через short_code_generate();
 *   - ветка дедупликации (тот же файл уже зафиксирован) — short_code_ensure()
 *     возвращает существующий код или назначает недостающий с новой ревизией.
 */

require_once dirname(__DIR__) . '/lib/json.php';
require_once dirname(__DIR__) . '/lib/db.php';
require_once dirname(__DIR__) . '/lib/auth.php';
require_once dirname(__DIR__) . '/lib/rev.php';
require_once dirname(__DIR__) . '/lib/files.php';

json_endpoint('POST', static function (): void {
    $user = require_auth();
    $userId = (int) $user['id'];
    $body = read_json_body(4_096);

    $uploadId = $body['upload_id'] ?? null;
    if (!is_valid_upload_id($uploadId)) {
        throw new ApiError('upload_not_found', 'Upload not found', 404);
    }
    $uploadId = (string) $uploadId;

    $receipt = upload_receipt_read($uploadId);
    if ($receipt !== null) {
        if ((int) $receipt['user_id'] !== $userId) {
            throw new ApiError('upload_not_found', 'Upload not found', 404);
        }
        json_ok([
            'code' => $receipt['code'],
            'rev' => $receipt['rev'],
            'dedup' => $receipt['dedup'],
        ]);
    }

    $meta = upload_meta_read($uploadId);
    upload_require_owner($meta, $userId);

    $part = file_part_path($uploadId);
    if (!is_file($part)) {
        throw new ApiError('upload_not_found', 'Upload not found', 404);
    }
    $actualSize = @filesize($part);
    if ($actualSize === false) {
        throw new RuntimeException('Cannot stat upload file');
    }
    if ((int) $actualSize !== (int) $meta['size']) {
        upload_delete($uploadId);
        throw new ApiError('size_mismatch', 'Uploaded size does not match declared size', 409);
    }

    $actualSha = file_sha256_of($part);
    if (!hash_equals((string) $meta['sha256'], $actualSha)) {
        upload_delete($uploadId);
        throw new ApiError('hash_mismatch', 'SHA-256 does not match uploaded content', 422);
    }

    $result = db_tx(static function (PDO $pdo) use ($userId, $meta, $part, $actualSha): array {
        // Сначала блокируем счётчик ревизий БЕЗ инкремента — это
        // сериализует пользователя (включая выдачу кодов), но ревизия не
        // «сгорает», если дальше окажется дедупликация.
        rev_lock_next($pdo, $userId);

        // Параллельная загрузка того же содержимого могла успеть раньше.
        $stmt = $pdo->prepare(
            'SELECT id, short_code, rev FROM files WHERE user_id = ? AND sha256 = ? AND size = ? AND deleted = 0 LIMIT 1'
        );
        $stmt->execute([$userId, $actualSha, (int) $meta['size']]);
        $existing = $stmt->fetch();
        if ($existing !== false) {
            $existingId = (string) $existing['id'];

            // Если blob успел исчезнуть (гонка с GC после удаления
            // последней живой ссылки), восстанавливаем его из нашего .part.
            if (!is_file(file_blob_path($actualSha)) && is_file($part)) {
                install_blob($part, $actualSha);
            }

            // Дедупликация: если у существующей строки код ещё не назначен —
            // назначаем его (short_code_ensure сам выделит ревизию при необходимости).
            $code = short_code_ensure(
                $pdo,
                $userId,
                $existingId,
                is_string($existing['short_code'] ?? null) ? (string) $existing['short_code'] : null
            );

            // «Последнее использование»: повторная загрузка продлевает жизнь файла
            // (ретеншен считает срок по last_used_at). updated_at и rev не трогаем:
            // это LWW-поле sync, его сдвиг без ревизии дал бы вечный server_newer.
            $pdo->prepare('UPDATE files SET last_used_at = ? WHERE user_id = ? AND id = ?')
                ->execute([utc_now(), $userId, $existingId]);

            // В ответе — фактическая ревизия строки, а не «выделенная» зря.
            $revStmt = $pdo->prepare('SELECT rev FROM files WHERE user_id = ? AND id = ?');
            $revStmt->execute([$userId, $existingId]);
            $actualRev = (int) $revStmt->fetchColumn();

            return ['code' => $code, 'rev' => $actualRev, 'dedup' => true];
        }

        check_quota($pdo, $userId, (int) $meta['size']);

        $rev = next_rev($pdo, $userId);
        $fileId = new_file_id($pdo, $userId);
        $code = short_code_generate($pdo, $userId);
        $now = utc_now();
        // Строка вставляется ДО install_blob(). Если параллельный GC
        // изымает blob, он ждёт на gap-блокировке idx_files_sha256; после нашего
        // commit GC увидит живую ссылку и blob не тронет, а install_blob()
        // к тому моменту уже переименует .part (или восстановит файл).
        $pdo->prepare(
            'INSERT INTO files (user_id, id, name, mime, size, sha256, short_code, created_at, updated_at, last_used_at, deleted, rev) '
            . 'VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)'
        )->execute([
            $userId,
            $fileId,
            (string) $meta['name'],
            (string) $meta['mime'],
            (int) $meta['size'],
            $actualSha,
            $code,
            substr($now, 0, 19),
            $now,
            $now,
            $rev,
        ]);
        install_blob($part, $actualSha);

        return ['code' => $code, 'rev' => $rev, 'dedup' => false];
    });

    // Результат фиксируется ДО удаления загрузки: повторный commit того же
    // upload_id после потерянного ответа возвращает его, а не 404.
    // Если receipt записать не удалось, .json НЕ удаляем; install_blob() к этому
    // моменту уже перенёс .part в blob, поэтому восстанавливаем .part из blob.
    // Повторный commit тогда пройдёт обычный путь транзакции, найдёт уже
    // зафиксированный файл по sha256+size (дедуп) и вернёт тот же код и ревизию,
    // а не 404 upload_not_found.
    $receiptOk = upload_receipt_write($uploadId, $result + ['user_id' => $userId]);
    if ($receiptOk) {
        upload_delete($uploadId);
    } else {
        $blob = file_blob_path($actualSha);
        if (!is_file($part) && is_file($blob)) {
            @copy($blob, $part);
            @chmod($part, 0640);
        }
        // Снять аварийную уборку: загрузка намеренно оставлена для повтора
        // (иначе shutdown-обработчик удалит восстановленный .part и .json).
        upload_abort_guard_keep($uploadId);
        error_log('[taskas] files_commit: receipt write failed; upload kept for idempotent retry: ' . $uploadId);
    }
    json_ok($result);
});
