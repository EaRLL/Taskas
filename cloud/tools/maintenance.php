<?php

declare(strict_types=1);

/**
 * tools/maintenance.php — плановое обслуживание хранилища Taskas (SRV-03/SRV-04).
 *
 * Что делает:
 *   1. удаляет брошенные незавершённые загрузки (files/tmp/*.part, *.json);
 *   2. удаляет blob'ы из files/, на которые больше нет ссылок в БД
 *      (после soft-delete файлов и удаления пользователей).
 *
 * Запускать по cron от того же пользователя, под которым работает PHP-FPM
 * (иначе не будет прав на files/). Пример для /etc/cron.d/taskas-maintenance:
 *
 *     # m  h  dom mon dow user   command
 *     17   4  *   *   *   deploy /usr/bin/php /var/www/taskas/cloud/tools/maintenance.php >> /var/log/taskas-maintenance.log 2>&1
 *
 * Параметры (необязательно):
 *   --ttl=SECONDS    сколько живут незавершённые загрузки (по умолчанию 86400)
 *   --limit=N        порция обработки: blob'ов за прогон и строк ретеншена (по умолчанию 5000)
 *   --dry-run        ничего не удалять/не менять, только показать
 *   --retention-days=N   переопределить FILE_RETENTION_DAYS из config.php (0 = выключить)
 *   --tombstone-days=N   переопределить TOMBSTONE_RETENTION_DAYS (0 = выключить)
 *   --backfill-codes назначить короткие коды (short_code) живым файлам, у которых
 *                    код NULL (строки до миграции); без флага не выполняется
 *   --help
 *
 * Ретеншен файлов (FILE_RETENTION_DAYS) и компакция надгробий
 * (TOMBSTONE_RETENTION_DAYS, SRV-13) выполняются в каждом прогоне БЕЗ флагов —
 * значит cron подхватывает их автоматически.
 *
 * Код возврата: 0 — успех, 1 — часть файлов не удалось обработать, 2 — ошибка БД/конфига.
 *
 * ВАЖНО: файл не является веб-точкой входа (guard ниже + deny в .htaccess/nginx).
 */

if (PHP_SAPI !== 'cli') {
    http_response_code(404);
    header('Content-Type: text/plain; charset=utf-8');
    echo 'Not found';
    exit;
}

require_once dirname(__DIR__) . '/lib/files.php';
require_once dirname(__DIR__) . '/lib/retention.php';

$ttl = 86_400;
$limit = 5_000;
$dryRun = false;
$backfillCodes = false;
$retentionOverride = null;
$tombstoneOverride = null;

foreach (array_slice($argv ?? [], 1) as $arg) {
    if ($arg === '--help' || $arg === '-h') {
        echo "usage: php maintenance.php [--ttl=SECONDS] [--limit=N] [--dry-run] "
            . "[--retention-days=N] [--tombstone-days=N] [--backfill-codes]\n";
        exit(0);
    }
    if ($arg === '--dry-run') {
        $dryRun = true;
        continue;
    }
    if ($arg === '--backfill-codes') {
        $backfillCodes = true;
        continue;
    }
    if (str_starts_with($arg, '--retention-days=')) {
        // strlen('--retention-days=') === 17
        $retentionOverride = max(0, (int) substr($arg, 17));
        continue;
    }
    if (str_starts_with($arg, '--tombstone-days=')) {
        // strlen('--tombstone-days=') === 17
        $tombstoneOverride = max(0, (int) substr($arg, 17));
        continue;
    }
    if (str_starts_with($arg, '--ttl=')) {
        $ttl = max(60, (int) substr($arg, 6));
        continue;
    }
    if (str_starts_with($arg, '--limit=')) {
        $limit = max(1, (int) substr($arg, 8));
        continue;
    }
    fwrite(STDERR, "maintenance: unknown argument: {$arg}\n");
    exit(2);
}

try {
    $pdo = db();
} catch (Throwable $e) {
    fwrite(STDERR, 'maintenance: cannot connect to database: ' . $e->getMessage() . "\n");
    exit(2);
}

$started = microtime(true);
echo 'taskas maintenance: started ', gmdate('Y-m-d\TH:i:s\Z'), $dryRun ? ' (dry-run)' : '', "\n";

try {
    $tmpBefore = upload_tmp_bytes();
    if ($dryRun) {
        echo sprintf("uploads: tmp=%d bytes (dry-run, nothing removed)\n", $tmpBefore);
    } else {
        cleanup_stale_uploads($ttl);
        $tmpAfter = upload_tmp_bytes();
        echo sprintf("uploads: tmp %d -> %d bytes (ttl %ds)\n", $tmpBefore, $tmpAfter, $ttl);
    }
} catch (Throwable $e) {
    fwrite(STDERR, 'maintenance: upload cleanup failed: ' . $e->getMessage() . "\n");
}

// Ретеншен: физическое удаление файлов старше FILE_RETENTION_DAYS (по умолчанию 90, 0 — выкл.).
// Выполняется в каждом прогоне без флагов → cron подхватывает автоматически.
try {
    $retentionDays = $retentionOverride ?? (int) cfg('FILE_RETENTION_DAYS', 90);
    $pr = purge_expired_files($pdo, $retentionDays, $limit, $dryRun);
    if ($pr['disabled']) {
        echo "retention: disabled (FILE_RETENTION_DAYS=0)\n";
    } elseif ($dryRun) {
        echo sprintf(
            "retention: would purge rows=%d blobs=%d bytes=%d (days=%d, cutoff=%s)\n",
            $pr['candidates'],
            $pr['blobs'],
            $pr['bytes'],
            $retentionDays,
            $pr['cutoff']
        );
    } else {
        echo sprintf(
            "retention: purged rows=%d blobs=%d bytes=%d (days=%d, cutoff=%s, candidates=%d)\n",
            $pr['rows'],
            $pr['blobs'],
            $pr['bytes'],
            $retentionDays,
            $pr['cutoff'],
            $pr['candidates']
        );
    }
} catch (Throwable $e) {
    fwrite(STDERR, 'maintenance: retention failed: ' . $e->getMessage() . "\n");
    exit(2);
}

// SRV-13: компакция надгробий — физическое удаление записей, удалённых больше
// TOMBSTONE_RETENTION_DAYS назад (tasks/notes/note_texts/files, deleted = 1).
// Тоже без флагов в каждом прогоне; защита от «воскрешения» — prune_before в user_rev.
try {
    $tombDays = $tombstoneOverride ?? (int) cfg('TOMBSTONE_RETENTION_DAYS', 90);
    $tp = prune_tombstones($pdo, $tombDays, $limit, $dryRun);
    if ($tp['disabled']) {
        echo "tombstones: disabled (TOMBSTONE_RETENTION_DAYS=0)\n";
    } elseif ($dryRun) {
        echo sprintf(
            "tombstones: would prune tasks=%d note_folders=%d notes=%d note_texts=%d files=%d blobs=%d bytes=%d (days=%d, cutoff=%s)\n",
            $tp['tasks'],
            $tp['note_folders'],
            $tp['notes'],
            $tp['note_texts'],
            $tp['files'],
            $tp['blobs'],
            $tp['bytes'],
            $tombDays,
            $tp['cutoff']
        );
    } else {
        echo sprintf(
            "tombstones: pruned tasks=%d note_folders=%d notes=%d note_texts=%d files=%d blobs=%d bytes=%d (days=%d, cutoff=%s, watermark_users=%d)\n",
            $tp['tasks'],
            $tp['note_folders'],
            $tp['notes'],
            $tp['note_texts'],
            $tp['files'],
            $tp['blobs'],
            $tp['bytes'],
            $tombDays,
            $tp['cutoff'],
            $tp['watermark_users']
        );
    }
} catch (Throwable $e) {
    fwrite(STDERR, 'maintenance: tombstone prune failed: ' . $e->getMessage() . "\n");
    exit(2);
}

try {
    if ($dryRun) {
        $root = files_root();
        $entries = @scandir($root);
        if ($entries === false) {
            throw new RuntimeException('cannot scan files dir');
        }
        $orphans = 0;
        $bytes = 0;
        $checked = 0;
        foreach ($entries as $name) {
            if ($checked >= $limit) {
                break;
            }
            if ($name === '.' || $name === '..' || $name === 'tmp' || !is_valid_sha256($name)) {
                continue;
            }
            $checked++;
            $path = $root . '/' . $name;
            if (!is_file($path)) {
                continue;
            }
            if (blob_is_referenced($pdo, $name)) {
                continue;
            }
            $size = @filesize($path);
            $orphans++;
            $bytes += $size === false ? 0 : (int) $size;
        }
        echo sprintf("blobs: would delete=%d bytes=%d (checked %d)\n", $orphans, $bytes, $checked);
    } else {
        $gc = gc_orphan_blobs($pdo, $limit);
        echo sprintf(
            "blobs: deleted=%d kept=%d failed=%d bytes=%d\n",
            $gc['deleted'],
            $gc['kept'],
            $gc['failed'],
            $gc['bytes']
        );
        $exitCode = $gc['failed'] > 0 ? 1 : 0;
    }
} catch (Throwable $e) {
    fwrite(STDERR, 'maintenance: blob gc failed: ' . $e->getMessage() . "\n");
    exit(2);
}

// Разовое назначение коротких кодов старым строкам (short_code IS NULL).
if ($backfillCodes) {
    try {
        $bf = backfill_short_codes($pdo, $limit, $dryRun);
        if ($dryRun) {
            echo sprintf("short codes: candidates=%d (dry-run, ничего не меняли)\n", $bf['candidates']);
        } else {
            echo sprintf(
                "short codes: assigned=%d failed=%d (candidates=%d)\n",
                $bf['assigned'],
                $bf['failed'],
                $bf['candidates']
            );
            if ($bf['failed'] > 0 && ($exitCode ?? 0) === 0) {
                $exitCode = 1;
            }
        }
    } catch (Throwable $e) {
        fwrite(STDERR, 'maintenance: short-code backfill failed: ' . $e->getMessage() . "\n");
        exit(2);
    }
}

echo sprintf("done in %.2fs\n", microtime(true) - $started);
exit($exitCode ?? 0);
