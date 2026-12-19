<?php

declare(strict_types=1);

require_once __DIR__ . '/db.php';
require_once __DIR__ . '/rev.php';
require_once __DIR__ . '/files.php';

/**
 * lib/retention.php — компакция надгробий.
 *
 * Надгробия (`deleted = 1`) нужны, чтобы другие устройства узнали об удалении.
 * Держать их вечно незачем: если запись удалена больше TOMBSTONE_RETENTION_DAYS
 * дней назад, сервер удаляет её физически (hard delete).
 *
 * Защита от «воскрешения»: удаление строк пользователя и подъём водяного знака
 * `user_rev.prune_before` выполняются в ОДНОЙ транзакции (см. rev_set_prune_before).
 * Клиент, который был офлайн дольше срока, получит `reset_required` и
 * перезагрузит данные целиком, вместо того чтобы push'ем вернуть удалённую запись.
 *
 * Каждая строка удаляется условным DELETE с перепроверкой `deleted = 1`,
 * `updated_at < cutoff` и `rev`: если sync успел восстановить запись (deleted 1→0),
 * дедуп/повторная загрузка продлила `updated_at` или ревизия изменилась, строка
 * не трогается (rowCount = 0) и остаётся до следующего прогона.
 *
 * Для файлов после commit вызывается gc_blob_if_unreferenced(): содержимое
 * исчезает только если на sha256 не осталось ЖИВЫХ ссылок.
 */

/**
 * Удалить надгробия старше $days дней.
 *
 * @return array{tasks:int,note_folders:int,notes:int,note_texts:int,canvases:int,files:int,blobs:int,bytes:int,cutoff:string,disabled:bool,watermark_users:int}
 */
function prune_tombstones(PDO $pdo, int $days, int $limit = 500, bool $dryRun = false): array
{
    $result = [
        'tasks' => 0, 'note_folders' => 0, 'notes' => 0, 'note_texts' => 0, 'canvases' => 0, 'files' => 0,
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
        $result['canvases'] = $count($pdo, 'canvases');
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
    // Кандидаты выбираются с LIMIT (как раньше), но удаляются и коммитятся
    // по пользователям: для каждого — одна транзакция «удаления + prune_before».
    $tasksSel = $pdo->prepare(
        'SELECT user_id, id, rev FROM tasks WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $tasksSel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $tasksSel->bindValue(2, $limit, PDO::PARAM_INT);
    $tasksSel->execute();
    $taskRows = $tasksSel->fetchAll();

    $foldersSel = $pdo->prepare(
        'SELECT user_id, id, rev FROM note_folders WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $foldersSel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $foldersSel->bindValue(2, $limit, PDO::PARAM_INT);
    $foldersSel->execute();
    $folderRows = $foldersSel->fetchAll();

    $notesSel = $pdo->prepare(
        'SELECT user_id, id, rev FROM notes WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $notesSel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $notesSel->bindValue(2, $limit, PDO::PARAM_INT);
    $notesSel->execute();
    $noteRows = $notesSel->fetchAll();

    $canvasesSel = $pdo->prepare(
        'SELECT user_id, id, rev FROM canvases WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $canvasesSel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $canvasesSel->bindValue(2, $limit, PDO::PARAM_INT);
    $canvasesSel->execute();
    $canvasRows = $canvasesSel->fetchAll();

    $filesSel = $pdo->prepare(
        'SELECT user_id, id, rev, sha256 FROM files WHERE deleted = 1 AND updated_at < ? ORDER BY rev ASC LIMIT ?'
    );
    $filesSel->bindValue(1, $cutoff, PDO::PARAM_STR);
    $filesSel->bindValue(2, $limit, PDO::PARAM_INT);
    $filesSel->execute();
    $fileRows = $filesSel->fetchAll();

    /** @var array<int,array{tasks:list<array<string,mixed>>,note_folders:list<array<string,mixed>>,notes:list<array<string,mixed>>,canvases:list<array<string,mixed>>,files:list<array<string,mixed>>}> $byUser */
    $byUser = [];
    foreach ($taskRows as $row) {
        $byUser[(int) $row['user_id']]['tasks'][] = $row;
    }
    foreach ($folderRows as $row) {
        $byUser[(int) $row['user_id']]['note_folders'][] = $row;
    }
    foreach ($noteRows as $row) {
        $byUser[(int) $row['user_id']]['notes'][] = $row;
    }
    foreach ($canvasRows as $row) {
        $byUser[(int) $row['user_id']]['canvases'][] = $row;
    }
    foreach ($fileRows as $row) {
        $byUser[(int) $row['user_id']]['files'][] = $row;
    }

    foreach ($byUser as $uid => $group) {
        $userBlobShas = [];
        $counts = db_tx(static function (PDO $pdo) use ($uid, $group, $cutoff, &$userBlobShas): array {
            // Порядок блокировок: сначала user_rev, затем строки таблиц —
            // так retention сериализуется с sync/commit/prepare и не удаляет
            // строку, которую параллельно восстановили или обновили.
            rev_lock_next($pdo, $uid);

            $counts = ['tasks' => 0, 'note_folders' => 0, 'notes' => 0, 'note_texts' => 0, 'canvases' => 0, 'files' => 0];
            $maxRev = 0;

            $delTask = $pdo->prepare(
                'DELETE FROM tasks WHERE user_id = ? AND id = ? AND deleted = 1 AND updated_at < ? AND rev = ?'
            );
            foreach ($group['tasks'] ?? [] as $row) {
                $delTask->execute([$uid, (string) $row['id'], $cutoff, (int) $row['rev']]);
                if ($delTask->rowCount() === 1) {
                    $counts['tasks']++;
                    $maxRev = max($maxRev, (int) $row['rev']);
                }
            }

            $delFolder = $pdo->prepare(
                'DELETE FROM note_folders WHERE user_id = ? AND id = ? AND deleted = 1 AND updated_at < ? AND rev = ?'
            );
            foreach ($group['note_folders'] ?? [] as $row) {
                $delFolder->execute([$uid, (string) $row['id'], $cutoff, (int) $row['rev']]);
                if ($delFolder->rowCount() === 1) {
                    $counts['note_folders']++;
                    $maxRev = max($maxRev, (int) $row['rev']);
                }
            }

            // Заметку удаляем только если она всё ещё надгробие; тексты — только
            // у фактически удалённой заметки.
            $delNote = $pdo->prepare(
                'DELETE FROM notes WHERE user_id = ? AND id = ? AND deleted = 1 AND updated_at < ? AND rev = ?'
            );
            $delText = $pdo->prepare('DELETE FROM note_texts WHERE user_id = ? AND note_id = ?');
            foreach ($group['notes'] ?? [] as $row) {
                $delNote->execute([$uid, (string) $row['id'], $cutoff, (int) $row['rev']]);
                if ($delNote->rowCount() !== 1) {
                    continue;
                }
                $counts['notes']++;
                $maxRev = max($maxRev, (int) $row['rev']);
                $delText->execute([$uid, (string) $row['id']]);
                $counts['note_texts'] += $delText->rowCount();
            }

            $delCanvas = $pdo->prepare(
                'DELETE FROM canvases WHERE user_id = ? AND id = ? AND deleted = 1 AND updated_at < ? AND rev = ?'
            );
            foreach ($group['canvases'] ?? [] as $row) {
                $delCanvas->execute([$uid, (string) $row['id'], $cutoff, (int) $row['rev']]);
                if ($delCanvas->rowCount() === 1) {
                    $counts['canvases']++;
                    $maxRev = max($maxRev, (int) $row['rev']);
                }
            }

            $delFile = $pdo->prepare(
                'DELETE FROM files WHERE user_id = ? AND id = ? AND deleted = 1 AND updated_at < ? AND rev = ?'
            );
            foreach ($group['files'] ?? [] as $row) {
                $delFile->execute([$uid, (string) $row['id'], $cutoff, (int) $row['rev']]);
                if ($delFile->rowCount() !== 1) {
                    continue;
                }
                $counts['files']++;
                $maxRev = max($maxRev, (int) $row['rev']);
                $sha = (string) ($row['sha256'] ?? '');
                if (is_valid_sha256($sha)) {
                    $userBlobShas[$sha] = true;
                }
            }

            if ($maxRev > 0) {
                // Watermark — в той же транзакции: сбой откатит и удаления,
                // и подъём prune_before (C3-02).
                rev_set_prune_before($pdo, $uid, $maxRev);
            }

            return $counts + ['watermark' => $maxRev > 0 ? 1 : 0];
        });

        $result['tasks'] += $counts['tasks'];
        $result['note_folders'] += $counts['note_folders'];
        $result['notes'] += $counts['notes'];
        $result['note_texts'] += $counts['note_texts'];
        $result['canvases'] += $counts['canvases'];
        $result['files'] += $counts['files'];
        $result['watermark_users'] += $counts['watermark'];

        // GC — строго после commit этого пользователя; gc_blob_if_unreferenced
        // повторно проверяет живые ссылки под своей транзакцией. Даже если
        // следующий пользователь упадёт, уже удалённые blob'ы не останутся.
        foreach (array_keys($userBlobShas) as $sha) {
            $path = file_blob_path($sha);
            $sizeBefore = @filesize($path);
            gc_blob_if_unreferenced($pdo, $sha);
            if ($sizeBefore !== false && !is_file($path)) {
                $result['blobs']++;
                $result['bytes'] += (int) $sizeBefore;
            }
        }
    }

    return $result;
}
