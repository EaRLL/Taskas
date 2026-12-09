<?php

declare(strict_types=1);

/**
 * GET /api/files_get.php?code=0427 — выдача содержимого файла.
 *
 * Единственный параметр — короткий код `code` (4 цифры, ведущие нули значимы).
 * 32-hex `id` (file_id) выведен из API: `?id=…` → `400 bad_request`
 * (решение владельца «32hex не нужен нигде»). Код уникален только внутри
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
 * Совпадает ли If-None-Match с ETag (SRV-15).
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

    return $ascii;
}

/**
 * Заголовки с именем файла: Content-Disposition (RFC 6266/5987) + X-File-Name.
 *
 * X-File-Name отдаётся в percent-encoded UTF-8 (rawurlencode) — не-ASCII
 * в значении заголовка невалиден по RFC 7230, поэтому клиент обязан
 * сделать urldecode/percent-decode.
 */
function file_name_headers(string $name, string $fileId): void
{
    if ($name === '') {
        $name = 'file';
    }
    $ascii = filename_ascii_fallback($name, $fileId);
    $encoded = rawurlencode($name);
    header('Content-Disposition: attachment; filename="' . $ascii . '"; filename*=UTF-8\'\'' . $encoded);
    header('X-File-Name: ' . $encoded);
}

try {
    $user = require_auth();
    $userId = (int) $user['id'];

    $code = $_GET['code'] ?? null;
    // 32-hex file_id выведен из публичного API (решение владельца: «32hex не нужен нигде»).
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

    $etag = '"' . $sha . '"';
    $name = (string) $row['name'];
    $mime = sanitize_mime((string) $row['mime']);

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
        // SRV-15: множественные диапазоны не поддерживаются. По RFC 7233 сервер
        // вправе проигнорировать Range и ответить 200 с полным телом
        // (раньше отдавали 416, что формально неверно).
        $rangeHeader = '';
    }
    // N-09: для файла размера 0 любой Range неудовлетворим (RFC 7233):
    // раньше «bytes=-N» давало 206 с Content-Range «bytes 0--1/0».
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
            // N-08: blob мог исчезнуть между проверкой и открытием (delete/GC).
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
