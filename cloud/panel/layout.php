<?php

declare(strict_types=1);

/**
 * panel/layout.php — сессия, авторизация, CSRF, антибрутфорс и HTML-каркас панели.
 * Подключается всеми страницами /panel/. Прямой HTTP-запрос к самому файлу — 404.
 */

require_once dirname(__DIR__) . '/lib/db.php';
require_once dirname(__DIR__) . '/lib/rev.php';
require_once dirname(__DIR__) . '/lib/files.php';
require_once dirname(__DIR__) . '/lib/auth.php';

if (PHP_SAPI !== 'cli'
    && isset($_SERVER['SCRIPT_FILENAME'])
    && basename((string) $_SERVER['SCRIPT_FILENAME']) === basename(__FILE__)) {
    http_response_code(404);
    header('Content-Type: text/plain; charset=utf-8');
    echo 'Not found';
    exit;
}

const PANEL_SESSION_NAME = 'taskas_panel';
const PANEL_IDLE_TIMEOUT = 1_800;      // 30 минут бездействия
const PANEL_ABSOLUTE_TIMEOUT = 43_200; // 12 часов — абсолютный срок жизни сессии
const PANEL_MAX_FAILURES = 5;          // попыток до блокировки
const PANEL_LOCK_SECONDS = 900;        // блокировка 15 минут
const PANEL_FAIL_WINDOW = 900;         // окно подсчёта попыток

/** HTTPS ли текущий запрос (с учётом reverse proxy). */
function panel_is_https(): bool
{
    $https = (string) ($_SERVER['HTTPS'] ?? '');
    if ($https !== '' && strcasecmp($https, 'off') !== 0) {
        return true;
    }
    return strcasecmp((string) ($_SERVER['HTTP_X_FORWARDED_PROTO'] ?? ''), 'https') === 0;
}

/** Старт сессии панели (один раз на запрос). */
function panel_session_start(): void
{
    if (session_status() === PHP_SESSION_ACTIVE) {
        return;
    }
    session_name(PANEL_SESSION_NAME);
    @ini_set('session.use_strict_mode', '1');
    @ini_set('session.gc_maxlifetime', (string) (PANEL_IDLE_TIMEOUT + 600));
    session_set_cookie_params([
        'lifetime' => 0,
        'path' => '/panel/',
        'domain' => '',
        'secure' => panel_is_https(),
        'httponly' => true,
        'samesite' => 'Lax',
    ]);
    session_start();
}

/**
 * Текущий вошедший пользователь (или null).
 *
 * Каждый запрос сверяется с БД, чтобы сессия не сохраняла устаревшие права:
 *   * пользователь удалён → сессия уничтожается;
 *   * is_admin берётся из users (снятие прав действует сразу);
 *   * смена/сброс пароля меняет pass_hash → отпечаток в сессии перестаёт
 *     совпадать, и все старые сессии становятся недействительными;
 *   * помимо idle-timeout есть абсолютный срок PANEL_ABSOLUTE_TIMEOUT.
 */
function panel_user(): ?array
{
    panel_session_start();
    if (!isset($_SESSION['uid'], $_SESSION['login'])) {
        return null;
    }

    $last = (int) ($_SESSION['last'] ?? 0);
    if ($last <= 0 || time() - $last > PANEL_IDLE_TIMEOUT) {
        panel_logout_session();
        return null;
    }

    $started = (int) ($_SESSION['started'] ?? 0);
    if ($started <= 0) {
        // Сессия старого формата: абсолютный срок отсчитываем с этой проверки.
        $started = time();
        $_SESSION['started'] = $started;
    }
    if (time() - $started > PANEL_ABSOLUTE_TIMEOUT) {
        panel_logout_session();
        return null;
    }

    $uid = (int) $_SESSION['uid'];
    $sessionFp = (string) ($_SESSION['pass_fp'] ?? '');

    try {
        $pdo = db();
        $stmt = $pdo->prepare('SELECT login, pass_hash, is_admin FROM users WHERE id = ? LIMIT 1');
        $stmt->execute([$uid]);
        $row = $stmt->fetch();
    } catch (Throwable $e) {
        // Не можем подтвердить актуальность — считаем сессию недействительной.
        error_log('[taskas] panel session recheck failed: ' . $e->getMessage());
        panel_logout_session();
        return null;
    }

    if ($row === false || $sessionFp === '') {
        panel_logout_session();
        return null;
    }
    if (!hash_equals(hash('sha256', (string) $row['pass_hash']), $sessionFp)) {
        panel_logout_session();
        return null;
    }

    $_SESSION['login'] = (string) $row['login'];
    $_SESSION['is_admin'] = ((int) $row['is_admin'] === 1);
    $_SESSION['last'] = time();

    return [
        'id' => $uid,
        'login' => (string) $row['login'],
        'is_admin' => ((int) $row['is_admin'] === 1),
    ];
}

/** Требовать вход; иначе — на страницу входа. */
function panel_require_login(): array
{
    $user = panel_user();
    if ($user === null) {
        header('Location: login.php', true, 303);
        exit;
    }
    return $user;
}

/** Требовать роль администратора (обычному пользователю — 403). */
function panel_require_admin(): array
{
    $user = panel_require_login();
    if (!$user['is_admin']) {
        http_response_code(403);
        panel_head('Нет доступа', $user);
        echo '<h1>Нет доступа</h1><div class="card"><p>Эта страница доступна только администратору.</p>'
            . '<p><a href="index.php">← Вернуться в кабинет</a></p></div>';
        panel_foot();
        exit;
    }
    return $user;
}

/** Войти: создать новую сессию для пользователя. */
function panel_login_session(array $user): void
{
    panel_session_start();
    session_regenerate_id(true);

    // Данные берём из БД (а не из переданного массива), чтобы в сессии был
    // актуальный отпечаток pass_hash и текущая роль.
    $login = (string) $user['login'];
    $isAdmin = (bool) $user['is_admin'];
    $passFp = '';
    try {
        $pdo = db();
        $stmt = $pdo->prepare('SELECT login, pass_hash, is_admin FROM users WHERE id = ? LIMIT 1');
        $stmt->execute([(int) $user['id']]);
        $row = $stmt->fetch();
        if ($row !== false) {
            $login = (string) $row['login'];
            $isAdmin = ((int) $row['is_admin'] === 1);
            $passFp = hash('sha256', (string) $row['pass_hash']);
        }
    } catch (Throwable $e) {
        // Пустой отпечаток сделает сессию недействительной при следующей
        // проверке — это безопаснее, чем пустить с неподтверждённым паролем.
        error_log('[taskas] panel login session lookup failed: ' . $e->getMessage());
    }

    $_SESSION = [
        'uid' => (int) $user['id'],
        'login' => $login,
        'is_admin' => $isAdmin,
        'pass_fp' => $passFp,
        'started' => time(),
        'last' => time(),
        'csrf' => bin2hex(random_bytes(32)),
    ];
}

/** Выйти: уничтожить сессию и cookie. */
function panel_logout_session(): void
{
    panel_session_start();
    $_SESSION = [];
    if (ini_get('session.use_cookies')) {
        $p = session_get_cookie_params();
        setcookie(session_name(), '', [
            'expires' => time() - 42000,
            'path' => $p['path'],
            'domain' => $p['domain'],
            'secure' => $p['secure'],
            'httponly' => $p['httponly'],
            'samesite' => $p['samesite'] ?: 'Lax',
        ]);
    }
    session_destroy();
}

/** CSRF-токен текущей сессии. */
function panel_csrf_token(): string
{
    panel_session_start();
    if (!isset($_SESSION['csrf']) || !is_string($_SESSION['csrf']) || $_SESSION['csrf'] === '') {
        $_SESSION['csrf'] = bin2hex(random_bytes(32));
    }
    return (string) $_SESSION['csrf'];
}

/** Проверить CSRF из POST; при ошибке — 403 и остановка. */
function panel_verify_csrf(): void
{
    $token = $_POST['csrf'] ?? null;
    $expected = $_SESSION['csrf'] ?? '';
    if (!is_string($token) || !is_string($expected) || $expected === '' || !hash_equals($expected, $token)) {
        http_response_code(403);
        header('Content-Type: text/html; charset=utf-8');
        echo '<!doctype html><meta charset="utf-8"><p>403: истекла или неверна защитная метка формы. '
            . '<a href="index.php">Вернуться</a></p>';
        exit;
    }
}

/** Flash-сообщение (одно на следующий запрос). */
function panel_flash_set(string $message, string $type = 'ok'): void
{
    panel_session_start();
    $_SESSION['flash'] = ['message' => $message, 'type' => $type === 'error' ? 'error' : 'ok'];
}

/** @return array{message:string,type:string}|null */
function panel_flash_take(): ?array
{
    $flash = $_SESSION['flash'] ?? null;
    unset($_SESSION['flash']);
    if (!is_array($flash) || !is_string($flash['message'] ?? null)) {
        return null;
    }
    return ['message' => $flash['message'], 'type' => ($flash['type'] ?? 'ok') === 'error' ? 'error' : 'ok'];
}

/** Редирект с завершением запроса. */
function panel_redirect(string $path): never
{
    header('Location: ' . $path, true, 303);
    exit;
}

/** HTML-экранирование. */
function h(mixed $value): string
{
    return htmlspecialchars((string) $value, ENT_QUOTES | ENT_SUBSTITUTE, 'UTF-8');
}

/** Человекочитаемый размер. */
function panel_bytes(int $bytes): string
{
    if ($bytes < 1024) {
        return $bytes . ' Б';
    }
    $units = ['КиБ', 'МиБ', 'ГиБ', 'ТиБ'];
    $value = $bytes / 1024;
    $i = 0;
    while ($value >= 1024 && $i < count($units) - 1) {
        $value /= 1024;
        $i++;
    }
    return number_format($value, $value >= 100 ? 0 : 1, '.', ' ') . ' ' . $units[$i];
}

// ---------------------------------------------------------------- антибрутфорс

/** Ключ для таблицы попыток (логин не храним в открытом виде). */
function panel_throttle_key(string $login): string
{
    return hash('sha256', 'taskas_panel|' . strtolower(trim($login)));
}

function panel_client_ip(): string
{
    $ip = (string) ($_SERVER['REMOTE_ADDR'] ?? '');
    return strlen($ip) > 45 ? substr($ip, 0, 45) : $ip;
}

/** Заблокирован ли вход для пары (логин, IP). */
function panel_throttle_locked(PDO $pdo, string $login): bool
{
    try {
        $stmt = $pdo->prepare(
            'SELECT locked_until FROM auth_throttle WHERE login_hash = ? AND ip = ? LIMIT 1'
        );
        $stmt->execute([panel_throttle_key($login), panel_client_ip()]);
        $until = $stmt->fetchColumn();
        if ($until === false || $until === null) {
            return false;
        }
        return strtotime((string) $until . ' UTC') > time();
    } catch (Throwable $e) {
        error_log('[taskas] panel throttle read failed: ' . $e->getMessage());
        return false; // не блокируем вход из-за сбоя счётчика
    }
}

/** Учесть неудачную попытку; при достижении лимита — блокировка. */
function panel_throttle_fail(PDO $pdo, string $login): void
{
    $key = panel_throttle_key($login);
    $ip = panel_client_ip();
    try {
        db_tx(static function (PDO $pdo) use ($key, $ip): void {
            $sel = $pdo->prepare(
                'SELECT failures, updated_at FROM auth_throttle WHERE login_hash = ? AND ip = ? FOR UPDATE'
            );
            $sel->execute([$key, $ip]);
            $row = $sel->fetch();
            $now = time();
            $failures = 1;
            if ($row !== false) {
                $age = $now - (int) strtotime((string) $row['updated_at'] . ' UTC');
                $failures = ($age > PANEL_FAIL_WINDOW ? 0 : (int) $row['failures']) + 1;
            }
            $lockedUntil = $failures >= PANEL_MAX_FAILURES
                ? gmdate('Y-m-d H:i:s', $now + PANEL_LOCK_SECONDS)
                : null;
            $pdo->prepare(
                'INSERT INTO auth_throttle (login_hash, ip, failures, locked_until, updated_at) '
                . 'VALUES (?, ?, ?, ?, UTC_TIMESTAMP()) '
                . 'ON DUPLICATE KEY UPDATE failures = VALUES(failures), '
                . 'locked_until = VALUES(locked_until), updated_at = VALUES(updated_at)'
            )->execute([$key, $ip, $failures, $lockedUntil]);
        });
    } catch (Throwable $e) {
        error_log('[taskas] panel throttle write failed: ' . $e->getMessage());
    }
}

/** Успешный вход — счётчик попыток сбрасываем. */
function panel_throttle_reset(PDO $pdo, string $login): void
{
    try {
        $pdo->prepare('DELETE FROM auth_throttle WHERE login_hash = ? AND ip = ?')
            ->execute([panel_throttle_key($login), panel_client_ip()]);
    } catch (Throwable $e) {
        error_log('[taskas] panel throttle reset failed: ' . $e->getMessage());
    }
}

// ---------------------------------------------------------------- HTML-каркас

/** Открыть страницу панели. */
function panel_head(string $title, ?array $user = null, bool $withNav = true): void
{
    $flash = panel_flash_take();
    header('Content-Type: text/html; charset=utf-8');
    header('X-Content-Type-Options: nosniff');
    header('X-Frame-Options: DENY');
    header('Referrer-Policy: same-origin');
    header('Cache-Control: no-store');
    ?>
<!doctype html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title><?= h($title) ?> — Taskas</title>
<style>
    :root { color-scheme: light; }
    * { box-sizing: border-box; }
    body { margin: 0; font: 15px/1.5 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; color: #1f2430; background: #f5f6f8; }
    header.top { background: #232936; color: #e8ecf3; }
    header.top .inner { max-width: 1100px; margin: 0 auto; padding: 10px 16px; display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
    header.top a, header.top button.link { color: #cdd6e4; text-decoration: none; padding: 6px 10px; border-radius: 6px; background: none; border: 0; font: inherit; cursor: pointer; }
    header.top a:hover, header.top a.active, header.top button.link:hover { background: #394154; color: #fff; }
    header.top .brand { font-weight: 600; color: #fff; margin-right: 6px; }
    header.top .spacer { flex: 1; }
    header.top .who { color: #9aa7bd; font-size: 13px; }
    header.top form { margin: 0; }
    main { max-width: 1100px; margin: 0 auto; padding: 18px 16px 48px; }
    h1 { font-size: 21px; margin: 0 0 16px; }
    h2 { font-size: 16px; margin: 22px 0 10px; }
    .card { background: #fff; border: 1px solid #e2e5ea; border-radius: 10px; padding: 16px; margin-bottom: 18px; }
    table { width: 100%; border-collapse: collapse; background: #fff; }
    th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid #e8eaee; vertical-align: middle; }
    th { font-weight: 600; background: #f0f2f5; white-space: nowrap; }
    td.num, th.num { text-align: right; white-space: nowrap; }
    tr:last-child td { border-bottom: none; }
    label { display: block; margin: 0 0 4px; font-weight: 600; font-size: 14px; }
    input[type=text], input[type=password] { padding: 8px 10px; border: 1px solid #c8cdd6; border-radius: 8px; font: inherit; width: 100%; max-width: 320px; }
    button, .button { padding: 8px 13px; border: 1px solid #2e6bd6; border-radius: 8px; background: #2e6bd6; color: #fff; font: inherit; cursor: pointer; }
    button.secondary { background: #fff; color: #b3261e; border-color: #d8a6a2; }
    button.ghost { background: #fff; color: #2e6bd6; }
    button:hover { filter: brightness(1.05); }
    .row { display: flex; gap: 12px; flex-wrap: wrap; align-items: flex-end; }
    .row > div { min-width: 150px; }
    .flash { padding: 11px 14px; border-radius: 9px; margin-bottom: 16px; }
    .flash.ok { background: #e6f4ea; border: 1px solid #b7dfc2; }
    .flash.error { background: #fdecea; border: 1px solid #f5c6c2; }
    .muted { color: #6b7280; }
    .small { font-size: 12.5px; }
    .badge { display: inline-block; padding: 1px 8px; border-radius: 999px; background: #e8eefb; color: #2e4f9b; font-size: 12px; }
    .actions { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
    .actions form { display: flex; gap: 6px; align-items: center; margin: 0; flex-wrap: wrap; }
    .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 12px; }
    .stat { background: #fff; border: 1px solid #e2e5ea; border-radius: 10px; padding: 12px 14px; }
    .stat .label { color: #6b7280; font-size: 12px; text-transform: uppercase; letter-spacing: .03em; }
    .stat .value { font-size: 22px; font-weight: 600; margin-top: 4px; }
    .login { max-width: 380px; margin: 8vh auto 0; }
    .login h1 { text-align: center; }
    .error-text { color: #b3261e; margin: 8px 0 0; }
    .bar { height: 8px; background: #e8eaee; border-radius: 999px; overflow: hidden; margin-top: 6px; }
    .bar > span { display: block; height: 100%; background: #2e6bd6; }
    @media (max-width: 640px) {
        header.top .inner { padding: 8px 12px; gap: 4px; }
        main { padding: 14px 12px 40px; }
        table, thead, tbody, tr, td, th { font-size: 14px; }
        td, th { padding: 7px 8px; }
        .table-scroll { overflow-x: auto; }
        input[type=text], input[type=password] { max-width: 100%; }
    }
</style>
</head>
<body>
<?php if ($withNav && $user !== null): ?>
<header class="top"><div class="inner">
    <span class="brand">Taskas</span>
    <a href="index.php">Кабинет</a>
    <?php if ($user['is_admin']): ?><a href="users.php">Пользователи</a><?php endif; ?>
    <a href="password.php">Пароль</a>
    <span class="spacer"></span>
    <span class="who"><?= h($user['login']) ?><?= $user['is_admin'] ? ' · администратор' : '' ?></span>
    <form method="post" action="logout.php">
        <input type="hidden" name="csrf" value="<?= h(panel_csrf_token()) ?>">
        <button type="submit" class="link">Выйти</button>
    </form>
</div></header>
<?php endif; ?>
<main>
<?php if ($flash !== null): ?>
    <div class="flash <?= h($flash['type']) ?>"><?= h($flash['message']) ?></div>
<?php endif; ?>
<?php
}

/** Закрыть страницу панели. */
function panel_foot(): void
{
    ?>
</main>
</body>
</html>
<?php
}
