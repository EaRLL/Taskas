<?php

declare(strict_types=1);

/**
 * /panel/download/NNNN — скачивание СВОЕГО файла из панели (ЧПУ-адрес).
 *
 * Публичный адрес — только `/panel/download/<4 цифры>`: nginx переписывает его
 * на этот скрипт с параметром `code`. Прямое обращение к
 * `/panel/download.php?code=…` снаружи заблокировано (404) — см. проверку ниже.
 *
 * Отличается от API files_get.php:
 *   * авторизация — сессия панели (cookie), а не HTTP Basic;
 *   * работает только с файлами текущего пользователя (чужие неотличимы от
 *     несуществующих — 404), удалённые (deleted = 1) не отдаются;
 *   * отдаёт файл потоком, без раскрытия путей и внутренних идентификаторов.
 *
 * CSRF для GET не нужен: запрос ничего не меняет. Сессия панели — HttpOnly +
 * SameSite=Lax, поэтому сторонний сайт не сможет инициировать скачивание
 * «от имени» пользователя с чтением ответа.
 */

require_once __DIR__ . '/layout.php';

/** 404 в стиле панели (без деталей). */
function panel_download_404(array $user): never
{
    http_response_code(404);
    panel_head('Файл не найден', $user);
    echo '<h1>Файл не найден</h1><div class="card">'
        . '<p>Файл с таким кодом не найден или недоступен.</p>'
        . '<p><a href="index.php">← Вернуться в кабинет</a></p></div>';
    panel_foot();
    exit;
}

// Снаружи допустим только ЧПУ /panel/download/NNNN (nginx подставляет code).
// Прямой запрос к download.php?code=… отклоняем: у панели один публичный адрес.
$requestUri = (string) ($_SERVER['REQUEST_URI'] ?? '');
if (str_contains($requestUri, 'download.php')) {
    http_response_code(404);
    header('Content-Type: text/plain; charset=utf-8');
    echo 'Not found';
    exit;
}

// Нет сессии — отправляем на вход (UX); чужой/несуществующий код — 404.
if (panel_user() === null) {
    header('Location: /panel/login.php', true, 302);
    exit;
}
$user = panel_require_login();

$code = $_GET['code'] ?? null;
if (!is_valid_short_code($code)) {
    panel_download_404($user);
}
$code = (string) $code;

try {
    $pdo = db();
} catch (Throwable $e) {
    error_log('[taskas] panel download db error: ' . $e->getMessage());
    http_response_code(503);
    panel_head('Недоступно', $user);
    echo '<h1>Недоступно</h1><div class="card"><p>Хранилище временно недоступно.</p></div>';
    panel_foot();
    exit;
}

// Только живые файлы текущего пользователя: чужой код = несуществующий.
$row = file_row_by_code($pdo, $user['id'], $code, true);
if ($row === null) {
    panel_download_404($user);
}

$fileId = (string) $row['id'];
$sha = (string) $row['sha256'];
$size = (int) $row['size'];
$name = (string) $row['name'];
$mime = sanitize_mime((string) $row['mime']);
$blob = file_blob_path($sha);

if ($size < 0 || !is_file($blob)) {
    error_log('[taskas] panel download: blob missing for file ' . $fileId);
    panel_download_404($user);
}
$blobSize = @filesize($blob);
if ($blobSize === false || (int) $blobSize !== $size) {
    error_log('[taskas] panel download: size mismatch for file ' . $fileId);
    panel_download_404($user);
}

$handle = @fopen($blob, 'rb');
if ($handle === false) {
    error_log('[taskas] panel download: cannot open blob for file ' . $fileId);
    panel_download_404($user);
}

// Имя файла: ASCII-fallback + точное UTF-8 (RFC 5987), как в API.
$safeName = $name !== '' ? $name : 'file';
$ascii = preg_replace('/[^\x20-\x7E]/', '_', $safeName) ?? '';
$ascii = str_replace(['"', '\\'], '_', $ascii);
if ($ascii === '' || trim($ascii, '_') === '') {
    $ascii = 'file';
}
$encoded = rawurlencode($safeName);

while (ob_get_level() > 0) {
    ob_end_clean();
}

http_response_code(200);
header('Content-Type: ' . $mime);
header('Content-Length: ' . $size);
header('Content-Disposition: attachment; filename="' . $ascii . '"; filename*=UTF-8\'\'' . $encoded);
header('X-Content-Type-Options: nosniff');
header('Cache-Control: private, no-store');
header('Referrer-Policy: same-origin');

set_time_limit(0);
$remaining = $size;
while ($remaining > 0 && !feof($handle)) {
    $buffer = fread($handle, min(65_536, $remaining));
    if ($buffer === false || $buffer === '') {
        break;
    }
    echo $buffer;
    $remaining -= strlen($buffer);
}
fclose($handle);
