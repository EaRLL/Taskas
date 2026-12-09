<?php

declare(strict_types=1);

/**
 * lib/db.php — конфигурация и подключение к MySQL через PDO.
 *
 * Здесь же — общие утилиты: работа со временем (UTC), валидация идентификаторов,
 * транзакционная обёртка. Все остальные lib/*.php и api/*.php подключают этот файл.
 */

/** Конфигурация из config.php (читается один раз). */
function app_config(): array
{
    static $config = null;
    if (is_array($config)) {
        return $config;
    }

    $path = dirname(__DIR__) . '/config.php';
    if (!is_file($path)) {
        error_log('[taskas] config.php not found: ' . $path);
        throw new RuntimeException('Configuration not found');
    }

    /** @var mixed $loaded */
    $loaded = require $path;
    if (!is_array($loaded)) {
        error_log('[taskas] config.php must return an array');
        throw new RuntimeException('Invalid configuration');
    }

    $config = $loaded + [
        'DB_HOST' => '127.0.0.1',
        'DB_PORT' => 3306,
        'DB_NAME' => 'taskas',
        'DB_USER' => 'taskas',
        'DB_PASS' => '',
        // ADMIN_PASSWORD_HASH больше не используется: вход в /panel/ идёт по
        // логину/паролю пользователя приложения (users.pass_hash + users.is_admin).
        'FILES_DIR' => dirname(__DIR__) . '/files',
        'MAX_FILE_SIZE' => 64 * 1024 * 1024,
        'USER_QUOTA' => 1024 * 1024 * 1024,
        // Общий потолок объёма незавершённых загрузок (files/tmp/*.part).
        // Защита от заполнения диска обрывами загрузок; 0 — без ограничения.
        'UPLOAD_TMP_MAX_BYTES' => 2 * 1024 * 1024 * 1024,
        // Ретеншен: сколько дней файл хранится с момента загрузки (0 — бессрочно).
        // Применяется в tools/maintenance.php (cron).
        'FILE_RETENTION_DAYS' => 90,
        // Ретеншен надгробий (SRV-13): сколько дней хранить удалённые записи
        // (deleted = 1), после чего удалять физически (0 — бессрочно).
        'TOMBSTONE_RETENTION_DAYS' => 90,
    ];

    foreach (['DB_HOST', 'DB_NAME', 'DB_USER', 'FILES_DIR'] as $required) {
        if (!is_string($config[$required]) || $config[$required] === '') {
            error_log('[taskas] config.php: required key is empty: ' . $required);
            throw new RuntimeException('Invalid configuration');
        }
    }

    return $config;
}

/** Значение ключа конфигурации (или $default, если ключа нет). */
function cfg(string $key, mixed $default = null): mixed
{
    $config = app_config();
    return array_key_exists($key, $config) ? $config[$key] : $default;
}

/** Единственное PDO-подключение на запрос. */
function db(): PDO
{
    static $pdo = null;
    if ($pdo instanceof PDO) {
        return $pdo;
    }

    $host = (string) cfg('DB_HOST', '127.0.0.1');
    $port = (int) cfg('DB_PORT', 3306);
    $name = (string) cfg('DB_NAME', 'taskas');
    $dsn = sprintf('mysql:host=%s;port=%d;dbname=%s;charset=utf8mb4', $host, $port, $name);

    try {
        $pdo = new PDO(
            $dsn,
            (string) cfg('DB_USER', ''),
            (string) cfg('DB_PASS', ''),
            [
                PDO::ATTR_ERRMODE => PDO::ERRMODE_EXCEPTION,
                PDO::ATTR_DEFAULT_FETCH_MODE => PDO::FETCH_ASSOC,
                PDO::ATTR_EMULATE_PREPARES => false,
                PDO::ATTR_STRINGIFY_FETCHES => false,
            ]
        );
        // Храним все времена в UTC — клиенты и сервер обязаны жить по UTC.
        $pdo->exec("SET time_zone = '+00:00'");
    } catch (PDOException $e) {
        error_log('[taskas] DB connection failed: ' . $e->getMessage());
        throw new RuntimeException('Database connection failed');
    }

    return $pdo;
}

/**
 * Выполнить callback в транзакции. Откат при любом исключении.
 *
 * @template T
 * @param callable(PDO):T $fn
 * @return T
 */
function db_tx(callable $fn): mixed
{
    $pdo = db();
    if ($pdo->inTransaction()) {
        throw new LogicException('db_tx() cannot be nested');
    }

    $pdo->beginTransaction();
    try {
        $result = $fn($pdo);
        $pdo->commit();
        return $result;
    } catch (Throwable $e) {
        if ($pdo->inTransaction()) {
            $pdo->rollBack();
        }
        throw $e;
    }
}

/** Текущее время UTC в формате MySQL DATETIME(3). */
function utc_now(): string
{
    return (new DateTimeImmutable('now', new DateTimeZone('UTC')))->format('Y-m-d H:i:s.v');
}

/** Текущее время UTC в ISO-8601 (для JSON-ответов). */
function utc_now_iso(): string
{
    return (new DateTimeImmutable('now', new DateTimeZone('UTC')))->format('Y-m-d\TH:i:s.v\Z');
}

/**
 * Нормализовать время, присланное клиентом, к виду "Y-m-d H:i:s.mmm" (UTC).
 * Принимает "YYYY-MM-DD HH:MM:SS[.mmm]", ISO-8601 с "T", "Z" или смещением.
 * Возвращает null, если строка не является корректным временем.
 */
function normalize_client_datetime(string $raw): ?string
{
    $value = trim($raw);
    if ($value === '') {
        return null;
    }

    $pattern = '/^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})'
        . '(?:\.(\d{1,6}))?\s*(Z|[+-]\d{2}:\d{2})?$/i';
    if (preg_match($pattern, $value, $m) !== 1) {
        return null;
    }

    $year = (int) $m[1];
    $month = (int) $m[2];
    $day = (int) $m[3];
    $hour = (int) $m[4];
    $minute = (int) $m[5];
    $second = (int) $m[6];
    if (!checkdate($month, $day, $year) || $year < 2000 || $year > 2100) {
        return null;
    }
    if ($hour > 23 || $minute > 59 || $second > 59) {
        return null;
    }

    $fraction = substr(str_pad($m[7] ?? '', 3, '0'), 0, 3);
    $base = sprintf(
        '%04d-%02d-%02d %02d:%02d:%02d.%s',
        $year,
        $month,
        $day,
        $hour,
        $minute,
        $second,
        $fraction
    );

    $offset = $m[8] ?? '';
    if ($offset === '' || strcasecmp($offset, 'Z') === 0) {
        return $base; // уже UTC
    }

    try {
        $dt = new DateTimeImmutable($base, new DateTimeZone($offset));
    } catch (Exception) {
        return null;
    }
    return $dt->setTimezone(new DateTimeZone('UTC'))->format('Y-m-d H:i:s.v');
}

/**
 * Привести DATETIME(3) из MySQL к фиксированному виду "Y-m-d H:i:s.mmm".
 * Нужно для лексикографического сравнения времён.
 */
function db_datetime_canonical(string $dbValue): string
{
    $value = trim($dbValue);
    if (preg_match('/^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})(?:\.(\d{1,6}))?$/', $value, $m) !== 1) {
        return $value;
    }
    $fraction = substr(str_pad($m[2] ?? '', 3, '0'), 0, 3);
    return $m[1] . '.' . $fraction;
}

/** Идентификатор сущности: [A-Za-z0-9_-]{1,64}. */
function is_valid_entity_id(mixed $id): bool
{
    return is_string($id) && preg_match('/\A[A-Za-z0-9_\-]{1,64}\z/', $id) === 1;
}

/** SHA-256: ровно 64 шестнадцатеричных символа. */
function is_valid_sha256(mixed $sha): bool
{
    return is_string($sha) && preg_match('/\A[0-9a-f]{64}\z/', $sha) === 1;
}

/** Длина строки в символах UTF-8 (без mbstring — по байтам). */
function text_length(string $value): int
{
    if (function_exists('mb_strlen')) {
        return mb_strlen($value, 'UTF-8');
    }
    return strlen($value);
}
