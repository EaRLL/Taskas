<?php

declare(strict_types=1);

/**
 * panel/password.php — смена собственного пароля (нужен текущий пароль).
 */

require_once __DIR__ . '/layout.php';

$user = panel_require_login();

$error = '';

if (($_SERVER['REQUEST_METHOD'] ?? '') === 'POST') {
    panel_verify_csrf();
    $current = (string) ($_POST['current_password'] ?? '');
    $new = (string) ($_POST['new_password'] ?? '');
    $repeat = (string) ($_POST['repeat_password'] ?? '');

    $newLength = strlen($new);
    if ($current === '') {
        $error = 'Введите текущий пароль.';
    } elseif ($newLength < 6 || $newLength > 72) {
        $error = 'Новый пароль: от 6 до 72 байт.';
    } elseif ($new !== $repeat) {
        $error = 'Новый пароль и подтверждение не совпадают.';
    } elseif ($new === $current) {
        $error = 'Новый пароль должен отличаться от текущего.';
    } else {
        try {
            $pdo = db();
            // Проверяем текущий пароль тем же путём, что и вход (bcrypt).
            if (login_by_password($user['login'], $current) === null) {
                usleep(300_000);
                $error = 'Текущий пароль неверен.';
            } else {
                $pdo->prepare('UPDATE users SET pass_hash = ? WHERE id = ?')
                    ->execute([password_hash($new, PASSWORD_BCRYPT), $user['id']]);
                // pass_hash изменился: все старые сессии (включая эту) больше не
                // проходят проверку отпечатка. Текущую сессию ротируем заново,
                // остальные устройства разлогинятся при следующем запросе.
                panel_login_session($user);
                panel_flash_set('Пароль изменён.');
                panel_redirect('index.php');
            }
        } catch (Throwable $e) {
            error_log('[taskas] panel password error: ' . $e->getMessage());
            $error = 'Не удалось изменить пароль. Попробуйте позже.';
        }
    }
}

panel_head('Смена пароля', $user);
?>
<h1>Смена пароля</h1>

<div class="card" style="max-width:520px">
    <form method="post" action="password.php" autocomplete="off">
        <input type="hidden" name="csrf" value="<?= h(panel_csrf_token()) ?>">
        <p>
            <label for="current_password">Текущий пароль</label>
            <input type="password" id="current_password" name="current_password" required maxlength="72"
                   autocomplete="current-password">
        </p>
        <p>
            <label for="new_password">Новый пароль</label>
            <input type="password" id="new_password" name="new_password" required minlength="6" maxlength="72"
                   autocomplete="new-password">
        </p>
        <p>
            <label for="repeat_password">Повторите новый пароль</label>
            <input type="password" id="repeat_password" name="repeat_password" required minlength="6" maxlength="72"
                   autocomplete="new-password">
        </p>
        <?php if ($error !== ''): ?>
            <p class="error-text"><?= h($error) ?></p>
        <?php endif; ?>
        <p style="margin-bottom:0"><button type="submit">Изменить пароль</button></p>
    </form>
</div>

<p class="small muted">
    Пароль хранится в виде bcrypt-хеша. Тот же логин и пароль используются в приложении Taskas
    и для доступа к API.
</p>
<?php panel_foot(); ?>
