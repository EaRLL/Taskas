<?php

declare(strict_types=1);

require_once __DIR__ . '/db.php';
require_once __DIR__ . '/rev.php';
require_once __DIR__ . '/files.php';

/**
 * lib/retention.php — SRV-13: компакция надгробий.
 *
 * Надгробия (`deleted = 1`) нужны, чтобы другие устройства узнали об удалении.
 * Держать их вечно незачем: если запись удалена больше TOMBSTONE_RETENTION_DAYS
 * дней назад, сервер удаляет её физически (hard delete).
 *
 * Защита от «воскрешения»: перед удалением поднимается водяной знак
 * `user_rev.prune_before` (см. rev_set_prune_before). Клиент, который был офлайн
 * дольше срока, получит `reset_required` и перезагрузит данные целиком, вместо
 * того чтобы push'ем вернуть удалённую запись обратно.
 *
 * Для файлов после удаления строк вызывается gc_blob_if_unreferenced():
 * содержимое исчезает только если на sha256 не осталось ЖИВЫХ ссылок.
 */

/**
 * Удалить надгробия старше $days дней.
 *
 * @return array{tasks:int,note_folders:int,notes:int,note_texts:int,files:int,blobs:int,bytes:int,cutoff:string,disabled:bool,watermark_users:int}
 */
function prune_tombstones(PDO $pdo, int $days, int $limit = 500, bool $dryRun = false): array
{
    $result = [
        'tasks' => 0, 'note_folders' => 0, 'notes' => 0, 'note_texts' => 0, 'files' => 0,
        'blobs' => 0, 'bytes' => 0, 'cutoff' => '', 'disabled' => false, 'watermark_users' => 0,
    ];
    if ($days <= 0) {
        $result['disabled'] = true;
        return $result;
    }
    if ($limit < 1) {
        $limit = 1;
    }

    // Отсечка в UTC: updated_at надгробия = момент удаления.
    $cutoff = gmdate('Y-m-d H:i:s', time() - $days * 86_400);
    $result['cutoff'] = $cutoff;

    if ($dryRun) {
        $count = static function (PDO $pdo, string $table) use ($cutoff): int {
            $stmt = $pdo->prepare('SELECT COUNT(*) FROM ' . $table . ' WHERE deleted = 1 AND updated_at < ?');
            $stmt->execute([$cutoff]);
            return (int) $stmt->fetchColumn();
        };
        $result['tasks'] = $count($pdo, 'tasks');
        $result['note_folders'] = $count($pdo, 'note_folders');
        $result['notes'] = $count($pdo, 'notes');
        $result['files'] = $count($pdo, 'files');
        $stmt = $pdo->prepare(
            'SELECT COUNT(*) FROM note_texts t JOIN notes n '
            . 'ON n.user_id = t.user_id AND n.id = t.note_id '
            . 'WHERE n.deleted = 1 AND n.updated_at < ?'
        );
        $stmt->execute([$cutoff]);
        $result['note_texts'] = (int) $stmt->fetchColumn();

        // Сколько blob'ов освободится: только те, что ссылаются лишь на удаляемые строки.
        $sel = $pdo->prepare(
            'SELECT sha256, COUNT(*) AS cnt FROM files WHERE deleted = 1 AND updated_at < ? GROUP BY sha256'
        );
        $sel->execute([$cutoff]);
        $liveCnt = $pdo->prepare('SELECT COUNT(*) FROM files WHERE sha256 = ? AND deleted = 0');
        foreach ($sel->fetchAll() as $row) {
            $sha = (string) $row['sha256'];
            $liveCnt->execute([$sha]);
            if ((int) $liveCnt->fetchColumn() > 0) {
                continue;
            }
            $path = file_blob_path($sha);
            if (!is_file($path)) {
                continue;
            }
            $size = @filesize($path);
            $result['blobs']++;
            $result['bytes'] += $size === false ? 0 : (int) $size;
        }
        return $result;
    }

    // --- Реальное удаление ---
    $revByUser = []; // user_id => максимальная ревизия удалённых надгробий
    $blobShas = [];  // sha256 файлов, для которых нужен GC после commit

    // Задачи.
    $sel = $pdo->prepare(
        'SELECT user_id, id, rev FROM tasks WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $sel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $sel->bindValue(2, $limit, PDO::PARAM_INT);
    $sel->execute();
    $rows = $sel->fetchAll();
    if ($rows !== []) {
        db_tx(static function (PDO $pdo) use ($rows): void {
            foreach (array_chunk($rows, 200) as $chunk) {
                $ph = implode(',', array_fill(0, count($chunk), '(?, ?)'));
                $params = [];
                foreach ($chunk as $r) {
                    $params[] = $r['user_id'];
                    $params[] = $r['id'];
                }
                $pdo->prepare('DELETE FROM tasks WHERE (user_id, id) IN (' . $ph . ')')->execute($params);
            }
        });
        $result['tasks'] = count($rows);
        foreach ($rows as $r) {
            $uid = (int) $r['user_id'];
            $revByUser[$uid] = max($revByUser[$uid] ?? 0, (int) $r['rev']);
        }
    }

    // Папки заметок (сами заметки обрабатываются ниже).
    $sel = $pdo->prepare(
        'SELECT user_id, id, rev FROM note_folders WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $sel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $sel->bindValue(2, $limit, PDO::PARAM_INT);
    $sel->execute();
    $folderRows = $sel->fetchAll();
    if ($folderRows !== []) {
        db_tx(static function (PDO $pdo) use ($folderRows): void {
            foreach (array_chunk($folderRows, 200) as $chunk) {
                $ph = implode(',', array_fill(0, count($chunk), '(?, ?)'));
                $params = [];
                foreach ($chunk as $r) {
                    $params[] = $r['user_id'];
                    $params[] = $r['id'];
                }
                $pdo->prepare('DELETE FROM note_folders WHERE (user_id, id) IN (' . $ph . ')')->execute($params);
            }
        });
        $result['note_folders'] = count($folderRows);
        foreach ($folderRows as $r) {
            $uid = (int) $r['user_id'];
            $revByUser[$uid] = max($revByUser[$uid] ?? 0, (int) $r['rev']);
        }
    }

    // Заметки + их тексты.
    $sel = $pdo->prepare(
        'SELECT user_id, id, rev FROM notes WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $sel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $sel->bindValue(2, $limit, PDO::PARAM_INT);
    $sel->execute();
    $noteRows = $sel->fetchAll();
    if ($noteRows !== []) {
        $texts = 0;
        db_tx(static function (PDO $pdo) use ($noteRows, &$texts): void {
            foreach (array_chunk($noteRows, 200) as $chunk) {
                $ph = implode(',', array_fill(0, count($chunk), '(?, ?)'));
                $params = [];
                foreach ($chunk as $r) {
                    $params[] = $r['user_id'];
                    $params[] = $r['id'];
                }
                $del = $pdo->prepare('DELETE FROM note_texts WHERE (user_id, note_id) IN (' . $ph . ')');
                $del->execute($params);
                $texts += $del->rowCount();
                $pdo->prepare('DELETE FROM notes WHERE (user_id, id) IN (' . $ph . ')')->execute($params);
            }
        });
        $result['notes'] = count($noteRows);
        $result['note_texts'] = $texts;
        foreach ($noteRows as $r) {
            $uid = (int) $r['user_id'];
            $revByUser[$uid] = max($revByUser[$uid] ?? 0, (int) $r['rev']);
        }
    }

    // Файлы (строки), содержимое освобождаем после commit.
    $sel = $pdo->prepare(
        'SELECT user_id, id, rev, sha256 FROM files WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $sel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $sel->bindValue(2, $limit, PDO::PARAM_INT);
    $sel->execute();
    $fileRows = $sel->fetchAll();
    if ($fileRows !== []) {
        db_tx(static function (PDO $pdo) use ($fileRows): void {
            foreach (array_chunk($fileRows, 200) as $chunk) {
                $ph = implode(',', array_fill(0, count($chunk), '(?, ?)'));
                $params = [];
                foreach ($chunk as $r) {
                    $params[] = $r['user_id'];
                    $params[] = $r['id'];
                }
                $pdo->prepare('DELETE FROM files WHERE (user_id, id) IN (' . $ph . ')')->execute($params);
            }
        });
        $result['files'] = count($fileRows);
        foreach ($fileRows as $r) {
            $sha = (string) $r['sha256'];
            if (is_valid_sha256($sha)) {
                $blobShas[$sha] = true;
            }
            $uid = (int) $r['user_id'];
            $revByUser[$uid] = max($revByUser[$uid] ?? 0, (int) $r['rev']);
        }
    }

    // GC содержимого — только после commit и только если не осталось живых ссылок.
    foreach (array_keys($blobShas) as $sha) {
        $path = file_blob_path($sha);
        $sizeBefore = @filesize($path);
        gc_blob_if_unreferenced($pdo, $sha);
        if ($sizeBefore !== false && !is_file($path)) {
            $result['blobs']++;
            $result['bytes'] += (int) $sizeBefore;
        }
    }

    // SRV-13: водяной знак компакции — ПО КАЖДОМУ пользователю отдельно
    // (ревизии нумеруются в пределах пользователя). Клиент с base_rev ниже знака
    // получит reset_required и перезагрузит данные, а не воскресит удалённое.
    foreach ($revByUser as $uid => $rev) {
        rev_set_prune_before($pdo, $uid, $rev);
    }
    $result['watermark_users'] = count($revByUser);

    return $result;
}
