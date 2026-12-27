<?php

declare(strict_types=1);

require_once __DIR__ . '/db.php';
require_once __DIR__ . '/json.php';

/**
 * lib/throttle.php — единый учёт неудачных попыток входа (auth_throttle).
 *
 * Считает неудачи по тройке (scope, логин, IP) и дополнительно ведёт бюджет
 * дорогих проверок пароля на IP. Используется и панелью, и API: без бюджета на
 * API любой анонимный запрос вызывает bcrypt (~50 мс CPU) и перебирает пароли.
 *
 * scope разделяет счётчики: «panel» (вход в кабинет) и «api» (HTTP Basic и
 * POST /api/login.php). Одна и та же учётка может быть заблокирована в панели,
 * оставаясь рабочей в API, и наоборот.
 *
 * Пароль в открытом виде не хранится: login_hash = sha256(scope|логин в нижнем
 * регистре). Для бюджета на IP часть «логин» пуста.
 */

/** Ключ бюджета дорогих проверок: считается по IP, логин не участвует. */
const THROTTLE_SCOPE_PANEL = 'panel';
const THROTTLE_SCOPE_API = 'api';
const THROTTLE_BUDGET_PREFIX = 'bcrypt-budget';

/** Число неудач в окне до блокировки. */
function throttle_max_failures(): int
{
    return max(1, (int) cfg('THROTTLE_MAX_FAILURES', 5));
}

/** Окно накопления неудач, секунд. */
function throttle_fail_window(): int
{
    return max(60, (int) cfg('THROTTLE_FAIL_WINDOW', 900));
}

/** Duration блокировки, секунд. */
function throttle_lock_seconds(): int
{
    return max(60, (int) cfg('THROTTLE_LOCK_SECONDS', 900));
}

/** Сколько проверок пароля разрешено с одного IP за окно бюджета. */
function throttle_ip_budget(): int
{
    return max(1, (int) cfg('THROTTLE_IP_BUDGET', 60));
}

/**
 * IP клиента.
 *
 * По умолчанию берётся только REMOTE_ADDR: он не подделывается клиентом.
 * X-Forwarded-For учитывается, лишь если оператор явно перечислил адреса
 * прокси в TRUSTED_PROXIES (иначе атакующий подменой заголовка обходил бы
 * блокировку и портил счётчики чужих адресов).
 */
function throttle_client_ip(): string
{
    $ip = (string) ($_SERVER['REMOTE_ADDR'] ?? '');

    $trusted = cfg('TRUSTED_PROXIES', []);
    if (is_array($trusted) && $trusted !== [] && $ip !== '' && in_array($ip, array_map('strval', $trusted), true)) {
        $chain = array_filter(array_map('trim', explode(',', (string) ($_SERVER['HTTP_X_FORWARDED_FOR'] ?? ''))));
        // Правый элемент цепи — адрес, который видел ближайший доверенный прокси.
        $candidate = $chain === [] ? '' : (string) end($chain);
        if (filter_var($candidate, FILTER_VALIDATE_IP) !== false) {
            $ip = $candidate;
        }
    }

    return strlen($ip) > 45 ? substr($ip, 0, 45) : $ip;
}

/** Хэш ключа счётчика: scope + логин (в нижнем регистре, без пробелов). */
function throttle_key(string $scope, string $login, string $ip): string
{
    $identity = $login === ''
        ? THROTTLE_BUDGET_PREFIX . '|' . $ip
        : $scope . '|' . strtolower(trim($login));
    return hash('sha256', 'taskas_throttle|' . $identity);
}

/**
 * Заблокирован ли вход и/или исчерпан ли бюджет проверок на IP.
 *
 * @return array{locked:bool, retry_after:int} retry_after = 0, когда не заблокирован.
 */
function throttle_check(PDO $pdo, string $scope, string $login, string $ip): array
{
    $read = static function (PDO $pdo, string $key, string $ip): ?array {
        $stmt = $pdo->prepare('SELECT failures, locked_until, updated_at FROM auth_throttle WHERE login_hash = ? AND ip = ? LIMIT 1');
        $stmt->execute([$key, $ip]);
        $row = $stmt->fetch();
        return $row === false ? null : $row;
    };

    $now = time();
    $worst = 0;
    try {
        foreach ([throttle_key($scope, $login, $ip), throttle_key($scope, '', $ip)] as $index => $key) {
            $row = $read($pdo, $key, $ip);
            if ($row === null) {
                continue;
            }
            $until = $row['locked_until'] === null ? 0 : (int) strtotime((string) $row['locked_until'] . ' UTC');
            if ($until > $now) {
                $worst = max($worst, $until - $now);
                continue;
            }
            // Бюджет дорогих проверок: окно скользящее, по updated_at.
            if ($index === 1) {
                $age = $now - (int) strtotime((string) $row['updated_at'] . ' UTC');
                if ($age <= throttle_fail_window() && (int) $row['failures'] >= throttle_ip_budget()) {
                    $worst = max($worst, throttle_fail_window() - $age);
                }
            }
        }
    } catch (Throwable $e) {
        // Счётчик недоступен → проверяем пароль как обычно. Это не ослабляет
        // защиту: сама проверка пароля читает ту же БД и без неё не работает.
        error_log('[taskas] throttle read failed: ' . $e->getMessage());
    }

    return ['locked' => $worst > 0, 'retry_after' => $worst];
}

/**
 * Учесть неудачную попытку: по логину (до блокировки) и по IP (бюджет проверок).
 */
function throttle_fail(PDO $pdo, string $scope, string $login, string $ip): void
{
    $window = throttle_fail_window();
    $maxFailures = throttle_max_failures();
    $budget = throttle_ip_budget();
    $lockSeconds = throttle_lock_seconds();

    foreach ([
        ['key' => throttle_key($scope, $login, $ip), 'limit' => $maxFailures],
        ['key' => throttle_key($scope, '', $ip), 'limit' => $budget],
    ] as $counter) {
        try {
            db_tx(static function (PDO $pdo) use ($counter, $ip, $window, $lockSeconds): void {
                $sel = $pdo->prepare(
                    'SELECT failures, updated_at FROM auth_throttle WHERE login_hash = ? AND ip = ? FOR UPDATE'
                );
                $sel->execute([$counter['key'], $ip]);
                $row = $sel->fetch();
                $now = time();
                $failures = 1;
                if ($row !== false) {
                    $age = $now - (int) strtotime((string) $row['updated_at'] . ' UTC');
                    $failures = ($age > $window ? 0 : (int) $row['failures']) + 1;
                }
                $lockedUntil = $failures >= $counter['limit']
                    ? gmdate('Y-m-d H:i:s', $now + $lockSeconds)
                    : null;
                $pdo->prepare(
                    'INSERT INTO auth_throttle (login_hash, ip, failures, locked_until, updated_at) '
                    . 'VALUES (?, ?, ?, ?, UTC_TIMESTAMP()) '
                    . 'ON DUPLICATE KEY UPDATE failures = VALUES(failures), '
                    . 'locked_until = VALUES(locked_until), updated_at = VALUES(updated_at)'
                )->execute([$counter['key'], $ip, $failures, $lockedUntil]);
            });
        } catch (Throwable $e) {
            error_log('[taskas] throttle write failed: ' . $e->getMessage());
        }
    }
}

/** Успешный вход — удаляем строку неудач этой пары (логин, IP). */
function throttle_reset(PDO $pdo, string $scope, string $login, string $ip): void
{
    try {
        $pdo->prepare('DELETE FROM auth_throttle WHERE login_hash = ? AND ip = ?')
            ->execute([throttle_key($scope, $login, $ip), $ip]);
    } catch (Throwable $e) {
        error_log('[taskas] throttle reset failed: ' . $e->getMessage());
    }
}

/**
 * Ответ «слишком много попыток» для JSON-API.
 *
 * @param array{locked:bool,retry_after:int} $state
 */
function throttle_reject(array $state): never
{
    if (!headers_sent()) {
        header('Retry-After: ' . (string) max(1, $state['retry_after']));
    }
    throw new ApiError(
        'too_many_requests',
        'Too many failed authentication attempts. Try again later.',
        429
    );
}

/** Удаление устаревших строк счётчика (обслуживание). */
function throttle_prune(PDO $pdo, int $olderThanSeconds = 86_400): int
{
    // Не удаляем строки, окно неудач или активная блокировка которых ещё может
    // действовать: THROTTLE_LOCK_SECONDS/THROTTLE_FAIL_WINDOW могут быть больше
    // периода обслуживания. Активная блокировка (locked_until в будущем)
    // сохраняется независимо от возраста updated_at.
    $now = time();
    $keep = max(
        3600,
        $olderThanSeconds,
        throttle_lock_seconds() + 60,
        throttle_fail_window() + 60
    );
    $cutoff = gmdate('Y-m-d H:i:s', $now - $keep);
    $nowUtc = gmdate('Y-m-d H:i:s', $now);
    $stmt = $pdo->prepare(
        'DELETE FROM auth_throttle WHERE updated_at < ? AND (locked_until IS NULL OR locked_until <= ?)'
    );
    $stmt->execute([$cutoff, $nowUtc]);
    return $stmt->rowCount();
}
