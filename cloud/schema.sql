-- =============================================================
-- Taskas Server — схема БД (MySQL 8.0, InnoDB, utf8mb4)
-- =============================================================
-- Импорт:
--   mysql -u root -p -e "CREATE DATABASE taskas CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
--   mysql -u root -p taskas < schema.sql
-- Повторный импорт безопасен (CREATE TABLE IF NOT EXISTS).
-- =============================================================

SET NAMES utf8mb4;

-- ---------- Пользователи ----------
CREATE TABLE IF NOT EXISTS users (
    id          INT UNSIGNED    NOT NULL AUTO_INCREMENT,
    login       VARCHAR(64)     NOT NULL,
    pass_hash   VARCHAR(255)    NOT NULL,
    is_admin    TINYINT         NOT NULL DEFAULT 0,
    created_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uq_users_login (login)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Счётчик ревизий пользователя ----------
-- next_rev — следующая выдаваемая ревизия. head_rev = next_rev - 1.
-- prune_before — водяной знак компакции надгробий. Если клиент присылает
-- base_rev < prune_before, он был офлайн дольше срока хранения надгробий и должен
-- перезагрузить данные целиком (reset_required), иначе вернул бы удалённое.
CREATE TABLE IF NOT EXISTS user_rev (
    user_id      INT UNSIGNED    NOT NULL,
    next_rev     BIGINT UNSIGNED NOT NULL DEFAULT 1,
    prune_before BIGINT UNSIGNED NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id),
    CONSTRAINT fk_user_rev_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Счётчик неудачных входов в панель (/panel/) ----------
-- Ключ — пара (хэш логина, IP). После PANEL_MAX_FAILURES попыток вход блокируется.
CREATE TABLE IF NOT EXISTS auth_throttle (
    login_hash   CHAR(64)        NOT NULL,
    ip           VARCHAR(45)     NOT NULL,
    failures     INT UNSIGNED    NOT NULL DEFAULT 0,
    locked_until DATETIME        NULL DEFAULT NULL,
    updated_at   DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (login_hash, ip)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Задачи ----------
CREATE TABLE IF NOT EXISTS tasks (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL,
    text        MEDIUMTEXT      NOT NULL,
    state       TINYINT         NOT NULL DEFAULT 1,
    was_red     TINYINT         NOT NULL DEFAULT 0,
    has_due     TINYINT         NOT NULL DEFAULT 0,
    due_date    DATE            NULL DEFAULT NULL,
    priority    TINYINT         NOT NULL DEFAULT -1,
    extra1      VARCHAR(255)    NOT NULL DEFAULT '',
    extra2      VARCHAR(255)    NOT NULL DEFAULT '',
    extra3      VARCHAR(255)    NOT NULL DEFAULT '',
    extra4      VARCHAR(255)    NOT NULL DEFAULT '',
    extra5      VARCHAR(255)    NOT NULL DEFAULT '',
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_tasks_user_rev (user_id, rev),
    CONSTRAINT fk_tasks_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Заметки (метаданные) ----------
CREATE TABLE IF NOT EXISTS notes (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL,
    title       VARCHAR(255)    NOT NULL DEFAULT '',
    folder_id   VARCHAR(64)     NOT NULL DEFAULT '',
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_notes_user_rev (user_id, rev),
    KEY idx_notes_folder (user_id, folder_id),
    CONSTRAINT fk_notes_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Папки заметок (вложенность через parent_id) ----------
-- parent_id = '' — корень. Удаление — надгробием (deleted=1), как у заметок.
-- color — RRGGBB без '#'. Проверка циклов и допустимости parent — в sync.php.
CREATE TABLE IF NOT EXISTS note_folders (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL,
    parent_id   VARCHAR(64)     NOT NULL DEFAULT '',
    name        VARCHAR(255)    NOT NULL DEFAULT '',
    color       CHAR(6)         NOT NULL DEFAULT '4F8C75',
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_note_folders_user_rev (user_id, rev),
    KEY idx_note_folders_parent (user_id, parent_id),
    CONSTRAINT fk_note_folders_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Тексты заметок (Markdown) ----------
CREATE TABLE IF NOT EXISTS note_texts (
    user_id     INT UNSIGNED    NOT NULL,
    note_id     VARCHAR(64)     NOT NULL,
    content     MEDIUMTEXT      NOT NULL,
    updated_at  DATETIME(3)     NOT NULL,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, note_id),
    KEY idx_note_texts_user_rev (user_id, rev),
    CONSTRAINT fk_note_texts_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Холсты ----------
-- Документ хранится целиком: data — JSON со страницами/сеткой/элементами.
-- Синхронизация — last-write-wins по updated_at, как у задач и заметок.
-- Удаление — надгробием deleted=1; retention чистит старые надгробия.
CREATE TABLE IF NOT EXISTS canvases (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL,
    title       VARCHAR(255)    NOT NULL DEFAULT '',
    data        MEDIUMTEXT      NOT NULL,
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_canvases_user_rev (user_id, rev),
    CONSTRAINT fk_canvases_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Файлы (метаданные; содержимое — на диске, files/<sha256>) ----------
-- short_code — короткий 4-значный код файла для UI («Обмен»): уникален среди
-- ЖИВЫХ (deleted = 0) файлов одного пользователя, ведущие нули значимы.
-- NULL допустим: код назначается лениво при commit/dedup/sync.
CREATE TABLE IF NOT EXISTS files (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL,
    name        VARCHAR(255)    NOT NULL DEFAULT '',
    mime        VARCHAR(128)    NOT NULL DEFAULT 'application/octet-stream',
    size        BIGINT UNSIGNED NOT NULL DEFAULT 0,
    sha256      CHAR(64)        NOT NULL,
    short_code  CHAR(4)         NULL DEFAULT NULL,
    created_at  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_files_user_rev (user_id, rev),
    KEY idx_files_sha256 (sha256),
    KEY idx_files_user_sha (user_id, sha256),
    KEY idx_files_user_code (user_id, short_code),
    CONSTRAINT fk_files_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Пользовательские настройки (синхронизируемые предпочтения) ----------
-- id — стабильное имя настройки (например, quick_search), value — строка.
-- Конфликтов нет: применённый push последним записывает значение (last-write-wins).
CREATE TABLE IF NOT EXISTS user_settings (
    user_id    INT UNSIGNED    NOT NULL,
    id         VARCHAR(64)     NOT NULL,
    value      TEXT            NOT NULL,
    updated_at DATETIME(3)     NOT NULL,
    rev        BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_user_settings_user_rev (user_id, rev),
    CONSTRAINT fk_user_settings_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
