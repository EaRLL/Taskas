<?php

declare(strict_types=1);

/**
 * panel/users.php — управление пользователями (только администратор).
 * Создание, сброс пароля, выдача/снятие прав администратора, удаление (каскад + GC blob).
 */

require_once __DIR__ . '/layout.php';

$me = panel_require_admin();

try {
    $pdo = db();
} catch (Throwable $e) {
    error_log('[taskas] panel users db error: ' . $e->getMessage());
    panel_head('Пользователи', $me);
    echo '<h1>Пользователи</h1><div class="flash error">База данных недоступна. Подробности — в error_log.</div>';
    panel_foot();
    exit;
}

/** Пароль: 6–72 байта (bcrypt режет на 72). */
function panel_valid_password(string $password): bool
{
    $length = strlen($password);
    return $length >= 6 && $length <= 72;
}

/** @return list<string> */
function panel_user_hashes(PDO $pdo, int $userId): array
{
    $stmt = $pdo->prepare('SELECT DISTINCT sha256 FROM files WHERE user_id = ?');
    $stmt->execute([$userId]);
    $hashes = [];
    foreach ($stmt as $row) {
        $sha = (string) $row['sha256'];
        if (is_valid_sha256($sha)) {
            $hashes[] = $sha;
        }
    }
    return $hashes;
}

if (($_SERVER['REQUEST_METHOD'] ?? '') === 'POST') {
    panel_verify_csrf();
    $action = (string) ($_POST['action'] ?? '');

    try {
        if ($action === 'create') {
            $login = trim((string) ($_POST['login'] ?? ''));
            $password = (string) ($_POST['password'] ?? '');
            $makeAdmin = ($_POST['is_admin'] ?? '') === '1';

            if (preg_match('/\A[A-Za-z0-9_.@\-]{3,64}\z/', $login) !== 1) {
                panel_flash_set('Логин: 3–64 символа, только A-Z a-z 0-9 _ . @ -', 'error');
            } elseif (!panel_valid_password($password)) {
                panel_flash_set('Пароль: от 6 до 72 байт', 'error');
            } else {
                db_tx(static function (PDO $pdo) use ($login, $password, $makeAdmin): void {
                    $pdo->prepare('INSERT INTO users (login, pass_hash, is_admin) VALUES (?, ?, ?)')
                        ->execute([$login, password_hash($password, PASSWORD_BCRYPT), $makeAdmin ? 1 : 0]);
                    create_user_rev($pdo, (int) $pdo->lastInsertId());
                });
                panel_flash_set('Пользователь «' . $login . '» создан.');
            }
        } elseif ($action === 'reset') {
            $userId = (int) ($_POST['user_id'] ?? 0);
            $password = (string) ($_POST['new_password'] ?? '');
            if ($userId <= 0 || !panel_valid_password($password)) {
                panel_flash_set('Сброс пароля: укажите пользователя и пароль от 6 до 72 байт', 'error');
            } else {
                $stmt = $pdo->prepare('UPDATE users SET pass_hash = ? WHERE id = ?');
                $stmt->execute([password_hash($password, PASSWORD_BCRYPT), $userId]);
                panel_flash_set($stmt->rowCount() > 0
                    ? 'Пароль пользователя #' . $userId . ' обновлён.'
                    : 'Пользователь не найден.');
                if ($stmt->rowCount() === 0) {
                    panel_flash_set('Пользователь не найден.', 'error');
                }
            }
        } elseif ($action === 'toggle_admin') {
            $userId = (int) ($_POST['user_id'] ?? 0);
            $makeAdmin = ($_POST['is_admin'] ?? '') === '1';
            if ($userId <= 0) {
                panel_flash_set('Пользователь не найден.', 'error');
            } elseif ($userId === $me['id'] && !$makeAdmin) {
                panel_flash_set('Нельзя снять права администратора с самого себя.', 'error');
            } else {
                $stmt = $pdo->prepare('UPDATE users SET is_admin = ? WHERE id = ?');
                $stmt->execute([$makeAdmin ? 1 : 0, $userId]);
                panel_flash_set($stmt->rowCount() > 0
                    ? ($makeAdmin ? 'Пользователь #' . $userId . ' теперь администратор.' : 'Права администратора у #' . $userId . ' сняты.')
                    : 'Пользователь не найден.');
            }
        } elseif ($action === 'delete') {
            $userId = (int) ($_POST['user_id'] ?? 0);
            $confirm = (string) ($_POST['confirm'] ?? '');
            if ($userId <= 0) {
                panel_flash_set('Пользователь не найден.', 'error');
            } elseif ($userId === $me['id']) {
                panel_flash_set('Нельзя удалить собственную учётную запись.', 'error');
            } elseif ($confirm !== '1') {
                panel_flash_set('Удаление не подтверждено.', 'error');
            } else {
                $stmt = $pdo->prepare('SELECT login FROM users WHERE id = ? LIMIT 1');
                $stmt->execute([$userId]);
                $login = $stmt->fetchColumn();
                if ($login === false) {
                    panel_flash_set('Пользователь не найден.', 'error');
                } else {
                    $hashes = panel_user_hashes($pdo, $userId);
                    // ON DELETE CASCADE убирает user_rev, задачи, заметки, тексты, файлы.
                    $pdo->prepare('DELETE FROM users WHERE id = ?')->execute([$userId]);
                    $gcPdo = db();
                    foreach ($hashes as $sha) {
                        gc_blob_if_unreferenced($gcPdo, $sha);
                    }
                    panel_flash_set('Пользователь «' . (string) $login . '» и его данные удалены.');
                }
            }
        } else {
            panel_flash_set('Неизвестное действие.', 'error');
        }
    } catch (PDOException $e) {
        error_log('[taskas] panel users PDO error: ' . $e->getMessage());
        panel_flash_set((string) $e->getCode() === '23000'
            ? 'Такой логин уже существует.'
            : 'Ошибка базы данных. Подробности — в error_log.', 'error');
    } catch (Throwable $e) {
        error_log('[taskas] panel users error: ' . $e->getMessage());
        panel_flash_set('Внутренняя ошибка. Подробности — в error_log.', 'error');
    }

    panel_redirect('users.php');
}

$users = $pdo->query(
    'SELECT u.id, u.login, u.is_admin, u.created_at,
            (SELECT COUNT(*) FROM tasks t WHERE t.user_id = u.id AND t.deleted = 0) AS tasks_count,
            (SELECT COUNT(*) FROM notes n WHERE n.user_id = u.id AND n.deleted = 0) AS notes_count,
            (SELECT COUNT(*) FROM files f WHERE f.user_id = u.id AND f.deleted = 0) AS files_count,
            (SELECT COALESCE(SUM(f.size), 0) FROM files f WHERE f.user_id = u.id AND f.deleted = 0) AS files_size
     FROM users u
     ORDER BY u.id ASC'
)->fetchAll();

$quota = (int) cfg('USER_QUOTA', 0);

panel_head('Пользователи', $me);
?>
<h1>Пользователи</h1>

<div class="card">
    <h2 style="margin-top:0">Новый пользователь</h2>
    <form method="post" action="users.php" class="row" autocomplete="off">
        <input type="hidden" name="csrf" value="<?= h(panel_csrf_token()) ?>">
        <input type="hidden" name="action" value="create">
        <div>
            <label for="login">Логин</label>
            <input type="text" id="login" name="login" required maxlength="64" pattern="[A-Za-z0-9_.@\-]{3,64}">
        </div>
        <div>
            <label for="password">Пароль</label>
            <input type="password" id="password" name="password" required minlength="6" maxlength="72">
        </div>
        <div>
            <label style="font-weight:400; display:flex; gap:6px; align-items:center; margin-top:22px">
                <input type="checkbox" name="is_admin" value="1" style="width:auto; max-width:none"> администратор
            </label>
        </div>
        <div><button type="submit">Создать</button></div>
    </form>
</div>

<?php if ($users === []): ?>
    <p class="muted">Пользователей пока нет.</p>
<?php else: ?>
<div class="table-scroll">
<table>
    <thead>
    <tr>
        <th class="num">ID</th>
        <th>Логин</th>
        <th class="num">Задачи</th>
        <th class="num">Заметки</th>
        <th class="num">Файлы</th>
        <th class="num">Объём</th>
        <th>Создан (UTC)</th>
        <th>Действия</th>
    </tr>
    </thead>
    <tbody>
    <?php foreach ($users as $u): ?>
        <?php $uid = (int) $u['id']; $isAdmin = (int) $u['is_admin'] === 1; $size = (int) $u['files_size']; ?>
        <tr>
            <td class="num"><?= $uid ?></td>
            <td>
                <?= h((string) $u['login']) ?>
                <?php if ($isAdmin): ?><span class="badge">admin</span><?php endif; ?>
                <?php if ($uid === $me['id']): ?><span class="muted small">(это вы)</span><?php endif; ?>
            </td>
            <td class="num"><?= (int) $u['tasks_count'] ?></td>
            <td class="num"><?= (int) $u['notes_count'] ?></td>
            <td class="num"><?= (int) $u['files_count'] ?></td>
            <td class="num">
                <?= h(panel_bytes($size)) ?>
                <?php if ($quota > 0): ?><div class="muted small"><?= (int) round($size * 100 / $quota) ?>%</div><?php endif; ?>
            </td>
            <td class="small"><?= h((string) $u['created_at']) ?></td>
            <td>
                <div class="actions">
                    <form method="post" action="users.php" autocomplete="off">
                        <input type="hidden" name="csrf" value="<?= h(panel_csrf_token()) ?>">
                        <input type="hidden" name="action" value="reset">
                        <input type="hidden" name="user_id" value="<?= $uid ?>">
                        <input type="password" name="new_password" placeholder="новый пароль" required minlength="6" maxlength="72"
                               style="max-width:150px">
                        <button type="submit" class="ghost">Сбросить пароль</button>
                    </form>
                    <?php if ($uid !== $me['id']): ?>
                    <form method="post" action="users.php">
                        <input type="hidden" name="csrf" value="<?= h(panel_csrf_token()) ?>">
                        <input type="hidden" name="action" value="toggle_admin">
                        <input type="hidden" name="user_id" value="<?= $uid ?>">
                        <input type="hidden" name="is_admin" value="<?= $isAdmin ? '0' : '1' ?>">
                        <button type="submit" class="ghost"><?= $isAdmin ? 'Снять admin' : 'Сделать admin' ?></button>
                    </form>
                    <form method="post" action="users.php" onsubmit="return confirm('Удалить пользователя и все его данные?');">
                        <input type="hidden" name="csrf" value="<?= h(panel_csrf_token()) ?>">
                        <input type="hidden" name="action" value="delete">
                        <input type="hidden" name="user_id" value="<?= $uid ?>">
                        <label class="small" style="font-weight:400; margin:0; display:flex; gap:6px; align-items:center">
                            <input type="checkbox" name="confirm" value="1" required style="width:auto; max-width:none"> подтвердить
                        </label>
                        <button type="submit" class="secondary">Удалить</button>
                    </form>
                    <?php endif; ?>
                </div>
            </td>
        </tr>
    <?php endforeach; ?>
    </tbody>
</table>
</div>
<?php endif; ?>

<p class="small muted" style="margin-top:14px">
    Удаление пользователя удаляет его задачи, заметки и записи о файлах (каскадно).
    Содержимое файлов на диске чистится, если на него не ссылается другой пользователь.
    Незавершённые загрузки удалённого пользователя исчезнут автоматически (старше суток).
</p>
<?php panel_foot(); ?>
