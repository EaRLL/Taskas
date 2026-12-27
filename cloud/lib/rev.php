<?php

declare(strict_types=1);

/**
 * lib/rev.php — счётчик ревизий пользователя.
 *
 * Ревизии монотонны и уникальны в пределах пользователя (глобально для всех
 * сущностей). Любое изменение обязано получить новую ревизию через next_rev()
 * или allocate_revs() внутри транзакции: строка user_rev блокируется
 * (SELECT ... FOR UPDATE), поэтому записи одного пользователя сериализуются.
 */

/**
 * Заблокировать счётчик и вернуть следующую ревизию (без увеличения).
 * Вызывать только внутри транзакции.
 *
 * Первая строка создаётся идемпотентно: два одновременных первых запроса
 * одного пользователя (например, Windows и Android после ручного INSERT в
 * users, где user_rev ещё нет) иначе конкурируют за вставку и один из них
 * получает deadlock или duplicate key.
 */
function rev_lock_next(PDO $pdo, int $userId): int
{
    if (!$pdo->inTransaction()) {
        throw new LogicException('rev_lock_next() must be called inside a transaction');
    }

    // INSERT IGNORE гарантирует существование строки без гонки; блокировку
    // берём перечитыванием. Пользователь существует (FK не даст создать зря).
    $pdo->prepare('INSERT IGNORE INTO user_rev (user_id, next_rev) VALUES (?, 1)')->execute([$userId]);

    $stmt = $pdo->prepare('SELECT next_rev FROM user_rev WHERE user_id = ? FOR UPDATE');
    $stmt->execute([$userId]);
    $value = $stmt->fetchColumn();

    return $value === false ? 1 : (int) $value;
}

/**
 * Выдать одну новую ревизию (транзакционно).
 */
function next_rev(PDO $pdo, int $userId): int
{
    return allocate_revs($pdo, $userId, 1);
}

/**
 * Выдать $count последовательных ревизий одним заходом (транзакционно).
 * Возвращает первую из них.
 */
function allocate_revs(PDO $pdo, int $userId, int $count): int
{
    if ($count < 1) {
        throw new InvalidArgumentException('count must be >= 1');
    }

    $start = rev_lock_next($pdo, $userId);
    $pdo->prepare('UPDATE user_rev SET next_rev = ? WHERE user_id = ?')
        ->execute([$start + $count, $userId]);
    return $start;
}

/** Создать счётчик ревизий для нового пользователя (в транзакции). */
function create_user_rev(PDO $pdo, int $userId): void
{
    $pdo->prepare('INSERT INTO user_rev (user_id, next_rev) VALUES (?, 1)')
        ->execute([$userId]);
}

/**
 * Водяной знак компакции надгробий.
 *
 * Когда сервер физически удаляет старые надгробия (tasks/notes/files с deleted=1),
 * клиент, который был офлайн дольше срока ретеншена, о них уже не узнает и мог бы
 * «воскресить» удалённые записи повторным push. Поэтому перед удалением сервер
 * запоминает максимальную ревизию удалённых надгробий: клиент с base_rev ниже
 * этого знака получает reset_required=true и делает полную перезагрузку данных.
 *
 * 0 — компакция ещё не выполнялась (обычное состояние).
 */
function rev_prune_before(PDO $pdo, int $userId): int
{
    $stmt = $pdo->prepare('SELECT prune_before FROM user_rev WHERE user_id = ? LIMIT 1');
    $stmt->execute([$userId]);
    $value = $stmt->fetchColumn();
    return $value === false ? 0 : (int) $value;
}

/**
 * Поднять водяной знак компакции до $rev (никогда не уменьшается).
 *
 * Вызывать ТОЛЬКО внутри транзакции, в которой удаляются надгробия: иначе сбой
 * между удалением строк и этим UPDATE оставит физически удалённые данные без
 * знака (C3-02), и офлайн-клиент сможет «воскресить» их повторным push.
 */
function rev_set_prune_before(PDO $pdo, int $userId, int $rev): void
{
    if (!$pdo->inTransaction()) {
        throw new LogicException('rev_set_prune_before() must be called inside a transaction');
    }
    $pdo->prepare('UPDATE user_rev SET prune_before = GREATEST(prune_before, ?) WHERE user_id = ?')
        ->execute([$rev, $userId]);
}
