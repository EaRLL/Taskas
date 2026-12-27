<?php

declare(strict_types=1);

/**
 * POST /api/files_chunk.php — приём чанка.
 *
 * Вариант multipart/form-data: поля upload_id, offset, файл chunk (или data).
 * Вариант raw body: ?upload_id=...&offset=... (или заголовки X-Upload-Id,
 * X-Upload-Offset), тело — байты чанка.
 *
 * Ответ: {"ok":true,"received":<байт в чанке>,"offset":<новый размер>,"total":<новый размер>}
 */

require_once dirname(__DIR__) . '/lib/json.php';
require_once dirname(__DIR__) . '/lib/auth.php';
require_once dirname(__DIR__) . '/lib/files.php';

json_endpoint('POST', static function (): void {
    $user = require_auth();
    $userId = (int) $user['id'];

    $uploadId = $_POST['upload_id'] ?? $_GET['upload_id'] ?? ($_SERVER['HTTP_X_UPLOAD_ID'] ?? '');
    if (!is_string($uploadId) || !is_valid_upload_id($uploadId)) {
        throw new ApiError('upload_not_found', 'Upload not found', 404);
    }

    $offsetRaw = $_POST['offset'] ?? $_GET['offset'] ?? ($_SERVER['HTTP_X_UPLOAD_OFFSET'] ?? null);
    if (is_string($offsetRaw) && preg_match('/\A\d{1,18}\z/', $offsetRaw) === 1) {
        $offsetRaw = (int) $offsetRaw;
    }
    if (!is_int($offsetRaw) || $offsetRaw < 0) {
        throw new ApiError('bad_request', 'Field "offset" must be a non-negative integer');
    }
    $offset = $offsetRaw;

    $meta = upload_meta_read($uploadId);
    upload_require_owner($meta, $userId);
    // Ошибки чанка (payload/offset и т.п.) не должны удалять загрузку:
    // снимаем аварийную пометку, поставленную upload_meta_read().
    upload_abort_guard_keep($uploadId);

    // Данные чанка: сначала multipart-файл, иначе raw body.
    $maxChunk = FILE_CHUNK_SIZE * 2;
    $data = null;
    if ($_FILES !== []) {
        $file = null;
        foreach (['chunk', 'data', 'file'] as $field) {
            if (isset($_FILES[$field]) && is_array($_FILES[$field])) {
                $file = $_FILES[$field];
                break;
            }
        }
        if ($file === null) {
            $first = reset($_FILES);
            $file = is_array($first) ? $first : null;
        }
        if ($file === null || !isset($file['tmp_name']) || !is_string($file['tmp_name'])) {
            throw new ApiError('bad_request', 'Chunk file is missing');
        }
        $error = (int) ($file['error'] ?? UPLOAD_ERR_NO_FILE);
        if ($error === UPLOAD_ERR_INI_SIZE || $error === UPLOAD_ERR_FORM_SIZE) {
            throw new ApiError('payload_too_large', 'Chunk is too large', 413);
        }
        if ($error !== UPLOAD_ERR_OK) {
            throw new ApiError('bad_request', 'Chunk upload failed');
        }
        if (!is_uploaded_file($file['tmp_name'])) {
            throw new ApiError('bad_request', 'Chunk upload failed');
        }
        // Размер проверяется до чтения файла в память.
        $declared = (int) ($file['size'] ?? 0);
        if ($declared > $maxChunk) {
            throw new ApiError('payload_too_large', 'Chunk is too large', 413);
        }
        $raw = file_get_contents($file['tmp_name']);
        if ($raw === false) {
            throw new ApiError('bad_request', 'Cannot read chunk');
        }
        $data = $raw;
    } else {
        // Raw body читается потоково с остановкой на лимите: Content-Length
        // задаётся клиентом и может быть занижен или отсутствовать.
        $declaredLength = (int) ($_SERVER['CONTENT_LENGTH'] ?? 0);
        if ($declaredLength > $maxChunk) {
            throw new ApiError('payload_too_large', 'Chunk is too large', 413);
        }
        $data = read_raw_body($maxChunk);
        if ($data === '') {
            throw new ApiError('bad_request', 'Empty chunk');
        }
    }

    if (strlen($data) > $maxChunk) {
        throw new ApiError('payload_too_large', 'Chunk is too large', 413);
    }

    $total = append_chunk($uploadId, $offset, $data);

    json_ok([
        'received' => strlen($data),
        'offset' => $total,
        'total' => $total,
    ]);
});
