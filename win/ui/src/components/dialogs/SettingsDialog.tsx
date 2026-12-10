import React,{useEffect,useRef,useState} from 'react';
import Modal from './Modal';
import {SettingsPayload,SettingsSavePayload,isSETTINGS,isSERVER_TEST_RESULT} from '../../ipc/types';
import {sendMessage,onMessage} from '../../ipc';
import './dialogs.css';

type Tab='general'|'markdown'|'server';

const INTERVALS=[
    {label: 'Автосохранение выключено',minutes: 0},
    {label: 'Каждые 3 минуты',minutes: 3},
    {label: 'Каждые 10 минут',minutes: 10},
    {label: 'Каждый 1 час',minutes: 60},
];

// Сколько ждём SERVER_TEST_RESULT и подтверждение SAVE_SETTINGS.
const SERVER_TEST_TIMEOUT_MS=20000;
const APPLY_TIMEOUT_MS=10000;
// Сколько держим подтверждение «Отменить без сохранения».
const CANCEL_CONFIRM_MS=5000;

const SettingsDialog: React.FC<{onClose: () => void}>=({onClose}) => {
    const [tab,setTab]=useState<Tab>('general');
    const [loading,setLoading]=useState(true);

    const [autoSave,setAutoSave]=useState(10);
    const [saveOnExit,setSaveOnExit]=useState(true);
    const [hideCompleted,setHideCompleted]=useState(false);
    const [sync,setSync]=useState(2);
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
        markdown: {CssFiles: cssFiles,JsFiles: jsFiles,JsEnabled: jsEnabled},
        // Пароль отправляем только на замену. Пустое поле = «не менять»,
        // иначе C++ затрёт сохранённый пароль пустой строкой.
        server: {
            url: serverUrl,
            login: serverLogin,
            ...(serverPassword.length>0? {password: serverPassword}: {}),
        },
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
        markdown: {
            CssFiles: p.markdown.CssFiles,
            JsFiles: p.markdown.JsFiles,
            JsEnabled: p.markdown.JsEnabled===true,
        },
        server: {
            url: p.server?.url ?? '',
            login: p.server?.login ?? '',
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
        setCssFiles(p.markdown.CssFiles);
        setJsFiles(p.markdown.JsFiles);
        // Если поля JsEnabled нет в SETTINGS — считаем, что JS запрещён.
        setJsEnabled(p.markdown.JsEnabled===true);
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
                message: `Сервер не ответил за ${Math.round(SERVER_TEST_TIMEOUT_MS/1000)} секунд. Проверьте адрес и сеть.`,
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
            setApplyError('Настройки не подтверждены приложением (нет ответа). Проверьте, что локальное хранилище доступно для записи, и повторите.');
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
        : [{label: `${autoSave} мин (текущее значение)`,minutes: autoSave},...INTERVALS];
    const syncOptions=[0,2].indexOf(sync)>=0
        ? null
        : {value: sync,label: `Режим ${sync} (текущее значение)`};

    return (
        <Modal
            title="Настройки"
            className="settings-modal"
            onClose={handleCancel}
            footer={
                <>
                    <button className="modal-btn" onClick={handleCancel} disabled={applying}>
                        {confirmCancel? 'Точно отменить?':'Отмена'}
                    </button>
                    <button
                        className="modal-btn primary"
                        onClick={handleApply}
                        disabled={loading||applying}
                    >
                        {applying? 'Применение...':'Применить'}
                    </button>
                </>
            }
        >
            <div className="settings-layout">
                <nav className="dlg-tabs" role="tablist" aria-label="Разделы настроек">
                    <button role="tab" aria-selected={tab==='general'} className={`dlg-tab${tab==='general'? ' active':''}`} onClick={() => setTab('general')}>Общие</button>
                    <button role="tab" aria-selected={tab==='markdown'} className={`dlg-tab${tab==='markdown'? ' active':''}`} onClick={() => setTab('markdown')}>Markdown</button>
                    <button role="tab" aria-selected={tab==='server'} className={`dlg-tab${tab==='server'? ' active':''}`} onClick={() => setTab('server')}>Сервер Taskas</button>
                </nav>

                <div className="settings-content">
                {applyError&&(
                    <div className="modal-error" role="alert">{applyError}</div>
                )}

                {loading? (
                    <div className="modal-label">Загрузка...</div>
                ) : (
                    <>
                    {tab==='general'&&(
                        <>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-autosave">Интервал автосохранения: </label>
                                <select
                                    id="taskas-set-autosave"
                                    className="modal-input"
                                    value={autoSave}
                                    onChange={(e) => setAutoSave(parseInt(e.target.value,10))}
                                >
                                    {autoSaveOptions.map((iv) => (
                                        <option key={iv.minutes} value={iv.minutes}>{iv.label}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="modal-field-row">
                                <label className="modal-checkbox">
                                    <input type="checkbox" checked={saveOnExit} onChange={(e) => setSaveOnExit(e.target.checked)} />
                                    Сохранять при выходе
                                </label>
                            </div>
                            <div className="modal-field-row">
                                <label className="modal-checkbox">
                                    <input type="checkbox" checked={hideCompleted} onChange={(e) => setHideCompleted(e.target.checked)} />
                                    Скрывать выполненные задачи
                                </label>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-sync">Синхронизация: </label>
                                <select
                                    id="taskas-set-sync"
                                    className="modal-input"
                                    value={sync}
                                    onChange={(e) => setSync(parseInt(e.target.value,10))}
                                >
                                    {syncOptions&&<option value={syncOptions.value}>{syncOptions.label}</option>}
                                    <option value={0}>Оффлайн(локальная копия)</option>
                                    <option value={2}>Сервер Taskas</option>
                                </select>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-theme">Тема оформления: </label>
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

                    {tab==='markdown'&&(
                        <>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-css">Дополнительные файлы CSS (через запятую): </label>
                                <input
                                    id="taskas-set-css"
                                    className="modal-input"
                                    value={cssFiles}
                                    onChange={(e) => setCssFiles(e.target.value)}
                                    placeholder="my.css,notes.css"
                                />
                                <div className="modal-hint">
                                    Файлы ищутся в папке программы (рядом с .exe). Применяются
                                    ко всему интерфейсу, включая просмотр заметок.
                                </div>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-js">Дополнительные файлы JS (через запятую): </label>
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
                                    Разрешить выполнение JS из файлов
                                </label>
                            </div>
                            <div className="modal-hint">
                                Пользовательский JS исполняется внутри приложения с полным
                                доступом к его IPC: он может читать настройки (включая
                                пароль сервера) и изменять задачи/заметки.
                                Подключайте только доверенные файлы. Пока галочка снята,
                                скрипты не выполняются.
                            </div>
                        </>
                    )}

                    {tab==='server'&&(
                        <>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-serverurl">Адрес сервера: </label>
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
                                    Корень сервера. Можно указать путь: например,
                                    https://example.com/taskas — API добавится автоматически (/api/).
                                </div>
                            </div>
                            <div className="modal-field">
                                <label className="modal-label" htmlFor="taskas-set-serverlogin">Логин: </label>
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
                                <label className="modal-label" htmlFor="taskas-set-serverpass">Пароль: </label>
                                <input
                                    id="taskas-set-serverpass"
                                    className="modal-input"
                                    type="password"
                                    value={serverPassword}
                                    placeholder={serverPasswordSet
                                        ? 'Пароль задан — введите новый, чтобы заменить'
                                        : 'Пароль не задан'}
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
                                        ? 'Пароль уже задан. Оставьте поле пустым, чтобы сохранить текущий'
                                            +' (проверка подключения тоже использует сохранённый),'
                                            +' или введите новый пароль для замены.'
                                        : 'Пароль не задан. Введите пароль сервера Taskas.'}
                                </div>
                            </div>
                            <div className="modal-field">
                                <button className="modal-btn" onClick={handleTest} disabled={serverTesting} aria-busy={serverTesting}>
                                    {serverTesting? 'Проверка...' : 'Проверить подключение'}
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
                                Пароль хранится в локальной базе SQLite открытым текстом — ограничьте доступ к папке программы.
                            </div>
                        </>
                    )}
                </>
            )}
                </div>
            </div>
        </Modal>
    );
};

export default SettingsDialog;
