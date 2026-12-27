-- =============================================================
-- Taskas Server — схема БД (MySQL 8.0, InnoDB, utf8mb4)
-- =============================================================
-- Импорт:
--   mysql -u root -p -e "CREATE DATABASE taskas CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
--   mysql -u root -p taskas < schema.sql
--
-- Идентификаторы сущностей (id, *_id, short_code, sha256, upload-ключи) хранятся
-- в коллации utf8mb4_bin: сравнение побайтовое, регистр значим. Клиенты
-- (Windows C++, Android Kotlin) сравнивают id регистрозависимо, поэтому и PK,
-- и уникальные индексы сервера обязаны различать 'Abc' и 'abc'.
-- Текстовые поля пользователя (text, title, name, content, data, value) и
-- users.login остаются в utf8mb4_unicode_ci — там регистронезависимость и
-- акцентонезависимость ожидаемы.
--
-- Повторный импорт безопасен (CREATE TABLE IF NOT EXISTS). Изменения
-- существующих таблиц скрипт не применяет: см. tools/schema_fix.sql.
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

-- ---------- Счётчик неудачных входов ----------
-- Ключ — пара (хэш логина с указанием области, IP). Используется и панелью
-- (/panel/), и API (login.php, Basic-авторизация): см. lib/throttle.php.
-- scope входит в хэш, поэтому счётчики панели и API не влияют друг на друга.
CREATE TABLE IF NOT EXISTS auth_throttle (
    login_hash   CHAR(64)        NOT NULL,
    ip           VARCHAR(45)     NOT NULL COLLATE utf8mb4_bin,
    failures     INT UNSIGNED    NOT NULL DEFAULT 0,
    locked_until DATETIME        NULL DEFAULT NULL,
    updated_at   DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (login_hash, ip),
    KEY idx_throttle_updated (updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Задачи ----------
CREATE TABLE IF NOT EXISTS tasks (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL COLLATE utf8mb4_bin,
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
    KEY idx_tasks_user_prune (user_id, deleted, updated_at),
    CONSTRAINT fk_tasks_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Заметки (метаданные) ----------
CREATE TABLE IF NOT EXISTS notes (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL COLLATE utf8mb4_bin,
    title       VARCHAR(255)    NOT NULL DEFAULT '',
    folder_id   VARCHAR(64)     NOT NULL DEFAULT '' COLLATE utf8mb4_bin,
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_notes_user_rev (user_id, rev),
    KEY idx_notes_folder (user_id, folder_id),
    KEY idx_notes_user_prune (user_id, deleted, updated_at),
    CONSTRAINT fk_notes_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Папки заметок (вложенность через parent_id) ----------
-- parent_id = '' — корень. Удаление — надгробием (deleted=1), как у заметок.
-- color — RRGGBB без '#'. Циклы и существование parent проверяет sync.php
-- по объединённому графу «push + БД».
CREATE TABLE IF NOT EXISTS note_folders (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL COLLATE utf8mb4_bin,
    parent_id   VARCHAR(64)     NOT NULL DEFAULT '' COLLATE utf8mb4_bin,
    name        VARCHAR(255)    NOT NULL DEFAULT '',
    color       CHAR(6)         NOT NULL DEFAULT '4F8C75' COLLATE utf8mb4_bin,
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_note_folders_user_rev (user_id, rev),
    KEY idx_note_folders_parent (user_id, parent_id),
    KEY idx_note_folders_user_prune (user_id, deleted, updated_at),
    CONSTRAINT fk_note_folders_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Тексты заметок (Markdown) ----------
-- Отдельной колонки deleted нет: текст существует ровно столько, сколько
-- существует его заметка, и удаляется вместе с ней (FK ON DELETE CASCADE
-- и компакция надгробий в lib/retention.php).
CREATE TABLE IF NOT EXISTS note_texts (
    user_id     INT UNSIGNED    NOT NULL,
    note_id     VARCHAR(64)     NOT NULL COLLATE utf8mb4_bin,
    content     MEDIUMTEXT      NOT NULL,
    updated_at  DATETIME(3)     NOT NULL,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, note_id),
    KEY idx_note_texts_user_rev (user_id, rev),
    CONSTRAINT fk_note_texts_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT fk_note_texts_note FOREIGN KEY (user_id, note_id)
        REFERENCES notes (user_id, id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Холсты ----------
-- Документ хранится целиком: data — JSON со страницами/сеткой/элементами.
-- Синхронизация — last-write-wins по updated_at, как у задач и заметок.
-- Удаление — надгробием deleted=1; retention чистит старые надгробия.
CREATE TABLE IF NOT EXISTS canvases (
    user_id     INT UNSIGNED    NOT NULL,
    id          VARCHAR(64)     NOT NULL COLLATE utf8mb4_bin,
    title       VARCHAR(255)    NOT NULL DEFAULT '',
    data        MEDIUMTEXT      NOT NULL,
    updated_at  DATETIME(3)     NOT NULL,
    deleted     TINYINT         NOT NULL DEFAULT 0,
    rev         BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_canvases_user_rev (user_id, rev),
    KEY idx_canvases_user_prune (user_id, deleted, updated_at),
    CONSTRAINT fk_canvases_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- Файлы (метаданные; содержимое — на диске, files/<sha256>) ----------
-- short_code — короткий 4-значный код файла для UI («Обмен»): ведущие нули
-- значимы. Код НЕ переиспользуется никогда: каждая выданная пара
-- (пользователь, код) навсегда остаётся в file_code_history (см. ниже),
-- поэтому даже после физического удаления надгробия старый код не укажет
-- на другой файл.
-- NULL допустим: код назначается лениво при commit/dedup/sync.
-- updated_at — чистое LWW-поле (меняется только вместе с rev);
-- last_used_at — «последнее использование» для ретеншена (продлевается
-- дедуп-ветками files_prepare/files_commit и успешной выдачей files_get/
-- panel download; ревизию не двигает).
CREATE TABLE IF NOT EXISTS files (
    user_id      INT UNSIGNED    NOT NULL,
    id           VARCHAR(64)     NOT NULL COLLATE utf8mb4_bin,
    name         VARCHAR(255)    NOT NULL DEFAULT '',
    mime         VARCHAR(128)    NOT NULL DEFAULT 'application/octet-stream' COLLATE utf8mb4_bin,
    size         BIGINT UNSIGNED NOT NULL DEFAULT 0,
    sha256       CHAR(64)        NOT NULL COLLATE utf8mb4_bin,
    short_code   CHAR(4)         NULL DEFAULT NULL COLLATE utf8mb4_bin,
    created_at   DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   DATETIME(3)     NOT NULL,
    last_used_at DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    deleted      TINYINT         NOT NULL DEFAULT 0,
    rev          BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_files_user_rev (user_id, rev),
    KEY idx_files_sha256 (sha256),
    KEY idx_files_user_sha (user_id, sha256),
    KEY idx_files_user_code (user_id, short_code),
    KEY idx_files_last_used (last_used_at),
    KEY idx_files_user_prune (user_id, deleted, updated_at),
    CONSTRAINT fk_files_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------- История выданных коротких кодов файлов ----------
-- Код файла не переиспользуется: каждая когда-либо выданная пара
-- (пользователь, код) остаётся здесь навсегда и не участвует в prune
-- надгробий. Проверяется short_code_generate()/short_code_ensure().
CREATE TABLE IF NOT EXISTS file_code_history (
    user_id    INT UNSIGNED NOT NULL,
    short_code CHAR(4)      NOT NULL COLLATE utf8mb4_bin,
    PRIMARY KEY (user_id, short_code),
    CONSTRAINT fk_file_code_history_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- ---------- Пользовательские настройки (синхронизируемые предпочтения) ----------
-- id — стабильное имя настройки (например, quick_search), value — строка.
-- LWW по updated_at: клиент, приславший updated_at, участвует в разрешении
-- конфликта (server_newer в conflicts); без updated_at применяется значение
-- как «последний сохранивший».
CREATE TABLE IF NOT EXISTS user_settings (
    user_id    INT UNSIGNED    NOT NULL,
    id         VARCHAR(64)     NOT NULL COLLATE utf8mb4_bin,
    value      TEXT            NOT NULL,
    updated_at DATETIME(3)     NOT NULL,
    rev        BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, id),
    KEY idx_user_settings_user_rev (user_id, rev),
    CONSTRAINT fk_user_settings_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
