<?php

declare(strict_types=1);

/**
 * panel/index.php — кабинет: личная статистика пользователя;
 * для администратора — ещё и сводка по серверу и ссылка на управление пользователями.
 */

require_once __DIR__ . '/layout.php';

$user = panel_require_login();

try {
    $pdo = db();
} catch (Throwable $e) {
    error_log('[taskas] panel index db error: ' . $e->getMessage());
    panel_head('Кабинет', $user);
    echo '<h1>Кабинет</h1><div class="flash error">База данных недоступна. Подробности — в error_log сервера.</div>';
    panel_foot();
    exit;
}

/** Одно число. */
function panel_scalar(PDO $pdo, string $sql, array $params = []): int
{
    $stmt = $pdo->prepare($sql);
    $stmt->execute($params);
    $value = $stmt->fetchColumn();
    return $value === false ? 0 : (int) $value;
}

$uid = $user['id'];

// --- Личная статистика ---
$tasksActive = panel_scalar($pdo, 'SELECT COUNT(*) FROM tasks WHERE user_id = ? AND deleted = 0 AND state <> 2', [$uid]);
$tasksDone = panel_scalar($pdo, 'SELECT COUNT(*) FROM tasks WHERE user_id = ? AND deleted = 0 AND state = 2', [$uid]);
$tasksDeleted = panel_scalar($pdo, 'SELECT COUNT(*) FROM tasks WHERE user_id = ? AND deleted <> 0', [$uid]);
$notesActive = panel_scalar($pdo, 'SELECT COUNT(*) FROM notes WHERE user_id = ? AND deleted = 0', [$uid]);
$notesDeleted = panel_scalar($pdo, 'SELECT COUNT(*) FROM notes WHERE user_id = ? AND deleted <> 0', [$uid]);
$noteTexts = panel_scalar($pdo, 'SELECT COUNT(*) FROM note_texts WHERE user_id = ?', [$uid]);
$filesActive = panel_scalar($pdo, 'SELECT COUNT(*) FROM files WHERE user_id = ? AND deleted = 0', [$uid]);
$filesDeleted = panel_scalar($pdo, 'SELECT COUNT(*) FROM files WHERE user_id = ? AND deleted <> 0', [$uid]);
$filesSize = panel_scalar($pdo, 'SELECT COALESCE(SUM(size), 0) FROM files WHERE user_id = ? AND deleted = 0', [$uid]);
$nextRev = panel_scalar($pdo, 'SELECT next_rev FROM user_rev WHERE user_id = ?', [$uid]);
$headRev = max(0, $nextRev - 1);

$actStmt = $pdo->prepare(
    'SELECT COALESCE(MAX(ts), "") FROM ('
    . 'SELECT MAX(updated_at) AS ts FROM tasks WHERE user_id = ? '
    . 'UNION ALL SELECT MAX(updated_at) FROM notes WHERE user_id = ? '
    . 'UNION ALL SELECT MAX(updated_at) FROM files WHERE user_id = ?'
    . ') AS t'
);
$actStmt->execute([$uid, $uid, $uid]);
$lastActivity = (string) $actStmt->fetchColumn();

$cStmt = $pdo->prepare('SELECT created_at FROM users WHERE id = ? LIMIT 1');
$cStmt->execute([$uid]);
$createdAt = (string) $cStmt->fetchColumn();

$quota = (int) cfg('USER_QUOTA', 0);
$quotaPercent = $quota > 0 ? min(100, (int) round($filesSize * 100 / $quota)) : 0;

// --- Мои файлы (для скачивания через /panel/download.php) ---
$myFilesStmt = $pdo->prepare(
    'SELECT id, name, size, short_code, created_at, updated_at FROM files '
    . 'WHERE user_id = ? AND deleted = 0 ORDER BY created_at DESC LIMIT 100'
);
$myFilesStmt->execute([$uid]);
$myFiles = $myFilesStmt->fetchAll();

// --- Сводка для администратора ---
$admin = null;
if ($user['is_admin']) {
    $admin = [
        'users' => panel_scalar($pdo, 'SELECT COUNT(*) FROM users'),
        'tasks_live' => panel_scalar($pdo, 'SELECT COUNT(*) FROM tasks WHERE deleted = 0'),
        'tasks_deleted' => panel_scalar($pdo, 'SELECT COUNT(*) FROM tasks WHERE deleted <> 0'),
        'notes_live' => panel_scalar($pdo, 'SELECT COUNT(*) FROM notes WHERE deleted = 0'),
        'notes_deleted' => panel_scalar($pdo, 'SELECT COUNT(*) FROM notes WHERE deleted <> 0'),
        'files_live' => panel_scalar($pdo, 'SELECT COUNT(*) FROM files WHERE deleted = 0'),
        'files_size' => panel_scalar($pdo, 'SELECT COALESCE(SUM(size), 0) FROM files WHERE deleted = 0'),
        'mysql' => (string) $pdo->query('SELECT VERSION()')->fetchColumn(),
        'php' => PHP_VERSION,
        'db_size' => panel_scalar($pdo,
            'SELECT COALESCE(SUM(DATA_LENGTH + INDEX_LENGTH), 0) FROM information_schema.tables WHERE TABLE_SCHEMA = DATABASE()'),
        'disk_free' => (int) @disk_free_space('/'),
        'disk_total' => (int) @disk_total_space('/'),
        'retention' => (int) cfg('FILE_RETENTION_DAYS', 90),
        'tombstones' => (int) cfg('TOMBSTONE_RETENTION_DAYS', 90),
    ];
}

panel_head('Кабинет', $user);
?>
<h1>Кабинет<?= $user['is_admin'] ? ' <span class="badge">администратор</span>' : '' ?></h1>

<div class="grid">
    <div class="stat"><div class="label">Логин</div><div class="value" style="font-size:18px"><?= h($user['login']) ?></div></div>
    <div class="stat"><div class="label">Ревизия</div><div class="value"><?= $headRev ?></div></div>
    <div class="stat"><div class="label">Последняя активность (UTC)</div><div class="value" style="font-size:16px"><?= h($lastActivity !== '' ? $lastActivity : '—') ?></div></div>
    <div class="stat"><div class="label">Учётная запись с (UTC)</div><div class="value" style="font-size:16px"><?= h($createdAt !== '' ? $createdAt : '—') ?></div></div>
</div>

<h2>Мои данные</h2>
<div class="grid">
    <div class="stat"><div class="label">Задачи</div>
        <div class="value"><?= $tasksActive + $tasksDone ?></div>
        <div class="small muted">активных <?= $tasksActive ?> · выполнено <?= $tasksDone ?> · удалено <?= $tasksDeleted ?></div>
    </div>
    <div class="stat"><div class="label">Заметки</div>
        <div class="value"><?= $notesActive ?></div>
        <div class="small muted">удалено <?= $notesDeleted ?> · текстов <?= $noteTexts ?></div>
    </div>
    <div class="stat"><div class="label">Файлы</div>
        <div class="value"><?= $filesActive ?></div>
        <div class="small muted">удалено <?= $filesDeleted ?> · <?= h(panel_bytes($filesSize)) ?><?php if ($quota > 0): ?> из <?= h(panel_bytes($quota)) ?> (<?= $quotaPercent ?>%)<?php endif; ?></div>
        <?php if ($quota > 0): ?><div class="bar"><span style="width:<?= $quotaPercent ?>%"></span></div><?php endif; ?>
    </div>
</div>

<p class="small muted" style="margin-top:14px">
    Файлы принимаются и скачиваются в приложении Taskas по 4-значному коду.
    Удалённые данные хранятся на сервере ограниченное время (ретеншен), после чего удаляются безвозвратно.
</p>

<h2>Мои файлы</h2>
<?php if ($myFiles === []): ?>
    <p class="muted">Файлов пока нет — они появятся здесь после загрузки в приложении.</p>
<?php else: ?>
<div class="table-scroll">
<table>
    <thead>
    <tr>
        <th>Имя</th>
        <th class="num">Код</th>
        <th class="num">Размер</th>
        <th>Загружен (UTC)</th>
        <th></th>
    </tr>
    </thead>
    <tbody>
    <?php foreach ($myFiles as $file): ?>
        <?php
        // Код — 4 цифры, ведущие нули значимы; ссылка ЧПУ: /panel/download/NNNN.
        $fileCode = $file['short_code'] === null ? '' : str_pad((string) $file['short_code'], 4, '0', STR_PAD_LEFT);
        ?>
        <tr>
            <td><?= h((string) $file['name']) ?></td>
            <td class="num">
                <?php if ($fileCode !== ''): ?><strong><?= h($fileCode) ?></strong><?php else: ?><span class="muted">—</span><?php endif; ?>
            </td>
            <td class="num"><?= h(panel_bytes((int) $file['size'])) ?></td>
            <td class="small"><?= h((string) $file['created_at']) ?></td>
            <td>
                <?php if ($fileCode !== ''): ?>
                    <a class="button" href="<?= h(panel_url('download/' . $fileCode)) ?>">Скачать</a>
                <?php else: ?><span class="muted small">код не назначен</span><?php endif; ?>
            </td>
        </tr>
    <?php endforeach; ?>
    </tbody>
</table>
</div>
<p class="small muted">Показаны до 100 последних файлов. Скачивание доступно только вам и только через панель.</p>
<?php endif; ?>

<?php if ($admin !== null): ?>
<h2>Сервер</h2>
<div class="grid">
    <div class="stat"><div class="label">Пользователей</div><div class="value"><?= $admin['users'] ?></div></div>
    <div class="stat"><div class="label">Задачи (активные / удалённые)</div><div class="value" style="font-size:18px"><?= $admin['tasks_live'] ?> / <?= $admin['tasks_deleted'] ?></div></div>
    <div class="stat"><div class="label">Заметки (активные / удалённые)</div><div class="value" style="font-size:18px"><?= $admin['notes_live'] ?> / <?= $admin['notes_deleted'] ?></div></div>
    <div class="stat"><div class="label">Файлы (активные)</div><div class="value" style="font-size:18px"><?= $admin['files_live'] ?> · <?= h(panel_bytes($admin['files_size'])) ?></div></div>
    <div class="stat"><div class="label">База данных</div><div class="value" style="font-size:18px"><?= h(panel_bytes($admin['db_size'])) ?></div><div class="small muted">MySQL <?= h($admin['mysql']) ?></div></div>
    <div class="stat"><div class="label">Диск</div><div class="value" style="font-size:18px"><?= h(panel_bytes($admin['disk_free'])) ?></div><div class="small muted">свободно из <?= h(panel_bytes($admin['disk_total'])) ?></div></div>
    <div class="stat"><div class="label">PHP</div><div class="value" style="font-size:18px"><?= h($admin['php']) ?></div></div>
    <div class="stat"><div class="label">Обслуживание</div><div class="value" style="font-size:16px">cron, 04:17</div><div class="small muted">файлы — <?= $admin['retention'] ?> дн. · надгробия — <?= $admin['tombstones'] ?> дн.</div></div>
</div>

<div class="card" style="margin-top:16px">
    <h2 style="margin-top:0">Пользователи</h2>
    <p class="muted small">Создание, сброс пароля, права администратора и удаление — на странице «Пользователи».</p>
    <p><a class="button" href="users.php">Открыть управление пользователями</a></p>
</div>
<?php endif; ?>
<?php panel_foot(); ?>
