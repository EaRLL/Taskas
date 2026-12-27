<?php

declare(strict_types=1);

/**
 * POST /api/files_delete.php
 * Тело: {"code":"0427"}      (32-hex file_id не принимается: {"id":"…"} → 400)
 * Ответ: {"ok":true}
 *
 * Мягкое удаление (deleted = 1) с новой ревизией — надгробие доедет
 * до остальных устройств через sync. Содержимое с диска не удаляется сразу:
 * blob может использоваться другими записями (дедупликация по sha256),
 * GC решает это после commit.
 *
 * Идемпотентность по коду: повторное удаление того же кода возвращает 200,
 * пока строка-надгробие жива (она хранит код). Код не переиспользуется даже
 * после физического prune надгробия (file_code_history), поэтому старый код
 * никогда не удалит другой файл: после prune он даёт 404.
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

    // 32-hex file_id не поддерживается в публичном API.
    if (array_key_exists('id', $body)) {
        throw new ApiError('bad_request', 'Parameter "id" is not supported; use "code" (4 digits)');
    }
    $code = $body['code'] ?? null;
    if (!is_valid_short_code($code)) {
        throw new ApiError('bad_request', 'Field "code" must be 4 digits');
    }
    $code = (string) $code;

    $pdo = db();

    // Сначала живая строка с этим кодом (уникален среди deleted = 0), иначе —
    // надгробие с тем же кодом: так повторный delete остаётся идемпотентным.
    $stmt = $pdo->prepare(
        'SELECT id, deleted, sha256 FROM files WHERE user_id = ? AND short_code = ? '
        . 'ORDER BY deleted ASC, updated_at DESC LIMIT 1'
    );
    $stmt->execute([$userId, $code]);
    $row = $stmt->fetch();
    if ($row === false) {
        throw new ApiError('file_not_found', 'File not found', 404);
    }
    if ((int) $row['deleted'] === 1) {
        json_ok(); // уже удалён ранее — идемпотентно, ревизия не тратится
    }

    $fileId = (string) $row['id'];
    $sha256 = (string) $row['sha256'];

    // Внутри транзакции перечитываем строку FOR UPDATE и обновляем её
    // с условием deleted = 0 — два параллельных delete не спишут две ревизии.
    db_tx(static function (PDO $pdo) use ($userId, $fileId): void {
        $sel = $pdo->prepare('SELECT deleted FROM files WHERE user_id = ? AND id = ? FOR UPDATE');
        $sel->execute([$userId, $fileId]);
        $state = $sel->fetchColumn();
        if ($state === false || (int) $state === 1) {
            return; // уже удалено параллельным запросом или ретеншеном
        }
        $rev = next_rev($pdo, $userId);
        $pdo->prepare(
            'UPDATE files SET deleted = 1, updated_at = ?, rev = ? '
            . 'WHERE user_id = ? AND id = ? AND deleted = 0'
        )->execute([utc_now(), $rev, $userId, $fileId]);
    });

    // Содержимое больше не нужно, если на этот sha256 не осталось живых
    // ссылок (дедупликация между пользователями учитывается внутри GC).
    // Вызывается строго после commit, вне транзакции.
    gc_blob_if_unreferenced($pdo, $sha256);

    json_ok();
});
