<?php

declare(strict_types=1);

require_once __DIR__ . '/db.php';
require_once __DIR__ . '/json.php';
require_once __DIR__ . '/throttle.php';

/**
 * lib/auth.php — HTTP Basic авторизация пользователей.
 *
 * Пароль проверяется password_verify() против bcrypt-хеша users.pass_hash.
 * HTTPS обязателен (иначе Basic-пароль уходит открытым текстом).
 *
 * Проверка пароля дорогая (~50 мс bcrypt) и доступна анонимно, поэтому каждая
 * неудача учитывается в auth_throttle по scope «api»: и по логину (блокировка
 * перебора), и по IP (бюджет bcrypt-вычислений). Панель использует тот же
 * механизм со scope «panel».
 */

// Хеш-заглушка для выравнивания времени ответа при несуществующем логине
// (bcrypt-хеш строки "password", взят из документации PHP).
const AUTH_DUMMY_HASH = '$2y$10$92IXUNpkjO0rOQ5byMi.Ye4oKoEa3Ro9llC/.og/at2.uheWG/igi';

/** Значение заголовка Authorization. */
function auth_header(): string
{
    $header = (string) ($_SERVER['HTTP_AUTHORIZATION'] ?? '');
    if ($header === '' && function_exists('apache_request_headers')) {
        $headers = apache_request_headers();
        foreach ($headers as $name => $value) {
            if (strcasecmp((string) $name, 'Authorization') === 0) {
                $header = (string) $value;
                break;
            }
        }
    }
    return $header;
}

/** Разобрать Basic-заголовок: ['login' => ..., 'password' => ...] или null. */
function auth_parse_basic(): ?array
{
    $header = auth_header();
    if ($header === '' || preg_match('/\ABasic\s+(\S+)\z/i', $header, $m) !== 1) {
        return null;
    }

    $decoded = base64_decode($m[1], true);
    if ($decoded === false) {
        return null;
    }
    $separator = strpos($decoded, ':');
    if ($separator === false) {
        return null;
    }

    $login = substr($decoded, 0, $separator);
    $password = substr($decoded, $separator + 1);
    if ($login === '' || strlen($login) > 64 || strlen($password) > 1024) {
        return null;
    }
    return ['login' => $login, 'password' => $password];
}

/**
 * Проверить логин/пароль в БД.
 *
 * @return array{id:int,login:string,is_admin:bool}|null
 */
function login_by_password(string $login, string $password): ?array
{
    if ($login === '' || strlen($login) > 64 || $password === '' || strlen($password) > 1024) {
        return null;
    }

    $pdo = db();
    $stmt = $pdo->prepare('SELECT id, login, pass_hash, is_admin FROM users WHERE login = ? LIMIT 1');
    $stmt->execute([$login]);
    $row = $stmt->fetch();

    $hash = $row === false ? AUTH_DUMMY_HASH : (string) $row['pass_hash'];
    $ok = password_verify($password, $hash);
    if (!$ok || $row === false) {
        return null;
    }

    return [
        'id' => (int) $row['id'],
        'login' => (string) $row['login'],
        'is_admin' => (int) $row['is_admin'] === 1,
    ];
}

/**
 * Пользователь по Basic-заголовку.
 *
 * @return array{id:int,login:string,is_admin:bool}|null
 */
function basic_auth_user(): ?array
{
    static $cached = false;
    static $result = null;
    if ($cached) {
        return $result;
    }

    $credentials = auth_parse_basic();
    if ($credentials === null) {
        $cached = true;
        return null;
    }

    // Блокировку/бюджет проверяем ДО кэша: иначе закэшированный успешный вход
    // обходил бы блокировку, наступившую из-за неудачных попыток с того же IP.
    $pdo = db();
    $ip = throttle_client_ip();
    $state = throttle_check($pdo, THROTTLE_SCOPE_API, $credentials['login'], $ip);
    if ($state['locked']) {
        // Перебор с этого адреса уже заблокирован: пароль не проверяем.
        throttle_reject($state);
    }

    // Парольный хеш — самый дорогой шаг (bcrypt ~50 мс). На нагруженном сервере
    // кэшируем только УСПЕШНЫЙ итог на минуту, если установлен APCu. Неудачи не
    // кэшируются: каждая повторная попытка обязана учитываться throttle_fail().
    // Отключение пароля применяется не позже чем через 60 с.
    $cacheKey = 'taskas_auth_' . hash('sha256', $credentials['login'] . "\0" . $credentials['password']);
    if (function_exists('apcu_fetch')) {
        $hit = apcu_fetch($cacheKey, $success);
        if ($success === true && is_array($hit)) {
            // Успешный вход из кэша — такой же успешный вход: сбрасываем
            // накопленные неудачи (логин, IP), как в ветке после bcrypt-проверки.
            throttle_reset($pdo, THROTTLE_SCOPE_API, $credentials['login'], $ip);
            $cached = true;
            $result = $hit;
            return $result;
        }
    }

    $result = login_by_password($credentials['login'], $credentials['password']);
    if ($result === null) {
        throttle_fail($pdo, THROTTLE_SCOPE_API, $credentials['login'], $ip);
    } else {
        throttle_reset($pdo, THROTTLE_SCOPE_API, $credentials['login'], $ip);
    }

    if ($result !== null && function_exists('apcu_store')) {
        apcu_store($cacheKey, $result, 60);
    }

    $cached = true;
    return $result;
}

/**
 * Обязательная авторизация: возвращает пользователя или отправляет 401.
 *
 * @return array{id:int,login:string,is_admin:bool}
 */
function require_auth(): array
{
    $user = basic_auth_user();
    if ($user === null) {
        if (!headers_sent()) {
            header('WWW-Authenticate: Basic realm="Taskas API", charset="UTF-8"');
        }
        throw new ApiError('unauthorized', 'Authentication required', 401);
    }
    return $user;
}
