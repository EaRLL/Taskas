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
 * GET не меняет пользовательские данные (только служебное продление
 * last_used_at). Сессия панели — HttpOnly + SameSite=Lax, поэтому сторонний
 * сайт не сможет инициировать скачивание «от имени» пользователя с чтением
 * ответа.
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

// Снаружи допустим только ЧПУ {base}/panel/download/NNNN: правило веб-сервера
// (nginx try_files / mod_rewrite) переписывает его на этот скрипт. После
// переписывания SCRIPT_NAME указывает уже на download.php (и в nginx, и в
// Apache), поэтому факт ЧПУ определяем по фактическому пути запроса
// (REQUEST_URI), а не по SCRIPT_NAME. Прямой запрос к download.php?code=…
// отклоняем: у панели один публичный адрес и один источник кода — путь.
$requestPath = parse_url((string) ($_SERVER['REQUEST_URI'] ?? ''), PHP_URL_PATH);
if (!is_string($requestPath)) {
    $requestPath = '';
}
$requestPath = rawurldecode($requestPath);
$downloadPrefix = panel_base_path() . '/panel/download/';
$shortCode = strncmp($requestPath, $downloadPrefix, strlen($downloadPrefix)) === 0
    ? substr($requestPath, strlen($downloadPrefix))
    : '';
if (preg_match('/\A[0-9]{4}\z/', $shortCode) !== 1) {
    http_response_code(404);
    header('Content-Type: text/plain; charset=utf-8');
    echo 'Not found';
    exit;
}

// Нет сессии — отправляем на вход (UX); чужой/несуществующий код — 404.
if (panel_user() === null) {
    header('Location: ' . panel_url('login.php'), true, 302);
    exit;
}
$user = panel_require_login();

$code = $shortCode;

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
// Имя нормализуется при выдаче так же, как в API: sanitize_file_name гарантирует
// отсутствие путей, управляющих символов и ведущих точек (в БД с этого момента
// хранятся только нормализованные имена, но старое значение не должно привести
// к опасному заголовку).
$name = sanitize_file_name((string) $row['name']);
// Типы, исполняемые браузером, не отдаём с того же origin.
$mime = serveable_mime((string) $row['mime']);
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

// Скачивание из панели — использование файла: продлеваем last_used_at для
// ретеншена (updated_at/rev не меняются).
file_touch_last_used($pdo, (int) $user['id'], $fileId);

$handle = @fopen($blob, 'rb');
if ($handle === false) {
    error_log('[taskas] panel download: cannot open blob for file ' . $fileId);
    panel_download_404($user);
}

// Имя файла: единая сборка заголовков с API (ASCII-fallback + точное UTF-8).
file_name_headers($name, $fileId);

while (ob_get_level() > 0) {
    ob_end_clean();
}

http_response_code(200);
header('Content-Type: ' . $mime);
header('Content-Length: ' . $size);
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
