<?php

declare(strict_types=1);

/**
 * GET /api/ping.php — проверка доступности сервера (без авторизации).
 * Не трогает БД и не требует config.php.
 */

require_once dirname(__DIR__) . '/lib/json.php';

json_endpoint('GET', static function (): void {
    $now = (new DateTimeImmutable('now', new DateTimeZone('UTC')))->format('Y-m-d\TH:i:s.v\Z');
    // SRV-10: точную версию PHP наружу не отдаём — она помогает подбирать эксплойты.
    json_ok([
        'version' => '1.0',
        'server_time' => $now,
    ]);
});
