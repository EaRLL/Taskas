<?php

declare(strict_types=1);

/**
 * GET /api/files_get.php?code=0427 — выдача содержимого файла.
 *
 * Единственный параметр — короткий код `code` (4 цифры, ведущие нули значимы).
 * 32-hex `id` (file_id) не поддерживается: `?id=…` → `400 bad_request`.
 * Код уникален только внутри
 * пользователя, поэтому чужой/несуществующий код одинаково даёт 404.
 *
 * Требует Basic-авторизацию и проверяет принадлежность файла пользователю.
 * Поддерживает Range (один диапазон), ETag/If-None-Match, HEAD.
 * Это единственный эндпоинт, который отвечает не JSON (ошибки — JSON).
 */

require_once dirname(__DIR__) . '/lib/json.php';
require_once dirname(__DIR__) . '/lib/db.php';
require_once dirname(__DIR__) . '/lib/auth.php';
require_once dirname(__DIR__) . '/lib/files.php';

ini_set('display_errors', '0');
error_reporting(E_ALL);
// Не даём PHP добавлять charset к Content-Type отдаваемого файла.
ini_set('default_charset', '');

$method = (string) ($_SERVER['REQUEST_METHOD'] ?? '');
if ($method !== 'GET' && $method !== 'HEAD') {
    header('Allow: GET, HEAD');
    json_error('method_not_allowed', 'Method not allowed', 405);
}

/**
 * Совпадает ли If-None-Match с ETag.
 *
 * RFC 7232 разрешает список значений через запятую и "*"; сравнение —
 * тег за тегом, а не подстрокой (иначе '"abc"' ложно совпал бы с '"xabc"').
 */
function if_none_match_hits(string $header, string $etag): bool
{
    $trimmed = trim($header);
    if ($trimmed === '*') {
        return true;
    }
    foreach (explode(',', $trimmed) as $candidate) {
        $value = trim($candidate);
        if ($value === '') {
            continue;
        }
        // Для GET/HEAD допустимо слабое сравнение: W/"x" эквивалентен "x".
        if (strncasecmp($value, 'W/', 2) === 0) {
            $value = trim(substr($value, 2));
        }
        if (strcmp($value, $etag) === 0) {
            return true;
        }
    }
    return false;
}

/**
 * Заголовки с именем файла строятся в lib/files.php (file_name_headers):
 * одна реализация для API и панели, чтобы выдача не расходилась по путям.
 */

try {
    $user = require_auth();
    $userId = (int) $user['id'];

    $code = $_GET['code'] ?? null;
    // 32-hex file_id не поддерживается в публичном API.
    // Явно отклоняем, чтобы клиент не думал, что старый путь «просто сломался».
    if (array_key_exists('id', $_GET)) {
        throw new ApiError('bad_request', 'Parameter "id" is not supported; use "code" (4 digits)');
    }
    if (!is_string($code) || $code === '') {
        throw new ApiError('bad_request', 'Parameter "code" is required (4 digits)');
    }
    if (!is_valid_short_code($code)) {
        throw new ApiError('bad_request', 'Parameter "code" must be 4 digits');
    }

    $pdo = db();
    $row = file_row_by_code($pdo, $userId, $code, true);
    if ($row === null) {
        // Чужой файл и несуществующий неразличимы.
        throw new ApiError('file_not_found', 'File not found', 404);
    }
    $id = (string) $row['id']; // внутренний PK: для fallback-имени и логов

    $sha = (string) $row['sha256'];
    $size = (int) $row['size'];

    // Необязательная привязка к ожидаемому содержимому: клиент, сохранивший
    // sha256 (ETag/X-File-Sha256), передаёт его здесь. Если под этим кодом
    // теперь другой файл — 404 вместо чужого содержимого.
    $expectSha = $_GET['sha'] ?? null;
    if ($expectSha !== null) {
        if (!is_string($expectSha) || !is_valid_sha256($expectSha)) {
            throw new ApiError('bad_request', 'Parameter "sha" must be 64 lowercase hex characters');
        }
        if (!hash_equals($expectSha, $sha)) {
            throw new ApiError('file_not_found', 'File not found', 404);
        }
    }

    $blob = file_blob_path($sha);
    if (!is_file($blob)) {
        error_log('[taskas] blob missing for file ' . $id . ' sha=' . $sha);
        throw new ApiError('file_missing', 'File content is not available', 404);
    }
    $blobSize = @filesize($blob);
    if ($blobSize === false || (int) $blobSize !== $size) {
        error_log('[taskas] blob size mismatch for file ' . $id . ' sha=' . $sha);
        throw new ApiError('file_missing', 'File content is not available', 404);
    }

    // Успешная выдача — это использование файла: продлеваем last_used_at для
    // ретеншена (updated_at/rev не трогаем, чтобы не создавать LWW-конфликтов).
    file_touch_last_used($pdo, $userId, $id);

    $etag = '"' . $sha . '"';
    $name = (string) $row['name'];
    // Отдаём только типы, безопасные для отображения с того же origin:
    // HTML/XHTML/SVG/XML приводятся к application/octet-stream.
    $mime = serveable_mime((string) $row['mime']);

    // Условный GET: содержимое неизменяемо (адресуется sha256).
    $ifNoneMatch = (string) ($_SERVER['HTTP_IF_NONE_MATCH'] ?? '');
    if ($ifNoneMatch !== '' && if_none_match_hits($ifNoneMatch, $etag)) {
        http_response_code(304);
        header('ETag: ' . $etag);
        header('Cache-Control: private, max-age=3600');
        // Имя нужно и на 304: тело не перекачивается, но клиент обязан знать,
        // под каким именем сохранять файл.
        file_name_headers($name, $id);
        exit;
    }

    // Range.
    $start = 0;
    $end = $size - 1;
    $partial = false;
    $rangeHeader = trim((string) ($_SERVER['HTTP_RANGE'] ?? ''));
    if ($rangeHeader !== '' && str_contains($rangeHeader, ',')) {
        // Множественные диапазоны не поддерживаются. По RFC 7233 сервер
        // вправе проигнорировать Range и ответить 200 с полным телом.
        $rangeHeader = '';
    }
    // Для файла размера 0 любой Range неудовлетворим (RFC 7233).
    if ($rangeHeader !== '' && $size === 0) {
        if (!headers_sent()) {
            header('Content-Range: bytes */0');
        }
        json_error('range_not_satisfiable', 'Requested range is not satisfiable', 416);
    }
    if ($rangeHeader !== '') {
        $valid = false;
        if (preg_match('/\Abytes=(\d*)-(\d*)\z/', $rangeHeader, $m) === 1) {
            if ($m[1] === '' && $m[2] === '') {
                $valid = false;
            } elseif ($m[1] === '') {
                $suffix = (int) $m[2];
                if ($suffix > 0) {
                    $start = max(0, $size - $suffix);
                    $end = $size - 1;
                    $valid = true;
                }
            } else {
                $start = (int) $m[1];
                $end = $m[2] === '' ? $size - 1 : (int) $m[2];
                if ($start <= $end && $start < $size) {
                    $end = min($end, $size - 1);
                    $valid = true;
                }
            }
        }
        if (!$valid) {
            if (!headers_sent()) {
                header('Content-Range: bytes */' . $size);
            }
            json_error('range_not_satisfiable', 'Requested range is not satisfiable', 416);
        }
        $partial = true;
    }

    $length = $end - $start + 1;
    if ($length < 0) {
        $length = 0;
    }

    // Открываем файл до отправки заголовков, чтобы ошибка осталась JSON-ответом.
    $handle = null;
    if ($method === 'GET') {
        $handle = @fopen($blob, 'rb');
        if ($handle === false) {
            // Blob мог исчезнуть между проверкой и открытием (delete/GC).
            // Контракт обещает 404 «нет содержимого», а не 500.
            error_log('[taskas] blob vanished before open: file ' . $id . ' sha=' . $sha);
            throw new ApiError('file_missing', 'File content is not available', 404);
        }
        if ($start > 0 && fseek($handle, $start) !== 0) {
            fclose($handle);
            error_log('[taskas] cannot seek blob: file ' . $id . ' sha=' . $sha);
            throw new ApiError('file_missing', 'File content is not available', 404);
        }
    }

    // Заголовки.
    http_response_code($partial ? 206 : 200);
    header('Content-Type: ' . $mime);
    header('Content-Length: ' . $length);
    // Имя файла: Content-Disposition (ascii-fallback + filename*) и X-File-Name.
    file_name_headers($name, $id);
    header('Accept-Ranges: bytes');
    header('ETag: ' . $etag);
    header('X-Content-Type-Options: nosniff');
    header('Cache-Control: private, max-age=3600');
    if ($partial) {
        header('Content-Range: bytes ' . $start . '-' . $end . '/' . $size);
    }

    if ($method === 'HEAD' || $handle === null) {
        exit;
    }

    while (ob_get_level() > 0) {
        ob_end_clean();
    }
    set_time_limit(0);

    try {
        $remaining = $length;
        while ($remaining > 0) {
            $buffer = fread($handle, min(65_536, $remaining));
            if ($buffer === false || $buffer === '') {
                break;
            }
            echo $buffer;
            $remaining -= strlen($buffer);
        }
    } finally {
        fclose($handle);
    }
    exit;
} catch (ApiError $e) {
    json_error($e->errorCode, $e->getMessage(), $e->httpStatus);
} catch (Throwable $e) {
    error_log(sprintf(
        '[taskas] %s: %s in %s:%d',
        $e::class,
        $e->getMessage(),
        $e->getFile(),
        $e->getLine()
    ));
    json_error('internal', 'Internal server error', 500);
}
