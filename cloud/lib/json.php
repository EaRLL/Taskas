<?php

declare(strict_types=1);

/**
 * lib/json.php — JSON-ответы, разбор тела запроса, единый обработчик ошибок API.
 *
 * Правила:
 *   * любой ответ API — JSON (кроме /panel/ и files_get.php);
 *   * ошибки: {"error":{"code":"...","message":"..."}};
 *   * клиенту не уходят детали исключений — только общий текст,
 *     подробности пишутся в error_log.
 */

/** Ошибка API: код для клиента + HTTP-статус. */
final class ApiError extends RuntimeException
{
    public function __construct(
        public readonly string $errorCode,
        string $message,
        public readonly int $httpStatus = 400
    ) {
        parent::__construct($message);
    }
}

/** Базовые заголовки JSON-ответа (не дублируются, если заголовки уже ушли). */
function json_headers(): void
{
    if (headers_sent()) {
        return;
    }
    header('Content-Type: application/json; charset=utf-8');
    header('X-Content-Type-Options: nosniff');
    header('Cache-Control: no-store, no-cache, must-revalidate');
    header('Pragma: no-cache');
}

/**
 * Отправить JSON и завершить запрос.
 *
 * @param array<string,mixed>|object $payload
 */
function json_send(int $httpStatus, array|object $payload): never
{
    json_headers();
    http_response_code($httpStatus);
    try {
        $body = json_encode(
            $payload,
            JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_SLASHES | JSON_THROW_ON_ERROR
        );
    } catch (JsonException $e) {
        error_log('[taskas] json_encode failed: ' . $e->getMessage());
        http_response_code(500);
        $body = '{"error":{"code":"internal","message":"Internal server error"}}';
    }
    echo $body;
    exit;
}

/** Успешный ответ: {"ok":true, ...$data}. */
function json_ok(array $data = []): never
{
    json_send(200, ['ok' => true] + $data);
}

/** Ошибка: {"error":{"code":$code,"message":$message}} с заданным HTTP-статусом. */
function json_error(string $code, string $message, int $http = 400): never
{
    json_send($http, ['error' => ['code' => $code, 'message' => $message]]);
}

/**
 * Прочитать JSON-тело запроса в ассоциативный массив.
 *
 * Размер проверяется ДО загрузки тела в память: сначала Content-Length, затем
 * потоковое чтение php://input с остановкой на лимите. Иначе клиент, занизивший
 * Content-Length или использующий chunked transfer-encoding, заставил бы PHP
 * буферизовать произвольный объёт (DoS по памяти).
 *
 * @throws ApiError
 */
function read_json_body(int $maxBytes = 33_554_432): array
{
    $contentLength = (int) ($_SERVER['CONTENT_LENGTH'] ?? 0);
    if ($contentLength > $maxBytes) {
        throw new ApiError('payload_too_large', 'Request body is too large', 413);
    }

    $raw = read_raw_body($maxBytes);
    if ($raw === '') {
        throw new ApiError('bad_request', 'Empty request body');
    }

    try {
        $data = json_decode($raw, true, 64, JSON_THROW_ON_ERROR);
    } catch (JsonException) {
        throw new ApiError('bad_request', 'Malformed JSON');
    }
    if (!is_array($data)) {
        throw new ApiError('bad_request', 'JSON object expected');
    }
    return $data;
}

/**
 * Потоковое чтение тела запроса с жёстким лимитом.
 *
 * Читает по 64 КиБ и прерывается на первом превышении $maxBytes, поэтому в
 * памяти не оказывается больше лимита + один блок.
 */
function read_raw_body(int $maxBytes): string
{
    $stream = fopen('php://input', 'rb');
    if ($stream === false) {
        throw new ApiError('bad_request', 'Cannot read request body');
    }

    try {
        $buffer = '';
        $limit = max(0, $maxBytes);
        while (!feof($stream)) {
            $chunk = fread($stream, 65_536);
            if ($chunk === false || $chunk === '') {
                break;
            }
            if (strlen($buffer) + strlen($chunk) > $limit) {
                throw new ApiError('payload_too_large', 'Request body is too large', 413);
            }
            $buffer .= $chunk;
        }
        return $buffer;
    } finally {
        fclose($stream);
    }
}

/**
 * Обёртка обработчика API: метод, заголовки, отлов исключений.
 * Обработчик должен завершить запрос через json_ok()/json_send().
 */
function json_endpoint(string $method, callable $handler): never
{
    ini_set('display_errors', '0');
    error_reporting(E_ALL);

    $actual = (string) ($_SERVER['REQUEST_METHOD'] ?? '');
    if ($actual !== $method) {
        if (!headers_sent()) {
            header('Allow: ' . $method);
        }
        json_error('method_not_allowed', 'Method not allowed', 405);
    }

    try {
        $handler();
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

    // Сюда попадаем, только если обработчик ничего не отправил — это ошибка.
    error_log('[taskas] handler returned without response');
    json_error('internal', 'Internal server error', 500);
}
