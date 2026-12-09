// App.tsx — корневой компонент.
import React,{useCallback,useEffect,useRef,useState} from 'react';
import {sendMessage,onMessage} from './ipc';
import {TasksProvider,useTasks} from './store/tasks';
import {NotesProvider,useNotes} from './store/notes';
import {ShareProvider} from './store/share';
import {ThemeProvider} from './store/theme';
import {SyncStatusProvider,useSyncStatus} from './store/syncStatus';
import {DataLoadProvider,useDataLoad,DataLoadSectionError} from './store/dataLoad';
import TaskList from './components/TaskList';
import TaskSearchBar from './components/TaskSearchBar';
import TaskFilterChips,{TaskFilterType} from './components/TaskFilterChips';
import CalendarPanel from './components/CalendarPanel';
import TagCloud from './components/TagCloud';
import NotesPanel from './components/NotesPanel';
import NoteWindow from './components/NoteWindow';
import SharePanel from './components/SharePanel';
import StatusBar from './components/StatusBar';
import AddEditTaskDialog from './components/dialogs/AddEditTaskDialog';
import SettingsDialog from './components/dialogs/SettingsDialog';
import {TabItem} from './components/Tabs';
import {Task,isSETTINGS,isWINDOW_STATE,isMARKDOWN_EXTRAS,isNOTE_TEXT,MarkdownAsset} from './ipc/types';
import {YMD} from './lib/calendar';

type Tab='tasks'|'notes'|'calendar'|'tags'|'share';

// Сколько ждём «осмысленной» синхронизации, прежде чем разблокировать UI.
// Иначе зависший на середине стадии обмен делает приложение read-only
// до перезапуска.
const SYNC_STUCK_MS=120000;

// ---------- Пользовательские JS-ошибки и баннер ----------
type ScriptIssue={name: string; message: string};

// Текст постоянного баннера SAFE-01: сообщение C++ + резервная копия +
// просьба перезапустить приложение. Дубли не добавляем.
function dataLoadBannerText(err: DataLoadSectionError): string {
    const parts=[err.message];
    if(err.backupPath&&!err.message.includes(err.backupPath)) {
        parts.push(`Резервная копия: ${err.backupPath}.`);
    }
    if(!/перезапуст/i.test(err.message)) {
        parts.push('Устраните причину и перезапустите приложение.');
    }
    return parts.join(' ');
}

// SAFE-01 (t46/t47): fallback-окно заметки может получить ошибку загрузки
// ещё до IPC — из window.__taskas_note_load_error (BuildFullHtml).
interface EmbeddedNoteLoadError {
    message?: string;
    backupPath?: string;
}

function embeddedNoteLoadError(): EmbeddedNoteLoadError|undefined {
    return (window as unknown as {__taskas_note_load_error?: EmbeddedNoteLoadError}).__taskas_note_load_error;
}

function noteBlockedText(message?: string, backupPath?: string): string|null {
    if(!message&&!backupPath) return null;
    let msg=(message??'').trim();
    if(!msg) {
        msg='Данные заметок не загружены: файл повреждён, запись заблокирована.';
    }
    if(backupPath&&!msg.includes(backupPath)) {
        msg+=` Резервная копия: ${backupPath}.`;
    }
    if(!/перезапуст/i.test(msg)) {
        msg+=' Устраните причину и перезапустите приложение.';
    }
    return msg;
}

const StandaloneNoteWindow: React.FC<{noteId: string}>=({noteId}) => {
    const {notes,loading,loadError}=useNotes();
    // SAFE-01: если SETTINGS/SYNC_STATUS уже принесли флаг notes, тоже
    // показываем причину (fallback, если embedded-переменной нет).
    const {notes: dataLoadNotes}=useDataLoad();
    // Если список заметок не пришёл вовсе, не показываем вечное «Загрузка...».
    const [waitedTooLong,setWaitedTooLong]=useState(false);
    useEffect(() => {
        const t=window.setTimeout(() => setWaitedTooLong(true),6000);
        return () => window.clearTimeout(t);
    },[]);

    const embedded=embeddedNoteLoadError();
    const blockedMessage=noteBlockedText(
        embedded?.message??loadError?.message??dataLoadNotes?.message,
        embedded?.backupPath??loadError?.backupPath??dataLoadNotes?.backupPath
    );

    // t47: если заметки нет в списке и флагов нет, уточняем у C++ через
    // GET_NOTE_TEXT — при повреждённом notes_local.json ответ несёт
    // dataLoadError/error (t46), а не «заметка удалена».
    const note=notes.find((n) => n.id===noteId);
    const [probeBlocked,setProbeBlocked]=useState<string|null>(null);
    const [probeDone,setProbeDone]=useState(false);
    useEffect(() => {
        if(note||blockedMessage||loading) return;
        let cancelled=false;
        const off=onMessage((msg) => {
            if(cancelled) return;
            if(isNOTE_TEXT(msg)&&msg.payload.id===noteId) {
                const blocked=noteBlockedText(msg.payload.error,msg.payload.backupPath);
                if(blocked) setProbeBlocked(blocked);
                setProbeDone(true);
            }
        });
        sendMessage('GET_NOTE_TEXT',{id: noteId});
        // Старый C++/нет ответа — не держим «Загрузка...» дольше 1.2 с.
        const t=window.setTimeout(() => { if(!cancelled) setProbeDone(true); },1200);
        return () => {
            cancelled=true;
            off();
            window.clearTimeout(t);
        };
    },[note,blockedMessage,loading,noteId]);

    const effectiveBlocked=blockedMessage??probeBlocked;

    // SAFE-01 (t46): notes_local.json повреждён — вместо «Заметка не найдена»
    // постоянный баннер и read-only-состояние (редактора нет вовсе).
    if(effectiveBlocked) {
        return (
            <div className="note-safe-fallback">
                <div className="note-safe-banner" role="alert">
                    <div>{effectiveBlocked}</div>
                    <div className="note-safe-banner-hint">
                        Запись недоступна: данные заметок не загружены.
                        Окно можно закрыть — изменения не сохраняются.
                    </div>
                </div>
                <div className="note-safe-status" role="status">
                    Запись недоступна: данные заметок не загружены
                </div>
            </div>
        );
    }

    if(!note) {
        if((loading||!probeDone)&&!waitedTooLong) {
            return <div style={{padding: 20,color: 'var(--taskas-text)'}}>Загрузка...</div>;
        }
        return (
            <div style={{padding: 20,color: 'var(--taskas-text)'}}>
                <div>Заметка не найдена (возможно, она удалена).</div>
                <button className="modal-btn" style={{marginTop: 12}} onClick={() => window.close()}>
                    Закрыть
                </button>
            </div>
        );
    }
    return (
        <div style={{height: '100vh',width: '100vw',background: 'var(--taskas-bg)',display: 'flex',flexDirection: 'column'}}>
            <NoteWindow note={note} onClose={() => window.close()} standalone/>
        </div>
    );
};

// =============================================================
// Пользовательские CSS/JS из настроек Markdown.
//
// WebView2 не имеет прямого доступа к диску (страница открыта через
// NavigateToString), поэтому файлы читает C++ и присылает содержимое
// сообщением MARKDOWN_EXTRAS. Здесь оно внедряется в страницу:
//   * CSS — в <style id="taskas-md-user-css"> (обновляется при смене настроек);
//   * JS  — только при явном разрешении (markdown.JsEnabled в настройках).
//
// Важно: пользовательский JS исполняется с полным доступом к IPC, а в
// ответе SETTINGS приходят секреты (пароль сервера). Поэтому
// без явного чекбокса в настройках скрипты не запускаются, а ошибки
// исполнения показываются в интерфейсе, а не только в консоли.
// =============================================================

let injectedJsSignature: string|null=null;

function applyMarkdownExtras(
    assets: {css: MarkdownAsset[]; js: MarkdownAsset[]},
    jsEnabled: boolean,
    onIssue: (issue: ScriptIssue) => void
): void {
    for(const a of [...assets.css,...assets.js]) {
        if(a.error) {
            console.warn(`[markdown] ${a.name}: ${a.error}`);
            onIssue({name: a.name,message: a.error});
        }
    }

    const cssText=assets.css
        .filter((a) => a.text)
        .map((a) => `/* ${a.name} */\n${a.text}`)
        .join('\n');

    let styleEl=document.getElementById('taskas-md-user-css') as HTMLStyleElement|null;
    if(!styleEl) {
        styleEl=document.createElement('style');
        styleEl.id='taskas-md-user-css';
        document.head.appendChild(styleEl);
    }
    styleEl.textContent=cssText;

    const jsText=assets.js
        .filter((a) => a.text)
        .map((a) => a.text)
        .join('\n;\n');
    if(!jsEnabled) {
        // Разрешение снято — при следующем включении код должен выполниться.
        injectedJsSignature=null;
        // Отдельный баннер здесь не нужен: состояние объясняет чекбокс
        // в настройках (Markdown → «Разрешить выполнение JS из файлов»).
        return;
    }
    if(!jsText||jsText===injectedJsSignature) return;
    injectedJsSignature=jsText;
    try {
        const script=document.createElement('script');
        // Оборачиваем в функцию: try/catch вокруг appendChild НЕ ловит
        // исключения самого пользовательского кода.
        script.textContent=
            '(function(){try{\n'+jsText+
            '\n}catch(e){window.dispatchEvent(new CustomEvent("taskas-userjs-error",'+
            '{detail:{message:(e&&e.message)||String(e)}}));}})();';
        document.body.appendChild(script);
        script.remove();   // код уже выполнен
    } catch(e) {
        onIssue({name: 'markdown',message: String(e)});
    }
}

const MarkdownExtras: React.FC<{onIssue: (issue: ScriptIssue) => void}>=({onIssue}) => {
    const extrasRef=useRef<{css: MarkdownAsset[]; js: MarkdownAsset[]}|null>(null);
    const jsEnabledRef=useRef(false);
    // Настройки приходят от нескольких провайдеров (тема, задачи, диалог):
    // перечитываем файлы только при изменении секции markdown, чтобы не
    // дёргать диск на каждый SETTINGS.
    const markdownSigRef=useRef<string|null>(null);
    const onIssueRef=useRef(onIssue);
    onIssueRef.current=onIssue;

    const tryApply=() => {
        if(!extrasRef.current) return;
        applyMarkdownExtras(extrasRef.current,jsEnabledRef.current,(i) => onIssueRef.current(i));
    };

    useEffect(() => {
        const onUserJsError=(e: Event) => {
            const detail=(e as CustomEvent<{message?: string}>).detail;
            onIssueRef.current({name: 'markdown',message: detail?.message||'ошибка исполнения'});
        };
        window.addEventListener('taskas-userjs-error',onUserJsError);

        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                // До появления поля в старых сборках C++ считаем false.
                jsEnabledRef.current=msg.payload.markdown?.JsEnabled===true;
                const sig=[
                    msg.payload.markdown?.CssFiles??'',
                    msg.payload.markdown?.JsFiles??'',
                    jsEnabledRef.current? '1':'0',
                ].join('|');
                if(sig!==markdownSigRef.current) {
                    markdownSigRef.current=sig;
                    // Настройки могли измениться — перечитываем файлы.
                    sendMessage('GET_MARKDOWN_EXTRAS');
                }
                tryApply();
            } else if(isMARKDOWN_EXTRAS(msg)) {
                extrasRef.current=msg.payload;
                tryApply();
            }
        });
        sendMessage('GET_SETTINGS');
        sendMessage('GET_MARKDOWN_EXTRAS');
        return () => {
            off();
            window.removeEventListener('taskas-userjs-error',onUserJsError);
        };
    },[]);
    return null;
};

const AppInner: React.FC=() => {
    const [tab,setTab]=useState<Tab>('tasks');
    const [taskFilter,setTaskFilter]=useState<TaskFilterType>('all');
    const {tasks,setSearchQuery}=useTasks();
    // SAFE-01 (t40): повреждённые локальные JSON блокируют запись.
    const {tasks: tasksLoadError,notes: notesLoadError,tasksBlocked,notesBlocked}=useDataLoad();

    const [showAdd,setShowAdd]=useState(false);
    const [addDate,setAddDate]=useState<YMD|null>(null);
    const [showSettings,setShowSettings]=useState(false);
    const [editingTaskId,setEditingTaskId]=useState<string|null>(null);
    const [appVersion,setAppVersion]=useState('');
    const [maximized,setMaximized]=useState(false);

    // Версия и состояние окна для кастомной шапки (без нативного заголовка).
    useEffect(() => {
        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                setAppVersion(msg.payload.version??'');
            } else if(isWINDOW_STATE(msg)) {
                setMaximized(msg.payload.maximized);
            }
        });
        sendMessage('GET_SETTINGS');
        sendMessage('WINDOW_GET_STATE');
        return off;
    },[]);

    const noteIdFromUrl=(window as any).__taskas_note_id as string|undefined;

    const {status: syncStatus}=useSyncStatus();
    const isSyncing=syncStatus
        ? syncStatus.stage>=1&&syncStatus.stage<=6
        :false;

    // Предохранитель: если стадия синхронизации не менялась N секунд,
    // считаем её зависшей и возвращаем возможность работать.
    const [syncStuck,setSyncStuck]=useState(false);
    const stageKey=`${syncStatus?.stage??0}:${syncStatus?.stageCur??0}`;
    useEffect(() => {
        if(!isSyncing) {
            setSyncStuck(false);
            return;
        }
        const t=window.setTimeout(() => setSyncStuck(true),SYNC_STUCK_MS);
        return () => window.clearTimeout(t);
        // eslint-disable-next-line react-hooks/exhaustive-deps
    },[isSyncing,stageKey]);

    // Блокируем действия только пока синхронизация «живая».
    const uiLocked=isSyncing&&!syncStuck;
    // SAFE-01: ошибка загрузки данных блокирует запись даже без синхронизации.
    const taskWriteLocked=uiLocked||tasksBlocked;
    const notesWriteLocked=uiLocked||notesBlocked;
    const taskWriteLockedRef=useRef(false);
    taskWriteLockedRef.current=taskWriteLocked;

    useEffect(() => {
        const w=window as unknown as {
            __taskas_openEditTask?: (id: string) => void;
        };
        w.__taskas_openEditTask=(id: string) => {
            // SAFE-01: из календаря/строки нельзя открыть редактор, пока
            // данные не загружены (запись всё равно заблокирована в C++).
            if(taskWriteLockedRef.current) return;
            setEditingTaskId(id);
        };
        return () => {
            if(w.__taskas_openEditTask) delete w.__taskas_openEditTask;
        };
    },[]);

    const handleSelectTag=useCallback((tag: string) => {
        setSearchQuery(tag);
        setTab('tasks');
    },[setSearchQuery]);

    // Стабильные обработчики: иначе React.memo на TaskRow не работает —
    // каждая строка перерисовывается при любом рендере списка.
    const handleEditTask=useCallback((id: string) => {
        if(taskWriteLockedRef.current) return;
        setEditingTaskId(id);
    },[]);
    const handleSelectTagInList=useCallback((tag: string) => {
        setSearchQuery(tag);
    },[setSearchQuery]);

    const editingTask: Task|null=
        editingTaskId? tasks.find((t) => t.id===editingTaskId)??null:null;

    // Условный return — только после всех хуков (иначе при динамическом
    // note id React меняет число хуков между рендерами).
    if(noteIdFromUrl) {
        return <StandaloneNoteWindow noteId={noteIdFromUrl} />;
    }

    const stageHint=syncStatus?.stage ? `Стадия ${syncStatus.stage}` : '';

    const handleHeaderMouseDown=(e: React.MouseEvent<HTMLElement>) => {
        if(e.button!==0) return;
        const t=e.target as HTMLElement|null;
        if(t&&t.closest('button, a, input, select, textarea, [role="tab"], .top-actions, .top-tabs')) {
            return;
        }
        sendMessage('WINDOW_DRAG');
    };

    return (
        <div className="app app-full">
            <header className="app-header" onMouseDown={handleHeaderMouseDown}>
                <div className="top-brand" aria-label="Taskas">
                    <svg className="top-brand-icon" width="30" height="30" viewBox="0 0 24 24"
                        fill="currentColor" aria-hidden="true">
                        <path d="M9.3 20.6 2 13.3l3.25-3.25 4.05 4.05L18.75 4.2 22 7.45 9.3 20.6Z" />
                    </svg>
                    <div className="top-brand-text">
                        {appVersion&&<span className="top-brand-version">v {appVersion}</span>}
                        <span className="top-brand-name">Taskas</span>
                    </div>
                </div>

                <nav className="top-tabs" role="tablist" aria-label="Разделы приложения">
                    <TabItem label="Задачи" isActive={tab==='tasks'} onClick={() => setTab('tasks')} />
                    <TabItem label="Заметки" isActive={tab==='notes'} onClick={() => setTab('notes')} />
                    <TabItem label="Календарь" isActive={tab==='calendar'} onClick={() => setTab('calendar')} />
                    <TabItem label="Метки/хештеги" isActive={tab==='tags'} onClick={() => setTab('tags')} />
                    <TabItem label="Обмен" isActive={tab==='share'} onClick={() => setTab('share')} />
                </nav>

                <div className="top-actions">
                    <button
                        className={`top-tab top-tab-settings${isSyncing? ' syncing':''}`}
                        onClick={() => sendMessage('MANUAL_SYNC')}
                        disabled={isSyncing&&!syncStuck}
                        aria-busy={isSyncing}
                        aria-label={isSyncing? 'Синхронизация выполняется':'Синхронизировать'}
                        title={isSyncing? `Синхронизация выполняется${stageHint? ' ('+stageHint+')':''}`: 'Синхронизировать'}
                    >
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                            <polyline points="23 4 23 10 17 10"></polyline>
                            <polyline points="1 20 1 14 7 14"></polyline>
                            <path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"></path>
                        </svg>
                    </button>
                    <button
                        className="top-tab top-tab-settings"
                        onClick={() => setShowSettings(true)}
                        title="Настройки"
                        aria-label="Настройки"
                    >
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                            <circle cx="12" cy="12" r="3"></circle>
                            <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 0 2 2 0 0 1 0 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z"></path>
                        </svg>
                    </button>
                    <span className="win-sep" aria-hidden="true" />
                    <div className="window-controls" role="group" aria-label="Окно">
                        <button
                            className="win-btn"
                            onClick={() => sendMessage('WINDOW_MINIMIZE')}
                            title="Свернуть окно"
                            aria-label="Свернуть окно"
                        >
                            <svg width="10" height="10" viewBox="0 0 10 10" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round"><path d="M2 5h6" /></svg>
                        </button>
                        <button
                            className="win-btn"
                            onClick={() => sendMessage('WINDOW_TOGGLE_MAXIMIZE')}
                            title={maximized? 'Восстановить окно':'Развернуть окно'}
                            aria-label={maximized? 'Восстановить окно':'Развернуть окно'}
                        >
                            {maximized?(
                                <svg width="10" height="10" viewBox="0 0 10 10" fill="none" stroke="currentColor" strokeWidth="1.15"><rect x="1.5" y="3.5" width="5" height="5" rx="0.4" /><path d="M3.5 3.5v-2h5v5h-2" /></svg>
                            ):(
                                <svg width="10" height="10" viewBox="0 0 10 10" fill="none" stroke="currentColor" strokeWidth="1.15"><rect x="2.1" y="2.1" width="5.8" height="5.8" rx="0.4" /></svg>
                            )}
                        </button>
                        <button
                            className="win-btn close"
                            onClick={() => sendMessage('WINDOW_CLOSE')}
                            title="Закрыть окно"
                            aria-label="Закрыть окно"
                        >
                            <svg width="10" height="10" viewBox="0 0 10 10" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round"><path d="M2.2 2.2l5.6 5.6M7.8 2.2 2.2 7.8" /></svg>
                        </button>
                    </div>
                </div>
            </header>

            {(tasksBlocked||notesBlocked)&&(
                <div className="app-alerts app-alerts-safe" data-testid="data-load-error">
                    {tasksBlocked&&tasksLoadError&&(
                        <div className="app-alert app-alert-danger" role="alert">
                            {dataLoadBannerText(tasksLoadError)}
                        </div>
                    )}
                    {notesBlocked&&notesLoadError&&(
                        <div className="app-alert app-alert-danger" role="alert">
                            {dataLoadBannerText(notesLoadError)}
                        </div>
                    )}
                </div>
            )}

            {(syncStuck)&&(
                <div className="app-alerts">
                    <div className="app-alert" role="status">
                        Синхронизация не отвечает — работа продолжается. Нажмите «Синхронизировать» ещё раз или проверьте сеть.
                    </div>
                </div>
            )}

            <div className="tab-content">
                {tab==='tasks'&&(
                    <>
                        <div className="task-toolbar">
                            <TaskSearchBar
                                onAdd={() => { setAddDate(null); setShowAdd(true); }}
                                disabled={taskWriteLocked}
                            />
                            <TaskFilterChips activeFilter={taskFilter} onFilterChange={setTaskFilter} />
                        </div>
                        <div className="tab-content-body">
                            <TaskList
                                onEditTask={handleEditTask}
                                onSelectTag={handleSelectTagInList}
                                disabled={taskWriteLocked}
                                activeFilter={taskFilter}
                                onFilterChange={setTaskFilter}
                            />
                        </div>
                    </>
                )}
                {tab==='notes'&&<NotesPanel disabled={notesWriteLocked} />}
                {tab==='calendar'&&(
                    <CalendarPanel
                        disabled={taskWriteLocked}
                        onAddTask={(d) => { setAddDate(d); setShowAdd(true); }}
                    />
                )}
                {tab==='tags'&&<TagCloud onSelectTag={handleSelectTag} />}
                {tab==='share'&&<SharePanel />}
            </div>

            <StatusBar/>

            {showAdd&&(
                <AddEditTaskDialog
                    initial={null}
                    initialDueDate={addDate}
                    readOnly={taskWriteLocked}
                    onClose={() => { setShowAdd(false); setAddDate(null); }}
                />
            )}
            {editingTaskId&&editingTask&&(
                <AddEditTaskDialog
                    initial={editingTask}
                    readOnly={taskWriteLocked}
                    onClose={() => setEditingTaskId(null)}
                />
            )}
            {showSettings&&<SettingsDialog onClose={() => setShowSettings(false)} />}
        </div>
    );
};

const App: React.FC=() => {
    const [scriptIssues,setScriptIssues]=useState<ScriptIssue[]>([]);
    const handleScriptIssue=useCallback((issue: ScriptIssue) => {
        setScriptIssues((prev) => {
            if(prev.some((p) => p.name===issue.name&&p.message===issue.message)) {
                return prev;
            }
            return [...prev.slice(-4),issue];
        });
    },[]);

    // Баннер общий для обоих окон: MarkdownExtras живёт вне AppInner.
    return (
        <>
            {scriptIssues.length>0&&(
                <div className="app-alerts app-alerts-global">
                    {scriptIssues.map((issue,i) => (
                        <div className="app-alert" role="alert" key={`${issue.name}-${i}`}>
                            Пользовательский JS ({issue.name}): {issue.message}
                            <button
                                className="app-alert-close"
                                onClick={() => setScriptIssues((prev) => prev.filter((_,j) => j!==i))}
                                title="Скрыть"
                                aria-label="Скрыть сообщение"
                            >×</button>
                        </div>
                    ))}
                </div>
            )}
            <ThemeProvider>
                <SyncStatusProvider>
                    <DataLoadProvider>
                        <TasksProvider>
                            <NotesProvider>
                                <ShareProvider>
                                    <MarkdownExtras onIssue={handleScriptIssue} />
                                    <AppInner />
                                </ShareProvider>
                            </NotesProvider>
                        </TasksProvider>
                    </DataLoadProvider>
                </SyncStatusProvider>
            </ThemeProvider>
        </>
    );
};

export default App;
