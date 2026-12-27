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
    // Пароль БД обязан быть задан явно в config.php (пустая строка — допустимое
    // значение, отсутствие ключа — ошибка конфигурации, а не тихий дефолт).
    // Проверяем ДО слияния с дефолтами, иначе ключ появится из дефолтов всегда.
    if (!array_key_exists('DB_PASS', $loaded)) {
        error_log('[taskas] config.php: DB_PASS must be present (use empty string for an empty password)');
        throw new RuntimeException('Invalid configuration');
    }

    $config = $loaded + [
        'DB_HOST' => '127.0.0.1',
        'DB_PORT' => 3306,
        'DB_NAME' => 'taskas',
        'DB_USER' => 'taskas',
        'DB_PASS' => '',
        // Корневой каталог файлового хранилища: blob'ы и незавершённые загрузки.
        // Обязан лежать ВНЕ веб-корня; пустое значение по умолчанию не допускается
        // проверкой ниже.
        'FILES_DIR' => '',
        'MAX_FILE_SIZE' => 64 * 1024 * 1024,
        'USER_QUOTA' => 1024 * 1024 * 1024,
        // Общий потолок объёма незавершённых загрузок (files/tmp/*.part).
        // Защита от заполнения диска обрывами загрузок; 0 — без ограничения.
        'UPLOAD_TMP_MAX_BYTES' => 2 * 1024 * 1024 * 1024,
        // Ретеншен: сколько дней файл хранится с момента последнего
        // использования (files.last_used_at). 0 — бессрочно.
        // Применяется в tools/maintenance.php (cron).
        'FILE_RETENTION_DAYS' => 90,
        // Ретеншен надгробий: сколько дней хранить удалённые записи
        // (deleted = 1), после чего удалять физически (0 — бессрочно).
        'TOMBSTONE_RETENTION_DAYS' => 90,
        // Допуск клиентского updated_at в будущее (секунды). Метка, ушедшая
        // дальше now + допуск, приравнивается к серверному времени; валидное
        // прошлое (офлайн-правка) сохраняется как есть и естественно проигрывает
        // LWW более новой серверной строке.
        'SYNC_TIME_MAX_FUTURE_SECONDS' => 300,
        // Байтовый бюджет одной pull-страницы (окно ревизий сужается двоичным
        // поиском до наибольшего префикса, помещающегося в бюджет).
        'SYNC_PAGE_MAX_BYTES' => 16 * 1024 * 1024,
        // Разрешённые MIME на выдаче; прочие отдаются как application/octet-stream.
        'SERVE_MIME_ALLOW' => [],
        // Адреса обратных прокси, чьему X-Forwarded-For доверяем. Пусто — только REMOTE_ADDR.
        'TRUSTED_PROXIES' => [],
        // Антибрутфорс (lib/throttle.php).
        'THROTTLE_MAX_FAILURES' => 5,
        'THROTTLE_FAIL_WINDOW' => 900,
        'THROTTLE_LOCK_SECONDS' => 900,
        'THROTTLE_IP_BUDGET' => 60,
    ];

    foreach (['DB_HOST', 'DB_NAME', 'DB_USER', 'FILES_DIR'] as $required) {
        if (!is_string($config[$required]) || $config[$required] === '') {
            error_log('[taskas] config.php: required key is empty: ' . $required);
            throw new RuntimeException('Invalid configuration');
        }
    }

    // Пароль БД (ключ уже проверен выше на присутствие) обязан быть строкой.
    if (!is_string($config['DB_PASS'])) {
        error_log('[taskas] config.php: DB_PASS must be a string');
        throw new RuntimeException('Invalid configuration');
    }

    // Числовые лимиты: неотрицательные целые. 0 означает «ограничение
    // отключено», поэтому опечатка не должна молча снимать лимит.
    foreach ([
        'MAX_FILE_SIZE', 'USER_QUOTA', 'UPLOAD_TMP_MAX_BYTES',
        'FILE_RETENTION_DAYS', 'TOMBSTONE_RETENTION_DAYS',
        'SYNC_TIME_MAX_FUTURE_SECONDS',
        'SYNC_PAGE_MAX_BYTES',
        'THROTTLE_MAX_FAILURES', 'THROTTLE_FAIL_WINDOW',
        'THROTTLE_LOCK_SECONDS', 'THROTTLE_IP_BUDGET',
    ] as $numeric) {
        if (!is_int($config[$numeric]) || $config[$numeric] < 0) {
            error_log('[taskas] config.php: invalid numeric value for ' . $numeric);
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
 * Deadlock (MySQL 1213) и «lock wait timeout» (1205) — нормальное следствие
 * сериализации одного пользователя (user_rev FOR UPDATE) и работы GC/retention:
 * транзакция откатывается целиком и безопасна к повтору, поэтому делаем до
 * двух коротких повторов вместо 500 на клиенте.
 *
 * @template T
 * @param callable(PDO):T $fn
 * @return T
 */
function db_tx(callable $fn, int $retries = 2): mixed
{
    $pdo = db();
    if ($pdo->inTransaction()) {
        throw new LogicException('db_tx() cannot be nested');
    }

    for ($attempt = 0; ; $attempt++) {
        try {
            $pdo->beginTransaction();
        } catch (PDOException $e) {
            throw new RuntimeException('Cannot start transaction: ' . $e->getMessage(), 0, $e);
        }

        try {
            $result = $fn($pdo);
            $pdo->commit();
            return $result;
        } catch (Throwable $e) {
            if ($pdo->inTransaction()) {
                try {
                    $pdo->rollBack();
                } catch (Throwable $rollbackError) {
                    error_log('[taskas] rollback failed: ' . $rollbackError->getMessage());
                }
            }
            if ($attempt < $retries && db_is_retryable($e)) {
                error_log(sprintf('[taskas] transaction retry %d: %s', $attempt + 1, $e->getMessage()));
                usleep(20_000 * ($attempt + 1));
                continue;
            }
            throw $e;
        }
    }
}

/** Откатывается ли транзакция на этой ошибке и безопасен ли повтор. */
function db_is_retryable(Throwable $e): bool
{
    if (!$e instanceof PDOException) {
        return false;
    }
    $driverCode = (int) ($e->errorInfo[1] ?? 0);
    return $driverCode === 1213 || $driverCode === 1205; // deadlock / lock wait timeout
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

/**
 * Длина строки в Unicode code points.
 *
 * Полевые лимиты (title, name, extra, text, content) измеряются в code points:
 * это то же число «видимых символов», которое считают клиенты, и оно не зависит
 * от наличия mbstring. Без mb_strlen считается длина валидной UTF-8 последо-
 * вательности по первичным байтам; для невалидных байт — по байтам.
 */
function text_length(string $value): int
{
    if ($value === '') {
        return 0;
    }
    if (function_exists('mb_strlen')) {
        $length = @mb_strlen($value, 'UTF-8');
        if (is_int($length)) {
            return $length;
        }
        // Невалидный UTF-8: mb_strlen() вернул false — считаем по байтам,
        // как и fallback-ветка ниже (недооценка длины недопустима).
        return strlen($value);
    }
    if (preg_match('//u', $value) === 1) {
        // Валидный UTF-8: число символов = число последовательностей, начинаю-
        // щихся с не-continuation байта (0xxxxxxx или 11xxxxxx).
        return preg_match_all('/[\x00-\x7F\xC0-\xFF]/', $value);
    }
    return strlen($value);
}

/**
 * Допуск клиентского времени в будущее (секунды).
 *
 * Прошлое не ограничивается: валидная старая метка (офлайн-правка) сохраняется
 * как есть, и LWW естественно отклоняет её как server_newer, если на сервере
 * уже есть более новая версия. Заведомо невозможные даты (год < 2000 или
 * > 2100) отсекаются normalize_client_datetime().
 *
 * @return array{future:int}
 */
function client_time_window(): array
{
    return [
        'future' => max(0, (int) cfg('SYNC_TIME_MAX_FUTURE_SECONDS', 300)),
    ];
}

/**
 * Ограничить только будущее клиентское время.
 *
 * Метка, ушедшая слишком далеко в будущее, не может решать конфликт LWW: её
 * приравниваем к серверному времени. Иначе устройство с выбитыми часами
 * навсегда блокировало бы запись (push других устройств отклонялся бы как
 * server_newer, а штатного способа получить серверное значение нет — pull
 * отдаёт только rev > base_rev). Валидное прошлое не трогаем: превращение
 * старой офлайн-правки в «сейчас» дало бы ей ложно выиграть LWW.
 *
 * @return array{value:string,adjusted:bool}
 */
function clamp_client_datetime(string $normalizedUtc): array
{
    $window = client_time_window();
    $now = time();
    $then = (int) strtotime($normalizedUtc . ' UTC');
    if ($then === false) {
        return ['value' => utc_now(), 'adjusted' => true];
    }
    if ($then > $now + $window['future']) {
        return ['value' => utc_now(), 'adjusted' => true];
    }
    return ['value' => $normalizedUtc, 'adjusted' => false];
}
