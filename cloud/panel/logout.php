<?php

declare(strict_types=1);

/**
 * panel/logout.php — выход. Только POST с CSRF-меткой (GET-выход не поддерживается).
 */

require_once __DIR__ . '/layout.php';

panel_session_start();

if (($_SERVER['REQUEST_METHOD'] ?? '') !== 'POST') {
    header('Allow: POST', true, 405);
    http_response_code(405);
    header('Content-Type: text/html; charset=utf-8');
    echo '<!doctype html><meta charset="utf-8"><p>405: выход выполняется через POST-форму. '
        . '<a href="index.php">Вернуться</a></p>';
    exit;
}

panel_verify_csrf();
panel_logout_session();

header('Location: login.php', true, 303);
exit;
