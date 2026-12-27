<?php

declare(strict_types=1);

/**
 * POST /api/login.php
 * Тело: {"login":"...","password":"..."}
 * Ответ: {"ok":true,"user_id":1,"login":"..."}
 *
 * Нужен для кнопки «Проверить» в настройках. Для самих запросов синхронизации
 * используется HTTP Basic (те же логин/пароль).
 *
 * Эндпоинт анонимный и вызывает bcrypt, поэтому неудачи считаются в
 * auth_throttle по scope «api»: 5 неудач для пары (логин, IP) за окно дают
 * 429, а общий бюджет проверок на IP не позволяет выжигать CPU перебором
 * с разных логинов.
 */

require_once dirname(__DIR__) . '/lib/json.php';
require_once dirname(__DIR__) . '/lib/auth.php';
require_once dirname(__DIR__) . '/lib/throttle.php';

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

    $pdo = db();
    $ip = throttle_client_ip();
    $state = throttle_check($pdo, THROTTLE_SCOPE_API, $login, $ip);
    if ($state['locked']) {
        throttle_reject($state);
    }

    $user = login_by_password($login, $password);
    if ($user === null) {
        throttle_fail($pdo, THROTTLE_SCOPE_API, $login, $ip);
        usleep(250_000);
        throw new ApiError('invalid_credentials', 'Invalid login or password', 401);
    }

    throttle_reset($pdo, THROTTLE_SCOPE_API, $login, $ip);

    json_ok([
        'user_id' => $user['id'],
        'login' => $user['login'],
    ]);
});
