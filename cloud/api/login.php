<?php

declare(strict_types=1);

/**
 * POST /api/login.php
 * Тело: {"login":"...","password":"..."}
 * Ответ: {"ok":true,"user_id":1,"login":"..."}
 *
 * Нужен для кнопки «Проверить» в настройках. Для самих запросов синхронизации
 * используется HTTP Basic (те же логин/пароль).
 */

require_once dirname(__DIR__) . '/lib/json.php';
require_once dirname(__DIR__) . '/lib/db.php';
require_once dirname(__DIR__) . '/lib/auth.php';

json_endpoint('POST', static function (): void {
    $body = read_json_body(65_536);

    $login = $body['login'] ?? null;
    $password = $body['password'] ?? null;
    if (!is_string($login) || !is_string($password)) {
        throw new ApiError('bad_request', 'Fields "login" and "password" are required');
    }
    if ($login === '' || $password === '') {
        throw new ApiError('bad_request', 'Fields "login" and "password" must not be empty');
    }

    $user = login_by_password($login, $password);
    if ($user === null) {
        // Небольшая задержка против перебора паролей.
        usleep(250_000);
        throw new ApiError('invalid_credentials', 'Invalid login or password', 401);
    }

    json_ok([
        'user_id' => $user['id'],
        'login' => $user['login'],
    ]);
});
