// types.ts — типы сообщений IPC и модели данных.

export type TaskState=0|1|2;
export type TaskPriority=-1|0|1|2|3|4;

export interface Task {
    id: string;
    text: string;
    state: TaskState;
    wasRed: boolean;
    hasDue: boolean;
    due_year?: number;
    due_month?: number;
    due_day?: number;
    priority: TaskPriority;
    extra1: string;
    extra2: string;
    extra3: string;
    extra4: string;
    extra5: string;
}

export interface Note {
    id: string;
    title: string;
    folderId: string;
    modified: string;
}

export interface NoteFolder {
    id: string;
    parentId: string;
    name: string;
    color: string;
    modified: string;
}
export interface NoteSaveResultPayload {
    ok: boolean;
    id: string;
    error?: string;
    cloudPending?: boolean;   // NEW
    /** t24: текст не изменился — C++ не двигал modified/rev. */
    unchanged?: boolean;
    /** t24: актуальное поколение заметки после операции. */
    modified?: string;
    /** SAFE-01 (t43): notes_local.json не загружен — запись заблокирована. */
    dataLoadError?: boolean;
    /** SAFE-01: путь резервной копии, если C++ его передал отдельно. */
    backupPath?: string;
}


// Ключи — CSS-переменные "--taskas-*", значения — HEX без '#'.
export type ThemeColors=Record<string,string>;

export interface NoteWindowStatePayload {
    maximized: boolean;
}

export interface SyncStatusPayload {
    stage: number;
    errorText: string;
    /** true — режим «Оффлайн», серверного статуса нет. */
    offline?: boolean;
    haveLastSync: boolean;
    lastSyncMs?: number;
    lastSyncHms?: string;
    stageCur?: number;
    stageTotal?: number;
    /** SAFE-01 (t40): флаги незагруженных локальных JSON. */
    dataLoadError?: DataLoadErrorFlags;
    /** SAFE-01 (t40): готовый текст для статус-бара/баннера. */
    dataLoadErrorText?: string;
}

/** SAFE-01 (t40): секции локальных данных, которые не удалось прочитать. */
export interface DataLoadErrorSection {
    failed?: boolean;
    message?: string;
    backupPath?: string;
}

/** PAYLOAD сообщения DATA_LOAD_ERROR (только фактически битые файлы). */
export interface DataLoadErrorPayload {
    tasks?: DataLoadErrorSection;
    notes?: DataLoadErrorSection;
}

/**
 * Флаги SAFE-01 в SETTINGS/SYNC_STATUS. Все поля необязательны: старые
 * сборки C++ их не присылают, и UI должен работать как раньше.
 */
export interface DataLoadErrorFlags {
    tasks?: boolean;
    notes?: boolean;
    tasksMessage?: string;
    tasksBackupPath?: string;
    notesMessage?: string;
    notesBackupPath?: string;
}

export interface SettingsPayload {
    version?: string;
    system: {
        autoSaveMinutes: number;
        saveOnExit: boolean;
        hideCompleted: boolean;
        sync: number;
    };
    markdown: {
        CssFiles: string;
        JsFiles: string;
        /**
         * Явное разрешение исполнять пользовательский JS из файлов.
         * Приходит из настроек (C++); до появления поля в сборке C++
         * считаем false — скрипты не исполняются.
         */
        JsEnabled?: boolean;
    };
    // Собственный сервер Taskas. Секция необязательна — совместимость со
    // старыми сборками C++, где её ещё нет.
    server?: {url: string; login: string; password: string; lastRev?: string};
    themes: {current: string; names: string[]};
    colors: ThemeColors;
    /** CSS активной темы (themes/*.css), вставляется в <style id="taskas-theme">. */
    css?: string;
    /** SAFE-01 (t40): флаги незагруженных локальных JSON. */
    dataLoadError?: DataLoadErrorFlags;
    dataLoadErrorText?: string;
}

export interface TagCountPayload {
    hashtags: {tag: string; count: number}[];
    labels: {tag: string; count: number}[];
}

export interface NoteTextPayload {
    id: string;
    text: string;
    /** Полный путь папки заметки для шапки; "" — без папки. */
    folderPath?: string;
    /** t24: поколение заметки (для сверки без передачи текста). */
    modified?: string;
    /** SAFE-01 (t43): notes_local.json не загружен — окно только для чтения. */
    dataLoadError?: boolean;
    error?: string;
    /** SAFE-01: путь резервной копии, если C++ его передал отдельно. */
    backupPath?: string;
}
export interface PickedFilePayload {ok: boolean; path: string; name: string;}
export interface ProgressPayload {done: number; total: number;}
export interface UploadDonePayload {
    ok: boolean; opId: string; md5: string; remoteName: string;
    originalName: string; error: string;
    /**
     * MD5 СОДЕРЖИМОГО файла (C++ ComputeMd5). Пишется в <opId>.json и
     * проверяется при скачивании. Может отсутствовать, если C++ не смог
     * посчитать сумму (тогда проверка целостности пропускается).
     * Поле `md5` — хеш ИМЕНИ файла на Диске, не содержимого.
     */
    contentMd5?: string;
    /** t34: машинный код ошибки сервера (`codes_exhausted`, `quota_exceeded`...). */
    errorCode?: string;
    /** t34: файл уже был на сервере (dedup), code/opId прежние. */
    dedup?: boolean;
}
export interface DownloadDonePayload {
    ok: boolean; savedPath: string; originalName: string; error: string;
    /** Пользователь закрыл/отменил диалог сохранения (или скачивание). */
    canceled?: boolean;
    /**
     * t34: подтверждена ли целостность скачанного файла.
     * undefined — поле ещё не пришло (старый C++): статус «не проверено»,
     * проверку НЕ обещаем.
     */
    checksumVerified?: boolean;
    /** t34: машинный код ошибки сервера (`file_not_found`, `quota_exceeded`...). */
    errorCode?: string;
}

export type ClientMessage=
    |{type: 'OPEN_NOTE_WINDOW'; payload: {id: string; title: string}}
    |{type: 'GET_TASKS'}
    |{type: 'SAVE_TASK'; payload: {task: Task}}
    |{type: 'DELETE_TASK'; payload: {id: string}}
    |{type: 'GET_SETTINGS'}
    |{type: 'SAVE_SETTINGS'; payload: Partial<SettingsPayload>}
    |{type: 'GET_TAGS_FOR_DIALOG'}
    |{type: 'GET_NOTES'}
    |{type: 'GET_NOTE_TEXT'; payload: {id: string}}
    |{type: 'SAVE_NOTE_TEXT'; payload: {id: string; title: string; text: string}}
    |{type: 'CREATE_NOTE'; payload: {title: string; folderId?: string}}
    |{type: 'DELETE_NOTE'; payload: {id: string}}
    |{type: 'MOVE_NOTE'; payload: {id: string; folderId: string}}
    |{type: 'CREATE_FOLDER'; payload: {name: string; color: string; parentId: string}}
    |{type: 'RENAME_FOLDER'; payload: {id: string; name?: string; color?: string}}
    |{type: 'MOVE_FOLDER'; payload: {id: string; parentId: string}}
    |{type: 'DELETE_FOLDER'; payload: {id: string; mode: 'delete_notes'|'move_up'}}
    |{type: 'WINDOW_MINIMIZE'}
    |{type: 'WINDOW_TOGGLE_MAXIMIZE'}
    |{type: 'WINDOW_CLOSE'}
    |{type: 'WINDOW_DRAG'}
    |{type: 'WINDOW_GET_STATE'}
    |{type: 'NOTE_WINDOW_MINIMIZE'}
    |{type: 'NOTE_WINDOW_TOGGLE_MAXIMIZE'}
    |{type: 'NOTE_WINDOW_CLOSE'}
    |{type: 'NOTE_WINDOW_DRAG'}
    |{type: 'NOTE_WINDOW_GET_STATE'}
    |{type: 'PICK_FILE'}
    |{type: 'UPLOAD_FILE'; payload: {path: string; originalName: string}}
    |{type: 'DOWNLOAD_FILE'; payload: {opId: string}}
    |{type: 'CANCEL_UPLOAD'}
    |{type: 'CANCEL_DOWNLOAD'}
    |{type: 'COPY_QR_IMAGE'; payload: {dataUrl: string}}
    |{type: 'GET_SYNC_STATUS'}
    |{type: 'MANUAL_SYNC'}
    |{type: 'SERVER_TEST'};

export interface ErrorPayload {
    message: string;
    /** Подсистема, к которой относится ошибка (note_text, note_save, notes, ...). */
    op?: string;
    /** id сущности (например, заметки), если ошибка к ней относится. */
    id?: string;
}

/** Дополнительный CSS/JS-файл из настроек Markdown. */
export interface MarkdownAsset {
    name: string;
    text?: string;
    error?: string;
}

/** SAFE-01 (t46): список заметок может прийти с причиной блокировки. */
export interface NotesListPayload {
    notes: Note[];
    folders?: NoteFolder[];
    dataLoadError?: boolean;
    error?: string;
    backupPath?: string;
}

export type ServerMessage=
    |{type: 'TASKS'; payload: {tasks: Task[]}}
    |{type: 'TASKS_UPDATED'; payload: {tasks: Task[]}}
    |{type: 'SETTINGS'; payload: SettingsPayload}
    |{type: 'THEME'; payload: {colors: ThemeColors; css?: string}}
    |{type: 'SYNC_STATUS'; payload: SyncStatusPayload}
    |{type: 'WINDOW_STATE'; payload: {maximized: boolean}}
|{type: 'NOTE_WINDOW_STATE'; payload: NoteWindowStatePayload}
    |{type: 'TAGS_FOR_DIALOG'; payload: TagCountPayload}
    |{type: 'NOTES'; payload: NotesListPayload}
    |{type: 'NOTES_UPDATED'; payload: NotesListPayload}
    |{type: 'NOTE_TEXT'; payload: NoteTextPayload}
    |{type: 'PICKED_FILE'; payload: PickedFilePayload}
    |{type: 'UPLOAD_PROGRESS'; payload: ProgressPayload}
    |{type: 'UPLOAD_DONE'; payload: UploadDonePayload}
    |{type: 'DOWNLOAD_PROGRESS'; payload: ProgressPayload}
    |{type: 'DOWNLOAD_DONE'; payload: DownloadDonePayload}
    |{type: 'COPY_QR_IMAGE_RESULT'; payload: {ok: boolean}}
    |{type: 'MARKDOWN_EXTRAS'; payload: {css: MarkdownAsset[]; js: MarkdownAsset[]}}
    |{type: 'SERVER_TEST_RESULT'; payload: {ok: boolean; message: string; httpStatus?: number}}
    // Окно заметки закрывается нативно: C++ просит срочно прислать
    // несохранённый текст (ждёт SAVE_NOTE_TEXT ~400 мс, затем закрывает окно).
    |{type: 'FLUSH_NOTE'}
    // SAFE-01 (t40): локальные JSON повреждены — запись заблокирована.
    |{type: 'DATA_LOAD_ERROR'; payload: DataLoadErrorPayload}
    |{type: 'ERROR'; payload: ErrorPayload};

// guards (те же, что были)
export function isTASKS(msg: unknown): msg is {type: 'TASKS'; payload: {tasks: Task[]}} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='TASKS'&&
        Array.isArray(((msg as {payload?: {tasks?: unknown}}).payload?.tasks)??null);
}
export function isTASKS_UPDATED(msg: unknown): msg is {type: 'TASKS_UPDATED'; payload: {tasks: Task[]}} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='TASKS_UPDATED'&&
        Array.isArray(((msg as {payload?: {tasks?: unknown}}).payload?.tasks)??null);
}
export function isSETTINGS(msg: unknown): msg is {type: 'SETTINGS'; payload: SettingsPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='SETTINGS'&&
        typeof (msg as {payload?: unknown}).payload==='object';
}
export function isTHEME(msg: unknown): msg is {type: 'THEME'; payload: {colors: ThemeColors; css?: string}} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='THEME'&&
        typeof (msg as {payload?: unknown}).payload==='object';
}
export function isSYNC_STATUS(msg: unknown): msg is {type: 'SYNC_STATUS'; payload: SyncStatusPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='SYNC_STATUS'&&
        typeof (msg as {payload?: {stage?: unknown}}).payload?.stage==='number';
}
export function isWINDOW_STATE(msg: unknown): msg is {type: 'WINDOW_STATE'; payload: {maximized: boolean}} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {type?: string; payload?: {maximized?: unknown}};
    return m.type==='WINDOW_STATE'&&typeof m.payload?.maximized==='boolean';
}
export function isNOTE_WINDOW_STATE(msg: unknown): msg is {type: 'NOTE_WINDOW_STATE'; payload: NoteWindowStatePayload} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {type?: string; payload?: {maximized?: unknown}};
    return m.type==='NOTE_WINDOW_STATE'&&typeof m.payload?.maximized==='boolean';
}
export function isTAGS_FOR_DIALOG(msg: unknown): msg is {type: 'TAGS_FOR_DIALOG'; payload: TagCountPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='TAGS_FOR_DIALOG';
}
export function isNOTES(msg: unknown): msg is {type: 'NOTES'; payload: NotesListPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTES'&&
        Array.isArray(((msg as {payload?: {notes?: unknown}}).payload?.notes)??null);
}
export function isNOTES_UPDATED(msg: unknown): msg is {type: 'NOTES_UPDATED'; payload: NotesListPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTES_UPDATED'&&
        Array.isArray(((msg as {payload?: {notes?: unknown}}).payload?.notes)??null);
}
export function isNOTE_TEXT(msg: unknown): msg is {type: 'NOTE_TEXT'; payload: NoteTextPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTE_TEXT'&&
        typeof (msg as {payload?: {id?: unknown}}).payload?.id==='string';
}
export function isPICKED_FILE(msg: unknown): msg is {type: 'PICKED_FILE'; payload: PickedFilePayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='PICKED_FILE';
}
export function isUPLOAD_PROGRESS(msg: unknown): msg is {type: 'UPLOAD_PROGRESS'; payload: ProgressPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='UPLOAD_PROGRESS';
}
export function isUPLOAD_DONE(msg: unknown): msg is {type: 'UPLOAD_DONE'; payload: UploadDonePayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='UPLOAD_DONE';
}
export function isDOWNLOAD_PROGRESS(msg: unknown): msg is {type: 'DOWNLOAD_PROGRESS'; payload: ProgressPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='DOWNLOAD_PROGRESS';
}
export function isDOWNLOAD_DONE(msg: unknown): msg is {type: 'DOWNLOAD_DONE'; payload: DownloadDonePayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='DOWNLOAD_DONE';
}
export function isCOPY_QR_IMAGE_RESULT(msg: unknown): msg is {type: 'COPY_QR_IMAGE_RESULT'; payload: {ok: boolean}} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='COPY_QR_IMAGE_RESULT'&&
        typeof (msg as {payload?: {ok?: unknown}}).payload?.ok==='boolean';
}
export function isERROR(msg: unknown): msg is {type: 'ERROR'; payload: ErrorPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='ERROR'&&
        typeof (msg as {payload?: {message?: unknown}}).payload?.message==='string';
}
export function isNOTE_SAVE_RESULT(msg: unknown): msg is {type: 'NOTE_SAVE_RESULT'; payload: NoteSaveResultPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTE_SAVE_RESULT'&&
        typeof (msg as {payload?: {ok?: unknown}}).payload?.ok==='boolean';
}

export function isNOTE_SYNCED(msg: unknown): msg is {type: 'NOTE_SYNCED'; payload: {ok: boolean}} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTE_SYNCED'&&
        typeof (msg as {payload?: {ok?: unknown}}).payload?.ok==='boolean';
}

export function isMARKDOWN_EXTRAS(msg: unknown): msg is {type: 'MARKDOWN_EXTRAS'; payload: {css: MarkdownAsset[]; js: MarkdownAsset[]}} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {type?: string; payload?: {css?: unknown; js?: unknown}};
    return m.type==='MARKDOWN_EXTRAS'&&
        Array.isArray(m.payload?.css)&&
        Array.isArray(m.payload?.js);
}

/** Запрос «срочно сохранить черновик» перед закрытием окна заметки. */
export function isFLUSH_NOTE(msg: unknown): msg is {type: 'FLUSH_NOTE'} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='FLUSH_NOTE';
}

/** SAFE-01 (t40): сообщение о незагруженных локальных данных. */
export function isDATA_LOAD_ERROR(msg: unknown): msg is {type: 'DATA_LOAD_ERROR'; payload: DataLoadErrorPayload} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {type?: string; payload?: unknown};
    return m.type==='DATA_LOAD_ERROR'&&typeof m.payload==='object'&&m.payload!==null;
}

/** Результат «Проверить подключение» к серверу Taskas. */
export function isSERVER_TEST_RESULT(msg: unknown): msg is {type: 'SERVER_TEST_RESULT'; payload: {ok: boolean; message: string; httpStatus?: number}} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {type?: string; payload?: {ok?: unknown; message?: unknown}};
    return m.type==='SERVER_TEST_RESULT'&&
        typeof m.payload?.ok==='boolean'&&
        typeof m.payload?.message==='string';
}