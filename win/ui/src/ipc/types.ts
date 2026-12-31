// types.ts — типы сообщений IPC и модели данных.

import type {LanguageInfo,LanguagePayload} from '../i18n';
import type {BoardColumns,BoardFixedWidth,CustomBoardColumn} from '../lib/taskDisplay';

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

/** Холст: документ целиком, data — JSON CanvasDoc. */
export interface Canvas {
    id: string;
    title: string;
    data: string;
    modified: string;
}
export interface NoteSaveResultPayload {
    ok: boolean;
    id: string;
    error?: string;
    cloudPending?: boolean;
    /** Текст не изменился — C++ не двигал modified/rev. */
    unchanged?: boolean;
    /** Актуальное поколение заметки после операции. */
    modified?: string;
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
    /**
     * Сколько локальных изменений сервер не подтвердил (отклонены или
     * не отправлены). Пока >0, «Синхронизировано» показывать нельзя.
     * Не приходит от старых сборок C++ — считаем 0.
     */
    unsentCount?: number;
}

export interface SettingsPayload {
    version?: string;
    system: {
        autoSaveMinutes: number;
        saveOnExit: boolean;
        hideCompleted: boolean;
        sync: number;
    };
    tasks?: {
        /** #хештеги/@метки через пробел для чипсов быстрого поиска. */
        quickSearch?: string;
        /** Локальные настройки доски: какие колонки показывать. */
        boardColumns?: BoardColumns;
        /** Локальный масштаб блока задач, 50..150 %. */
        scale?: number;
        /** Локальный режим фиксированной ширины колонок доски. */
        boardFixedWidth?: BoardFixedWidth;
        /** Локальные пользовательские колонки доски. */
        customColumns?: CustomBoardColumn[];
    };
    markdown: {
        CssFiles: string;
        JsFiles: string;
        /**
         * Явное разрешение исполнять пользовательский JS из файлов.
         * Приходит из настроек (C++); если поля нет — считаем false,
         * скрипты не исполняются.
         */
        JsEnabled?: boolean;
    };
    // Собственный сервер Taskas. Секция необязательна.
    // Пароль из native-слоя не приходит: только признак, что он задан.
    server?: {url: string; login: string; passwordSet?: boolean};
    /**
     * Текущий язык UI, список доступных языков и словарь переводов.
     * C++ присылает секцию всегда (в т.ч. окно заметки); на случай неполного
     * payload старых сборок UI использует fallback на исходные строки.
     */
    language: LanguagePayload;
    themes: {current: string; names: string[]};
    colors: ThemeColors;
    /** CSS активной темы (themes/*.css), вставляется в <style id="taskas-theme">. */
    css?: string;
}

/**
 * PAYLOAD SAVE_SETTINGS: пароль уходит в C++ только при замене.
 * Если поле `password` отсутствует или пустое, native-слой сохраняет текущий.
 */
export interface SettingsSavePayload {
    system: SettingsPayload['system'];
    tasks: {
        quickSearch: string;
        boardColumns: BoardColumns;
        scale: number;
        boardFixedWidth: BoardFixedWidth;
        customColumns: CustomBoardColumn[];
    };
    markdown: SettingsPayload['markdown'];
    server: {url: string; login: string; password?: string};
    /** Выбранный язык применяется по кнопке «Применить». */
    language: {code: string};
    themes: SettingsPayload['themes'];
}

/** PAYLOAD сообщения LANG_CHANGED: словарь языка, переключённого в C++. */
export interface LangChangedPayload {
    code: string;
    name: string;
    strings: Record<string,string>;
    /** C++ присылает полный объект языка; для старых сборок поле необязательно. */
    available?: LanguageInfo[];
}

export interface TagCountPayload {
    hashtags: {tag: string; count: number}[];
    labels: {tag: string; count: number}[];
}

export interface NoteTextPayload {
    id: string;
    text: string;
    /** Заголовок заметки: окно получает его вместе с текстом, без GET_NOTES. */
    title?: string;
    /** false — заметка удалена/не найдена; окно показывает сообщение, а не пустой редактор. */
    found?: boolean;
    /** Полный путь папки заметки для шапки; "" — без папки. */
    folderPath?: string;
    /** Поколение заметки (для сверки без передачи текста). */
    modified?: string;
    /** Сохранённая позиция чтения (px) и её максимум; 0/0 — записи нет. */
    scrollPos?: number;
    scrollMax?: number;
    error?: string;
}

/** PAYLOAD NOTE_WINDOW_LOAD: скрытое окно заметки переключается на другую. */
export interface NoteWindowLoadPayload {
    id: string;
    title?: string;
    /** Токен загрузки: NOTE_UI_READY должен вернуть его же. */
    token?: number;
}

/** PAYLOAD NOTE_RENAME_RESULT: результат переименования из окна заметки. */
export interface NoteRenameResultPayload {
    ok: boolean;
    id: string;
    title?: string;
    error?: string;
    modified?: string;
}

/** Активность одной заметки в локальной таблице note_activity. */
export interface NoteActivity {
    id: string;
    /** Unix ms последнего открытия. */
    openedAt: number;
    /** Сколько раз открывали. */
    viewCount: number;
    scrollPos: number;
    scrollMax: number;
}

export interface NoteActivityPayload {
    last: NoteActivity|null;
    history: NoteActivity[];
    frequent: NoteActivity[];
}

/** PAYLOAD NOTE_SCROLL: UI → native, позиция чтения в просмотре. */
export interface NoteScrollPayload {
    id: string;
    pos: number;
    max: number;
}
export interface PickedFilePayload {ok: boolean; path: string; name: string;}
export interface ProgressPayload {done: number; total: number;}
export interface UploadDonePayload {
    ok: boolean; opId: string; md5: string; remoteName: string;
    originalName: string; error: string;
    /**
     * MD5 СОДЕРЖИМОГО файла (C++ ComputeMd5). Приходит вместе с результатом
     * загрузки и используется в QR-коде. Может отсутствовать, если C++ не
     * смог посчитать сумму (тогда проверка целостности пропускается).
     * Поле `md5` — хеш ИМЕНИ файла (MD5 от remoteName), не содержимого.
     */
    contentMd5?: string;
    /** Машинный код ошибки сервера (`codes_exhausted`, `quota_exceeded`...). */
    errorCode?: string;
    /** Файл уже был на сервере (dedup), code/opId прежние. */
    dedup?: boolean;
}
export interface DownloadDonePayload {
    ok: boolean; savedPath: string; originalName: string; error: string;
    /** Пользователь закрыл/отменил диалог сохранения (или скачивание). */
    canceled?: boolean;
    /**
     * Подтверждена ли целостность скачанного файла.
     * undefined — поле не пришло: статус «не проверено»,
     * проверку НЕ обещаем.
     */
    checksumVerified?: boolean;
    /** Машинный код ошибки сервера (`file_not_found`, `quota_exceeded`...). */
    errorCode?: string;
}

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

/** Список заметок. */
export interface NotesListPayload {
    notes: Note[];
    folders?: NoteFolder[];
    error?: string;
}

export interface CanvasListPayload {
    canvases: Canvas[];
}

// guards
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
/** C++ переключил язык: payload содержит code/name/strings без available. */
export function isLANG_CHANGED(msg: unknown): msg is {type: 'LANG_CHANGED'; payload: LangChangedPayload} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {
        type?: string;
        payload?: {code?: unknown; name?: unknown; strings?: unknown; available?: unknown};
    };
    return m.type==='LANG_CHANGED'&&
        typeof m.payload?.code==='string'&&
        typeof m.payload?.name==='string'&&
        typeof m.payload?.strings==='object'&&
        m.payload.strings!==null&&
        !Array.isArray(m.payload.strings)&&
        (m.payload.available===undefined||Array.isArray(m.payload.available));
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

export function isCANVASES(msg: unknown): msg is {type: 'CANVASES'; payload: CanvasListPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='CANVASES'&&
        Array.isArray(((msg as {payload?: {canvases?: unknown}}).payload?.canvases)??null);
}

export function isCANVASES_UPDATED(msg: unknown): msg is {type: 'CANVASES_UPDATED'; payload: CanvasListPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='CANVASES_UPDATED'&&
        Array.isArray(((msg as {payload?: {canvases?: unknown}}).payload?.canvases)??null);
}

export function isNOTE_TEXT(msg: unknown): msg is {type: 'NOTE_TEXT'; payload: NoteTextPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTE_TEXT'&&
        typeof (msg as {payload?: {id?: unknown}}).payload?.id==='string';
}

export function isNOTE_WINDOW_LOAD(msg: unknown): msg is {type: 'NOTE_WINDOW_LOAD'; payload: NoteWindowLoadPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTE_WINDOW_LOAD'&&
        typeof (msg as {payload?: {id?: unknown}}).payload?.id==='string';
}

export function isNOTE_RENAME_RESULT(msg: unknown): msg is {type: 'NOTE_RENAME_RESULT'; payload: NoteRenameResultPayload} {
    return typeof msg==='object'&&msg!==null&&
        (msg as {type?: string}).type==='NOTE_RENAME_RESULT'&&
        typeof (msg as {payload?: {ok?: unknown}}).payload?.ok==='boolean'&&
        typeof (msg as {payload?: {id?: unknown}}).payload?.id==='string';
}

function isNoteActivity(value: unknown): value is NoteActivity {
    if(typeof value!=='object'||value===null) return false;
    const a=value as {id?: unknown; openedAt?: unknown; viewCount?: unknown; scrollPos?: unknown; scrollMax?: unknown};
    return typeof a.id==='string'&&
        typeof a.openedAt==='number'&&Number.isFinite(a.openedAt)&&
        typeof a.viewCount==='number'&&Number.isFinite(a.viewCount)&&
        typeof a.scrollPos==='number'&&Number.isFinite(a.scrollPos)&&
        typeof a.scrollMax==='number'&&Number.isFinite(a.scrollMax);
}

/** PAYLOAD GET_NOTE_ACTIVITY: последняя/история/частые заметки. */
export function isNOTE_ACTIVITY(msg: unknown): msg is {type: 'NOTE_ACTIVITY'; payload: NoteActivityPayload} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {type?: string; payload?: {last?: unknown; history?: unknown; frequent?: unknown}};
    if(m.type!=='NOTE_ACTIVITY'||!m.payload) return false;
    if(m.payload.last!==null&&!isNoteActivity(m.payload.last)) return false;
    return Array.isArray(m.payload.history)&&m.payload.history.every(isNoteActivity)&&
        Array.isArray(m.payload.frequent)&&m.payload.frequent.every(isNoteActivity);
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

/** Результат «Проверить подключение» к серверу Taskas. */
export function isSERVER_TEST_RESULT(msg: unknown): msg is {type: 'SERVER_TEST_RESULT'; payload: {ok: boolean; message: string; httpStatus?: number}} {
    if(typeof msg!=='object'||msg===null) return false;
    const m=msg as {type?: string; payload?: {ok?: unknown; message?: unknown}};
    return m.type==='SERVER_TEST_RESULT'&&
        typeof m.payload?.ok==='boolean'&&
        typeof m.payload?.message==='string';
}
