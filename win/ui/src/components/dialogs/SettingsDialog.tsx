import React,{useEffect,useRef,useState} from 'react';
import Modal from './Modal';
import CustomColumnDialog from './CustomColumnDialog';
import {SettingsPayload,SettingsSavePayload,isSETTINGS,isSERVER_TEST_RESULT} from '../../ipc/types';
import type {LanguageInfo} from '../../i18n';
import {t} from '../../i18n';
import {sendMessage,onMessage} from '../../ipc';
import {
    BOARD_FIXED_WIDTH_MAX,
    BOARD_FIXED_WIDTH_MIN,
    BOARD_FIXED_WIDTH_STEP,
    BOARD_COLUMN_KEYS,
    DEFAULT_BOARD_FIXED_WIDTH,
    DEFAULT_BOARD_COLUMNS,
    DEFAULT_TASK_SCALE,
    TASK_SCALE_MAX,
    TASK_SCALE_MIN,
    createCustomColumnId,
    normalizeBoardFixedWidth,
    normalizeBoardColumns,
    normalizeCustomColumns,
    normalizeTaskScale,
    type BoardFixedWidth,
    type BoardColumnKey,
    type BoardColumns,
    type CustomBoardColumn,
} from '../../lib/taskDisplay';
import './dialogs.css';

type Tab='general'|'tasks'|'markdown'|'server';

const INTERVALS=[
    {label: 'lng_autosave_off',minutes: 0},
    {label: 'lng_every_3_minutes',minutes: 3},
    {label: 'lng_every_10_minutes',minutes: 10},
    {label: 'lng_every_1_hour',minutes: 60},
];

const BOARD_COLUMN_LABEL_KEYS: Record<BoardColumnKey,string> = {
    overdue: 'lng_board_overdue',
    today: 'lng_today',
    tomorrow: 'lng_tomorrow',
    later: 'lng_board_later',
    none: 'lng_board_none',
};

// Сколько ждём SERVER_TEST_RESULT и подтверждение SAVE_SETTINGS.
const SERVER_TEST_TIMEOUT_MS=20000;
const APPLY_TIMEOUT_MS=10000;
// Сколько держим подтверждение «Отменить без сохранения».
const CANCEL_CONFIRM_MS=5000;

// Служебный режим: показывать lng_* ID вместо переводов. В JSON его нет.
const DEBUG_LANGUAGE: LanguageInfo={code: 'debug',name: '\\debug'};

const SettingsDialog: React.FC<{
    onClose: () => void;
    /** Живой предпросмотр масштаба блока задач до нажатия «Применить». */
    onPreviewTaskScale?: (scale: number) => void;
}> = ({onClose,onPreviewTaskScale}) => {
    const [tab,setTab]=useState<Tab>('general');
    const [loading,setLoading]=useState(true);

    const [autoSave,setAutoSave]=useState(10);
    const [saveOnExit,setSaveOnExit]=useState(true);
    const [hideCompleted,setHideCompleted]=useState(false);
    const [quickSearch,setQuickSearch]=useState('');
    const [boardColumns,setBoardColumns]=useState<BoardColumns>(DEFAULT_BOARD_COLUMNS);
    const [boardFixedWidth,setBoardFixedWidth]=useState<BoardFixedWidth>(DEFAULT_BOARD_FIXED_WIDTH);
    const [customColumns,setCustomColumns]=useState<CustomBoardColumn[]>([]);
    const [taskScale,setTaskScale]=useState(DEFAULT_TASK_SCALE);
    const [sync,setSync]=useState(2);
    // Язык интерфейса: применяется только по кнопке «Применить».
    const [languageCode,setLanguageCode]=useState('ru');
    const [languageAvailable,setLanguageAvailable]=useState<LanguageInfo[]>([]);
    const [themeCurrent,setThemeCurrent]=useState('');
    const [themeNames,setThemeNames]=useState<string[]>([]);
    const [cssFiles,setCssFiles]=useState('');
    const [jsFiles,setJsFiles]=useState('');
    // Явное разрешение исполнять пользовательский JS (полный доступ к IPC).
    const [jsEnabled,setJsEnabled]=useState(false);

    // Сервер Taskas: поля вкладки и результат проверки подключения.
    const [serverUrl,setServerUrl]=useState('');
    const [serverLogin,setServerLogin]=useState('');
    // Введённый новый пароль. Сохранённый пароль в UI не приходит никогда.
    const [serverPassword,setServerPassword]=useState('');
    const [serverPasswordSet,setServerPasswordSet]=useState(false);
    const [serverTesting,setServerTesting]=useState(false);
    const [serverTest,setServerTest]=useState<{ok: boolean; message: string}|null>(null);

    // Применение настроек: ждём эхо SETTINGS, а не закрываемся «на веру».
    const [applying,setApplying]=useState(false);
    const [applyError,setApplyError]=useState<string|null>(null);
    const [confirmCancel,setConfirmCancel]=useState(false);
    const [showColumnDialog,setShowColumnDialog]=useState(false);

    // Снимок полей, загруженных из настроек: по нему считаем «есть правки».
    const loadedRef=useRef<string|null>(null);
    const dirtyRef=useRef(false);
    const applyingRef=useRef(false);
    const applyTimerRef=useRef<number|null>(null);
    const testTimerRef=useRef<number|null>(null);
    const testSeqRef=useRef(0);
    const cancelTimerRef=useRef<number|null>(null);

    const buildPayload=(): SettingsSavePayload => ({
        system: {autoSaveMinutes: autoSave,saveOnExit,hideCompleted,sync},
        tasks: {quickSearch,boardColumns,scale:taskScale,boardFixedWidth,customColumns},
        markdown: {CssFiles: cssFiles,JsFiles: jsFiles,JsEnabled: jsEnabled},
        // Пароль отправляем только на замену. Пустое поле = «не менять»,
        // иначе C++ затрёт сохранённый пароль пустой строкой.
        server: {
            url: serverUrl,
            login: serverLogin,
            ...(serverPassword.length>0? {password: serverPassword}: {}),
        },
        language: {code: languageCode},
        themes: {current: themeCurrent,names: themeNames},
    });

    // Та же форма, но из входящего SETTINGS: по ней фиксируем «снимок»
    // загруженных значений (нельзя брать state: обработчик подписки
    // замыкает значения первого рендера). Пароля в SETTINGS больше нет —
    // сравниваем только url/login, а введённый пароль делает форму «грязной».
    const formFromSettings=(p: SettingsPayload) => ({
        system: {
            autoSaveMinutes: p.system.autoSaveMinutes,
            saveOnExit: p.system.saveOnExit,
            hideCompleted: p.system.hideCompleted,
            sync: p.system.sync,
        },
        tasks: {
            quickSearch: p.tasks?.quickSearch ?? '',
            boardColumns: normalizeBoardColumns(p.tasks?.boardColumns),
            scale: normalizeTaskScale(p.tasks?.scale),
            boardFixedWidth: normalizeBoardFixedWidth(p.tasks?.boardFixedWidth),
            customColumns: normalizeCustomColumns(p.tasks?.customColumns),
        },
        markdown: {
            CssFiles: p.markdown.CssFiles,
            JsFiles: p.markdown.JsFiles,
            JsEnabled: p.markdown.JsEnabled===true,
        },
        server: {
            url: p.server?.url ?? '',
            login: p.server?.login ?? '',
        },
        language: {
            code: (typeof p.language?.code==='string'&&p.language.code.trim()!=='')
                ? p.language.code
                : 'ru',
        },
        themes: {current: p.themes.current,names: p.themes.names},
    });

    const snapshot=() => JSON.stringify(buildPayload());
    const dirty=loading? false:loadedRef.current!==null&&snapshot()!==loadedRef.current;
    dirtyRef.current=dirty;

    const loadFields=(p: SettingsPayload) => {
        setAutoSave(p.system.autoSaveMinutes);
        setSaveOnExit(p.system.saveOnExit);
        setHideCompleted(p.system.hideCompleted);
        setSync(p.system.sync);
        setQuickSearch(p.tasks?.quickSearch ?? '');
        setBoardColumns(normalizeBoardColumns(p.tasks?.boardColumns));
        setBoardFixedWidth(normalizeBoardFixedWidth(p.tasks?.boardFixedWidth));
        setCustomColumns(normalizeCustomColumns(p.tasks?.customColumns));
        setTaskScale(normalizeTaskScale(p.tasks?.scale));
        setCssFiles(p.markdown.CssFiles);
        setJsFiles(p.markdown.JsFiles);
        // Если поля JsEnabled нет в SETTINGS — считаем, что JS запрещён.
        setJsEnabled(p.markdown.JsEnabled===true);
        // Язык: из SETTINGS берём только code и available; strings нужны
        // i18n-слою, в форме настроек они не участвуют.
        const language=p.language;
        const languageCode=(typeof language?.code==='string'&&language.code.trim()!=='')
            ? language.code
            : 'ru';
        const languageAvailable=(Array.isArray(language?.available)&&language.available.length>0)
            ? language.available
            : [];
        setLanguageCode(languageCode);
        setLanguageAvailable(languageAvailable);
        setThemeCurrent(p.themes.current);
        setThemeNames(p.themes.names);
        // Сервер Taskas: секция необязательна. Сохранённый пароль native-слой
        // не отдаёт — только признак passwordSet; поле ввода всегда чистое.
        setServerUrl(p.server?.url ?? '');
        setServerLogin(p.server?.login ?? '');
        setServerPassword('');
        setServerPasswordSet(p.server?.passwordSet===true);
        setLoading(false);
    };

    const clearApplyTimer=() => {
        if(applyTimerRef.current!==null) {
            window.clearTimeout(applyTimerRef.current);
            applyTimerRef.current=null;
        }
    };
    const clearTestTimer=() => {
        if(testTimerRef.current!==null) {
            window.clearTimeout(testTimerRef.current);
            testTimerRef.current=null;
        }
    };
    const clearCancelTimer=() => {
        if(cancelTimerRef.current!==null) {
            window.clearTimeout(cancelTimerRef.current);
            cancelTimerRef.current=null;
        }
    };

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                const p: SettingsPayload=msg.payload;
                if(applyingRef.current) {
                    // Эхо после SAVE_SETTINGS — подтверждение записи.
                    applyingRef.current=false;
                    clearApplyTimer();
                    setApplying(false);
                    setApplyError(null);
                    loadFields(p);
                    loadedRef.current=JSON.stringify(formFromSettings(p));
                    onClose();
                    return;
                }
                // Не перетираем форму, которую пользователь редактирует:
                // SETTINGS приходят и от GET_SETTINGS других провайдеров,
                // и эхом после чужих сохранений.
                if(dirtyRef.current) return;
                loadFields(p);
                loadedRef.current=JSON.stringify(formFromSettings(p));
                return;
            }
            if(isSERVER_TEST_RESULT(msg)) {
                // Ответ принимаем, только если тест ещё в процессе:
                // результат теста из закрытого/переоткрытого диалога не должен
                // «прилипать» к новому.
                if(testTimerRef.current===null) return;
                const payload=msg.payload as {ok: boolean; message: string; nonce?: number};
                if(typeof payload.nonce==='number'&&
                    payload.nonce!==testSeqRef.current) {
                    return;
                }
                clearTestTimer();
                testSeqRef.current+=1;   // ответ больше не ждём
                setServerTest({ok: payload.ok,message: payload.message});
                setServerTesting(false);
            }
        });
        sendMessage('GET_SETTINGS');
        return () => {
            off();
            clearApplyTimer();
            clearTestTimer();
            clearCancelTimer();
        };
    },[]);

    // Первичная загрузка: если SETTINGS пришёл до подписки — запрашиваем снова.
    useEffect(() => {
        const t=window.setTimeout(() => {
            if(loadedRef.current===null) sendMessage('GET_SETTINGS');
        },1500);
        return () => window.clearTimeout(t);
    },[]);

    const handleTest=() => {
        // Ответ придёт асинхронно сообщением SERVER_TEST_RESULT.
        // Передаём значения из формы: тест должен работать и до «Применить».
        clearTestTimer();
        const seq=++testSeqRef.current;
        setServerTesting(true);
        setServerTest(null);
        const payload: {url: string; login: string; password?: string; nonce: number}={
            url: serverUrl,
            login: serverLogin,
            nonce: seq,
        };
        // Пустое поле — не отправляем пароль: C++ проверит сохранённый.
        if(serverPassword.length>0) payload.password=serverPassword;
        sendMessage('SERVER_TEST',payload);
        testTimerRef.current=window.setTimeout(() => {
            testTimerRef.current=null;
            testSeqRef.current+=1;
            setServerTesting(false);
            setServerTest({
                ok: false,
                message: t('lng_server_respond_seconds_check_address_network',{seconds:Math.round(SERVER_TEST_TIMEOUT_MS/1000)}),
            });
        },SERVER_TEST_TIMEOUT_MS);
    };

    const handleApply=() => {
        clearApplyTimer();
        applyingRef.current=true;
        setApplying(true);
        setApplyError(null);
        sendMessage('SAVE_SETTINGS',buildPayload());
        applyTimerRef.current=window.setTimeout(() => {
            applyTimerRef.current=null;
            applyingRef.current=false;
            setApplying(false);
            setApplyError(t('lng_settings_confirmed_application_no_response_check_local'));
        },APPLY_TIMEOUT_MS);
    };

    const handleCancel=() => {
        if(applying) return;
        // Правки выбрасываются молча — просим подтверждение (window.confirm
        // в WebView2 отключён).
        if(dirty&&!confirmCancel) {
            setConfirmCancel(true);
            clearCancelTimer();
            cancelTimerRef.current=window.setTimeout(() => {
                cancelTimerRef.current=null;
                setConfirmCancel(false);
            },CANCEL_CONFIRM_MS);
            return;
        }
        onClose();
    };

    const autoSaveOptions=INTERVALS.some((iv) => iv.minutes===autoSave)
        ? INTERVALS
        : [{label: 'lng_min_current_value',minutes: autoSave},...INTERVALS];
    const syncOptions=[0,2].indexOf(sync)>=0
        ? null
        : {value: sync,label: 'lng_mode_current_value'};
    const languageOptionsBase=languageAvailable.some((l) => l.code===languageCode)
        ? languageAvailable
        : [{code: languageCode,name: languageCode},...languageAvailable];
    // \debug всегда последним; из available убираем возможный дубль.
    const languageOptions=[
        ...languageOptionsBase.filter((l) => l.code!==DEBUG_LANGUAGE.code),
        DEBUG_LANGUAGE,
    ];

    return (
        <>
        <Modal
            title={t('lng_settings')}
            className="settings-modal"
            onClose={handleCancel}
            footer={
                <>
                    <button className="modal-btn" onClick={handleCancel} disabled={applying}>
                        {confirmCancel? t('lng_really_cancel'):t('lng_cancel')}
                    </button>
                    <button
                        className="modal-btn primary"
                        onClick={handleApply}
                        disabled={loading||applying}
                    >
                        {applying? t('lng_applying'):t('lng_apply')}
                    </button>
                </>
            }
        >
            <div className="settings-layout">
                <nav className="dlg-tabs" role="tablist" aria-label={t('lng_settings_sections')}>
                    <button role="tab" aria-selected={tab==='general'} className={`dlg-tab${tab==='general'? ' active':''}`} onClick={() => setTab('general')}>{t('lng_general')}</button>
                    <button role="tab" aria-selected={tab==='tasks'} className={`dlg-tab${tab==='tasks'? ' active':''}`} onClick={() => setTab('tasks')}>{t('lng_tasks')}</button>
                    <button role="tab" aria-selected={tab==='markdown'} className={`dlg-tab${tab==='markdown'? ' active':''}`} onClick={() => setTab('markdown')}>Markdown</button>
                    <button role="tab" aria-selected={tab==='server'} className={`dlg-tab${tab==='server'? ' active':''}`} onClick={() => setTab('server')}>{t('lng_taskas_server')}</button>
                </nav>

                <div className="settings-content">
                {applyError&&(
                    <div className="modal-error" role="alert">{applyError}</div>
                )}

                {loading? (
                    <div className="modal-label">{t('lng_loading')}</div>
                ) : (
                    <>
                    {tab==='general'&&(
                        <>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-autosave">{t('lng_autosave_interval')}</label>
                                <select
                                    id="taskas-set-autosave"
                                    className="modal-input"
                                    value={autoSave}
                                    onChange={(e) => setAutoSave(parseInt(e.target.value,10))}
                                >
                                    {autoSaveOptions.map((iv) => (
                                        <option key={iv.minutes} value={iv.minutes}>{t(iv.label,{minutes:iv.minutes})}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="modal-field-row">
                                <label className="modal-checkbox">
                                    <input type="checkbox" checked={saveOnExit} onChange={(e) => setSaveOnExit(e.target.checked)} />
                                    {t('lng_save_exit')}
                                </label>
                            </div>
                            <div className="modal-field-row">
                                <label className="modal-checkbox">
                                    <input type="checkbox" checked={hideCompleted} onChange={(e) => setHideCompleted(e.target.checked)} />
                                    {t('lng_hide_completed_tasks')}
                                </label>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-sync">{t('lng_sync_2')}</label>
                                <select
                                    id="taskas-set-sync"
                                    className="modal-input"
                                    value={sync}
                                    onChange={(e) => setSync(parseInt(e.target.value,10))}
                                >
                                    {syncOptions&&<option value={syncOptions.value}>{t(syncOptions.label,{n:syncOptions.value})}</option>}
                                    <option value={0}>{t('lng_offline_local_copy')}</option>
                                    <option value={2}>{t('lng_taskas_server')}</option>
                                </select>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-language">{t('lng_language')}</label>
                                <select
                                    id="taskas-set-language"
                                    className="modal-input"
                                    value={languageCode}
                                    onChange={(e) => setLanguageCode(e.target.value)}
                                >
                                    {languageOptions.map((l) => (
                                        <option key={l.code} value={l.code}>{l.name}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-theme">{t('lng_theme')}</label>
                                <select
                                    id="taskas-set-theme"
                                    className="modal-input"
                                    value={themeCurrent}
                                    onChange={(e) => setThemeCurrent(e.target.value)}
                                >
                                    {themeNames.map((n) => (<option key={n} value={n}>{n}</option>))}
                                </select>
                            </div>
                        </>
                    )}

                    {tab==='tasks'&&(
                        <>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-quick-search">
                                    {t('lng_quick_search_key_tasks')}
                                </label>
                                <input
                                    id="taskas-set-quick-search"
                                    className="modal-input"
                                    value={quickSearch}
                                    onChange={(e) => setQuickSearch(e.target.value)}
                                    placeholder={t('lng_quick_search_placeholder')}
                                    autoComplete="off"
                                    spellCheck={false}
                                />
                                <div className="modal-hint">
                                    {t('lng_quick_search_hint')}
                                </div>
                            </div>

                            <div className="modal-field">
                                <div className="modal-section-title">
                                    {t('lng_task_view_board')}
                                </div>
                                <div className="modal-label">
                                    {t('lng_display_columns')}
                                </div>
                                <div className="task-board-columns-grid">
                                    {BOARD_COLUMN_KEYS.map((key) => (
                                        <label className="modal-checkbox" key={key}>
                                            <input
                                                type="checkbox"
                                                checked={boardColumns[key]}
                                                onChange={(e) => setBoardColumns((prev) => ({
                                                    ...prev,
                                                    [key]: e.target.checked,
                                                }))}
                                            />
                                            {t(BOARD_COLUMN_LABEL_KEYS[key])}
                                        </label>
                                    ))}
                                </div>
                                <div className="modal-hint">
                                    {t('lng_board_columns_hint')}
                                </div>
                            </div>

                            <div className="modal-field">
                                <div className="task-toggle-row">
                                    <label className="task-toggle-label" htmlFor="taskas-set-board-fixed-width">
                                        {t('lng_board_fixed_width')}
                                    </label>
                                    <label className="task-toggle">
                                        <input
                                            id="taskas-set-board-fixed-width"
                                            type="checkbox"
                                            role="switch"
                                            checked={boardFixedWidth.enabled}
                                            onChange={(e) => setBoardFixedWidth((prev) => ({
                                                ...prev,
                                                enabled: e.target.checked,
                                            }))}
                                        />
                                        <span className="task-toggle-track" aria-hidden="true">
                                            <span className="task-toggle-thumb" />
                                        </span>
                                    </label>
                                </div>
                                <div className="task-scale-control">
                                    <span className="task-scale-end">{BOARD_FIXED_WIDTH_MIN} px</span>
                                    <input
                                        id="taskas-set-board-fixed-width-px"
                                        className="task-scale-slider"
                                        type="range"
                                        min={BOARD_FIXED_WIDTH_MIN}
                                        max={BOARD_FIXED_WIDTH_MAX}
                                        step={BOARD_FIXED_WIDTH_STEP}
                                        value={boardFixedWidth.width}
                                        onChange={(e) => {
                                            const width=Number(e.target.value);
                                            setBoardFixedWidth((prev) => ({...prev,width}));
                                        }}
                                        disabled={!boardFixedWidth.enabled}
                                        aria-label={t('lng_board_column_width')}
                                    />
                                    <span className="task-scale-end">{BOARD_FIXED_WIDTH_MAX} px</span>
                                    <span className="task-scale-value">{boardFixedWidth.width} px</span>
                                </div>
                                <div className="modal-hint">
                                    {t('lng_board_fixed_width_hint')}
                                </div>
                            </div>

                            <div className="modal-field">
                                <div className="modal-label">
                                    {t('lng_board_custom_columns')}
                                </div>
                                <div
                                    className="task-custom-columns-field"
                                    role="group"
                                    aria-label={t('lng_board_custom_columns')}
                                >
                                    {customColumns.map((column) => (
                                        <span className="task-custom-column-chip" key={column.id}>
                                            <span
                                                className="task-custom-column-dot"
                                                style={{backgroundColor: column.color}}
                                                aria-hidden="true"
                                            />
                                            <span className="task-custom-column-text" title={column.query}>
                                                {column.query}
                                            </span>
                                            <button
                                                type="button"
                                                className="task-custom-column-remove"
                                                title={t('lng_remove_custom_column',{name: column.query})}
                                                aria-label={t('lng_remove_custom_column',{name: column.query})}
                                                onClick={() => setCustomColumns((prev) =>
                                                    prev.filter((x) => x.id!==column.id)
                                                )}
                                            >
                                                ×
                                            </button>
                                        </span>
                                    ))}
                                    <button
                                        type="button"
                                        className="task-custom-columns-add"
                                        title={t('lng_add_custom_column')}
                                        aria-label={t('lng_add_custom_column')}
                                        onClick={() => setShowColumnDialog(true)}
                                    >
                                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none"
                                            stroke="currentColor" strokeWidth="2" strokeLinecap="round"
                                            aria-hidden="true">
                                            <path d="M12 5v14M5 12h14" />
                                        </svg>
                                    </button>
                                </div>
                                <div className="modal-hint">
                                    {t('lng_board_custom_columns_hint')}
                                </div>
                            </div>

                            <div className="modal-field">
                                <label className="modal-section-title" htmlFor="taskas-set-tasks-scale">
                                    {t('lng_scale')}
                                </label>
                                <div className="task-scale-control">
                                    <span className="task-scale-end">{TASK_SCALE_MIN}%</span>
                                    <input
                                        id="taskas-set-tasks-scale"
                                        className="task-scale-slider"
                                        type="range"
                                        min={TASK_SCALE_MIN}
                                        max={TASK_SCALE_MAX}
                                        step={1}
                                        value={taskScale}
                                        onChange={(e) => {
                                            const value=Number(e.target.value);
                                            setTaskScale(value);
                                            onPreviewTaskScale?.(value);
                                        }}
                                        aria-label={t('lng_scale')}
                                    />
                                    <span className="task-scale-end">{TASK_SCALE_MAX}%</span>
                                    <span className="task-scale-value">{taskScale}%</span>
                                </div>
                                <div className="modal-hint">
                                    {t('lng_scale_tasks_hint')}
                                </div>
                            </div>
                        </>
                    )}

                    {tab==='markdown'&&(
                        <>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-css">{t('lng_additional_css_files_comma_separated')}</label>
                                <input
                                    id="taskas-set-css"
                                    className="modal-input"
                                    value={cssFiles}
                                    onChange={(e) => setCssFiles(e.target.value)}
                                    placeholder="my.css,notes.css"
                                />
                                <div className="modal-hint">
                                    {t('lng_files_looked_up_program_folder_next_exe_apply')}
                                </div>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-js">{t('lng_additional_js_files_comma_separated')}</label>
                                <input
                                    id="taskas-set-js"
                                    className="modal-input"
                                    value={jsFiles}
                                    onChange={(e) => setJsFiles(e.target.value)}
                                    placeholder="my.js"
                                />
                            </div>
                            <div className="modal-field-row">
                                <label className="modal-checkbox">
                                    <input
                                        type="checkbox"
                                        checked={jsEnabled}
                                        onChange={(e) => setJsEnabled(e.target.checked)}
                                    />
                                    {t('lng_allow_running_js_files')}
                                </label>
                            </div>
                            <div className="modal-hint">
                                {t('lng_custom_js_runs_inside_application_full_access_ipc')}
                            </div>
                        </>
                    )}

                    {tab==='server'&&(
                        <>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-serverurl">{t('lng_server_address')}</label>
                                <input
                                    id="taskas-set-serverurl"
                                    className="modal-input"
                                    value={serverUrl}
                                    placeholder="https://example.com/taskas"
                                    autoComplete="off"
                                    spellCheck={false}
                                    onChange={(e) => {
                                        setServerUrl(e.target.value);
                                        setServerTest(null);
                                    }}
                                />
                                <div className="modal-hint">
                                    {t('lng_server_root_path_specified_example_https_example_com')}
                                </div>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-serverlogin">{t('lng_login')}</label>
                                <input
                                    id="taskas-set-serverlogin"
                                    className="modal-input"
                                    value={serverLogin}
                                    autoComplete="off"
                                    spellCheck={false}
                                    onChange={(e) => {
                                        setServerLogin(e.target.value);
                                        setServerTest(null);
                                    }}
                                />
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-serverpass">{t('lng_password')}</label>
                                <input
                                    id="taskas-set-serverpass"
                                    className="modal-input"
                                    type="password"
                                    value={serverPassword}
                                    placeholder={serverPasswordSet
                                        ? t('lng_password_set_enter_new_one_replace')
                                        : t('lng_no_password_set')}
                                    autoComplete="new-password"
                                    spellCheck={false}
                                    data-1p-ignore
                                    onChange={(e) => {
                                        setServerPassword(e.target.value);
                                        setServerTest(null);
                                    }}
                                />
                                <div className="modal-hint">
                                    {serverPasswordSet
                                        ? t('lng_password_already_set_leave_field_empty_keep_current')
                                        : t('lng_no_password_set_enter_taskas_server_password')}
                                </div>
                            </div>
                            <div className="modal-field">
                                <button className="modal-btn" onClick={handleTest} disabled={serverTesting} aria-busy={serverTesting}>
                                    {serverTesting? t('lng_checking') : t('lng_test_connection')}
                                </button>
                                {serverTest&&(
                                    <div
                                        className="modal-hint"
                                        role="status"
                                        style={{color: serverTest.ok? 'var(--taskas-priority-low)' : 'var(--taskas-error)'}}
                                    >
                                        {serverTest.message}
                                    </div>
                                )}
                            </div>
                            <div className="modal-hint">
                                {t('lng_password_stored_local_sqlite_database_plain_text_restrict')}
                            </div>
                        </>
                    )}
                </>
            )}
                </div>
            </div>
        </Modal>
        {showColumnDialog&&(
            <CustomColumnDialog
                onClose={() => setShowColumnDialog(false)}
                onAdd={(column) => {
                    setCustomColumns((prev) => [...prev, {
                        id: createCustomColumnId(),
                        query: column.query,
                        color: column.color,
                    }]);
                }}
            />
        )}
        </>
    );
};

export default SettingsDialog;
