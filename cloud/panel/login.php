<?php

declare(strict_types=1);

/**
 * panel/login.php — вход в кабинет по логину и паролю пользователя приложения.
 * Без регистрации: пользователей создаёт администратор в /panel/users.php.
 */

require_once __DIR__ . '/layout.php';

panel_session_start();
if (panel_user() !== null) {
    panel_redirect('index.php');
}

$error = '';

if (($_SERVER['REQUEST_METHOD'] ?? '') === 'POST') {
    panel_verify_csrf();
    $login = trim((string) ($_POST['login'] ?? ''));
    $password = (string) ($_POST['password'] ?? '');

    try {
        $pdo = db();
    } catch (Throwable $e) {
        error_log('[taskas] panel login db error: ' . $e->getMessage());
        $pdo = null;
    }

    if ($pdo === null) {
        $error = 'Сервис временно недоступен. Попробуйте позже.';
    } elseif ($login === '' || $password === '') {
        $error = 'Введите логин и пароль.';
    } elseif (panel_throttle_locked($pdo, $login)) {
        $error = 'Слишком много неудачных попыток. Вход временно заблокирован — попробуйте через 15 минут.';
    } else {
        $user = login_by_password($login, $password);
        if ($user === null) {
            panel_throttle_fail($pdo, $login);
            usleep(300_000); // выравниваем время ответа и тормозим перебор
            $error = 'Неверный логин или пароль.';
        } else {
            panel_throttle_reset($pdo, $login);
            panel_login_session($user);
            panel_flash_set('Вы вошли как ' . $user['login'] . '.');
            panel_redirect('index.php');
        }
    }
}

panel_head('Вход', null, false);
?>
<div class="login">
    <h1>Вход в Taskas</h1>
    <div class="card">
        <form method="post" action="login.php" autocomplete="on">
            <input type="hidden" name="csrf" value="<?= h(panel_csrf_token()) ?>">
            <p style="margin-top:0">
                <label for="login">Логин</label>
                <input type="text" id="login" name="login" required maxlength="64" autocomplete="username"
                       value="<?= h((string) ($_POST['login'] ?? '')) ?>">
            </p>
            <p>
                <label for="password">Пароль</label>
                <input type="password" id="password" name="password" required maxlength="72" autocomplete="current-password">
            </p>
            <?php if ($error !== ''): ?>
                <p class="error-text"><?= h($error) ?></p>
            <?php endif; ?>
            <p style="margin-bottom:0"><button type="submit" style="width:100%">Войти</button></p>
        </form>
    </div>
    <p class="small muted" style="text-align:center">
        Это кабинет для пользователей Taskas. Регистрация не требуется:
        учётную запись создаёт администратор.
    </p>
</div>
<?php panel_foot(); ?>
