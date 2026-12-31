// App.tsx — корневой компонент.
import React,{useCallback,useEffect,useRef,useState} from 'react';
import {sendMessage,onMessage} from './ipc';
import {TasksProvider,useTasks} from './store/tasks';
import {NotesProvider} from './store/notes';
import {ShareProvider} from './store/share';
import {CanvasesProvider} from './store/canvases';
import {ThemeProvider} from './store/theme';
import {SyncStatusProvider,useSyncStatus} from './store/syncStatus';
import TaskList from './components/TaskList';
import TaskSearchBar from './components/TaskSearchBar';
import TaskQuickSearchChips from './components/TaskQuickSearchChips';
import TaskFilterChips,{TaskFilterType} from './components/TaskFilterChips';
import CalendarPanel from './components/CalendarPanel';
import TagCloud from './components/TagCloud';
import NotesPanel from './components/NotesPanel';
import NoteWindow from './components/NoteWindow';
import TagSearchWindow from './components/TagSearchWindow';
import SharePanel from './components/SharePanel';
import CanvasPanel from './components/CanvasPanel';
import StatusBar from './components/StatusBar';
import SideRail,{type AppTab} from './components/SideRail';
import TaskBoard from './components/TaskBoard';
import TaskViewSwitch,{type TaskView} from './components/TaskViewSwitch';
import AddEditTaskDialog from './components/dialogs/AddEditTaskDialog';
import SettingsDialog from './components/dialogs/SettingsDialog';
import TaskDateDialog from './components/dialogs/TaskDateDialog';
import {
    Note,NoteTextPayload,Task,
    isERROR,isFLUSH_NOTE,isMARKDOWN_EXTRAS,isNOTE_TEXT,isNOTE_WINDOW_LOAD,isSETTINGS,isWINDOW_STATE,MarkdownAsset,
} from './ipc/types';
import {YMD} from './lib/calendar';
import {
    DEFAULT_BOARD_FIXED_WIDTH,
    DEFAULT_BOARD_COLUMNS,
    DEFAULT_TASK_SCALE,
    hasAnyBoardColumns,
    normalizeBoardFixedWidth,
    normalizeBoardColumns,
    normalizeCustomColumns,
    normalizeTaskScale,
    type BoardFixedWidth,
    type BoardColumns,
    type CustomBoardColumn,
} from './lib/taskDisplay';
import {t} from './i18n';

type Tab=AppTab;

// Сколько ждём «осмысленной» синхронизации, прежде чем разблокировать UI.
// Иначе зависший на середине стадии обмен делает интерфейс нередактируемым
// до перезапуска.
const SYNC_STUCK_MS=120000;

// ---------- Пользовательские JS-ошибки и баннер ----------
type ScriptIssue={name: string; message: string};

const StandaloneNoteWindow: React.FC<{noteId: string}>=({noteId}) => {
    const [payload,setPayload]=useState<NoteTextPayload|null>(null);
    const [loadError,setLoadError]=useState<string|null>(null);
    // Если текст не пришёл вовсе, не показываем вечное «Загрузка...».
    const [waitedTooLong,setWaitedTooLong]=useState(false);
    // Пока редактор не смонтирован (загрузка/заметка не найдена), закрытие
    // всё равно подтверждаем, иначе окно ждёт 5-секундный таймер.
    const editorMountedRef=useRef(false);
    editorMountedRef.current=!!(payload&&payload.found!==false);
    useEffect(() => onMessage((msg) => {
        if(isFLUSH_NOTE(msg)&&!editorMountedRef.current) {
            sendMessage('NOTE_FLUSH_RESULT',{ok:true});
        }
    }),[]);
    useEffect(() => {
        setPayload(null);
        setLoadError(null);
        setWaitedTooLong(false);
        const off=onMessage((msg) => {
            if(isNOTE_TEXT(msg)&&msg.payload.id===noteId) {
                setPayload(msg.payload);
                setLoadError(null);
            } else if(isERROR(msg)&&msg.payload.op==='note_text'&&
                (!msg.payload.id||msg.payload.id===noteId)) {
                setLoadError(msg.payload.message);
            }
        });
        sendMessage('GET_NOTE_TEXT',{id:noteId});
        const t=window.setTimeout(() => setWaitedTooLong(true),6000);
        return () => {
            off();
            window.clearTimeout(t);
        };
    },[noteId]);
    const saveNoteText=useCallback((id: string,title: string,text: string) => {
        sendMessage('SAVE_NOTE_TEXT',{id,title,text});
    },[]);

    if(!payload||payload.found===false) {
        if(!loadError&&!waitedTooLong) {
            return <div style={{padding: 20,color: 'var(--taskas-text)'}}>{t('lng_loading')}</div>;
        }
        return (
            <div style={{padding: 20,color: 'var(--taskas-text)'}}>
                <div>{loadError??t('lng_note_found_may_deleted')}</div>
                <button className="modal-btn" style={{marginTop: 12}} onClick={() => window.close()}>
                    {t('lng_close')}
                </button>
            </div>
        );
    }
    const note: Note={
        id: noteId,
        title: payload.title||noteId,
        folderId: '',
        modified: payload.modified??'',
    };
    return (
        <div style={{height: '100vh',width: '100vw',background: 'var(--taskas-bg)',display: 'flex',flexDirection: 'column'}}>
            <NoteWindow note={note} onClose={() => window.close()} onSaveText={saveNoteText} standalone/>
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
            onIssueRef.current({name: 'markdown',message: detail?.message||t('lng_execution_error')});
        };
        window.addEventListener('taskas-userjs-error',onUserJsError);

        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                // Если поля нет в SETTINGS — считаем false.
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
    const [taskView,setTaskView]=useState<TaskView>('list');
    const [taskFilter,setTaskFilter]=useState<TaskFilterType>('all');
    const {tasks,setSearchQuery,saveTask}=useTasks();

    const [showAdd,setShowAdd]=useState(false);
    const [addDate,setAddDate]=useState<YMD|null>(null);
    const [showSettings,setShowSettings]=useState(false);
    const [editingTaskId,setEditingTaskId]=useState<string|null>(null);
    const [rescheduleTaskId,setRescheduleTaskId]=useState<string|null>(null);
    const [appVersion,setAppVersion]=useState('');
    const [maximized,setMaximized]=useState(false);
    const [headerChecked,setHeaderChecked]=useState(false);
    const [boardColumns,setBoardColumns]=useState<BoardColumns>(DEFAULT_BOARD_COLUMNS);
    const [boardFixedWidth,setBoardFixedWidth]=useState<BoardFixedWidth>(DEFAULT_BOARD_FIXED_WIDTH);
    const [customColumns,setCustomColumns]=useState<CustomBoardColumn[]>([]);
    const [taskScale,setTaskScale]=useState(DEFAULT_TASK_SCALE);
    const [taskScalePreview,setTaskScalePreview]=useState<number|null>(null);
    const [canvasTitle,setCanvasTitle]=useState<string|null>(null);

    // Версия и состояние окна для кастомной шапки (без нативного заголовка).
    useEffect(() => {
        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                setAppVersion(msg.payload.version??'');
                setBoardColumns(normalizeBoardColumns(msg.payload.tasks?.boardColumns));
                setBoardFixedWidth(normalizeBoardFixedWidth(msg.payload.tasks?.boardFixedWidth));
                setCustomColumns(normalizeCustomColumns(msg.payload.tasks?.customColumns));
                setTaskScale(normalizeTaskScale(msg.payload.tasks?.scale));
            } else if(isWINDOW_STATE(msg)) {
                setMaximized(msg.payload.maximized);
            }
        });
        sendMessage('GET_SETTINGS');
        sendMessage('WINDOW_GET_STATE');
        return off;
    },[]);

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
    const uiLockedRef=useRef(false);
    uiLockedRef.current=uiLocked;

    useEffect(() => {
        const w=window as unknown as {
            __taskas_openEditTask?: (id: string) => void;
        };
        w.__taskas_openEditTask=(id: string) => {
            // Из календаря/строки нельзя открыть редактор,
            // пока идёт синхронизация.
            if(uiLockedRef.current) return;
            setEditingTaskId(id);
        };
        return () => {
            if(w.__taskas_openEditTask) delete w.__taskas_openEditTask;
        };
    },[]);

    const handleSelectTag=useCallback((tag: string) => {
        setSearchQuery(tag);
        setTaskView('list');
        setTab('tasks');
    },[setSearchQuery]);

    // Стабильные обработчики: иначе React.memo на TaskRow не работает —
    // каждая строка перерисовывается при любом рендере списка.
    const handleEditTask=useCallback((id: string) => {
        if(uiLockedRef.current) return;
        setEditingTaskId(id);
    },[]);
    const handleRescheduleTask=useCallback((id: string) => {
        if(uiLockedRef.current) return;
        setRescheduleTaskId(id);
    },[]);
    const handleSelectTagInList=useCallback((tag: string) => {
        setSearchQuery(tag);
    },[setSearchQuery]);

    const editingTask: Task|null=
        editingTaskId? tasks.find((t) => t.id===editingTaskId)??null:null;
    const reschedulingTask: Task|null=
        rescheduleTaskId? tasks.find((t) => t.id===rescheduleTaskId)??null:null;

    const boardAvailable=hasAnyBoardColumns(boardColumns,customColumns);
    const effectiveTaskView: TaskView=boardAvailable? taskView:'list';
    // Масштаб обновляется сразу при движении ползунка, но сохраняется только
    // по «Применить». Закрытие/отмена настроек возвращает сохранённое значение.
    const effectiveTaskScale=taskScalePreview??taskScale;
    useEffect(() => {
        if(!boardAvailable&&taskView!=='list') setTaskView('list');
    }, [boardAvailable,taskView]);

    const stageHint=syncStatus?.stage ? t('lng_stage',{stage:syncStatus.stage}) : '';
    const sectionLabel=tab==='tasks'
        ? `${t('lng_tasks')} / ${effectiveTaskView==='board'? t('lng_task_view_board'):t('lng_task_view_list')}`
        : tab==='notes'? t('lng_notes')
        : tab==='canvas'? (canvasTitle? `${t('lng_canvas')} / ${canvasTitle}` : t('lng_canvas'))
        : tab==='calendar'? t('lng_calendar')
        : tab==='tags'? t('lng_nav_labels')
        : t('lng_share');

    const handleHeaderMouseDown=(e: React.MouseEvent<HTMLElement>) => {
        if(e.button!==0) return;
        const t=e.target as HTMLElement|null;
        if(t&&t.closest('button, a, input, select, textarea, [role="tab"], [role="checkbox"], .top-actions')) {
            return;
        }
        sendMessage('WINDOW_DRAG');
    };

    return (
        <div className="app app-full">
            <header className="app-header" onMouseDown={handleHeaderMouseDown}>
                <div className="top-brand" aria-label="Taskas">
                    <div className={`task-checkbox top-brand-checkbox${headerChecked? ' checked':''}`}
                        role="checkbox"
                        aria-checked={headerChecked}
                        aria-label={headerChecked? t('lng_mark_done_3'):t('lng_mark_done')}
                        tabIndex={0}
                        onClick={() => setHeaderChecked((v) => !v)}
                        onKeyDown={(e) => {
                            if(e.key===' '||e.key==='Enter') {
                                e.preventDefault();
                                setHeaderChecked((v) => !v);
                            }
                        }}>
                        {headerChecked&&(
                            <svg width="14" height="14" viewBox="0 0 24 24" fill="none"
                                stroke="currentColor" strokeWidth="3" strokeLinecap="round"
                                strokeLinejoin="round">
                                <polyline points="20 6 9 17 4 12" />
                            </svg>
                        )}
                    </div>
                    <div className="top-brand-text">
                        {appVersion&&<span className="top-brand-version">v {appVersion}</span>}
                        <span className="top-brand-name">Taskas</span>
                    </div>
                </div>

                <div className="top-actions">
                    {tab==='tasks'&&boardAvailable&&(
                        <TaskViewSwitch view={effectiveTaskView} onChange={setTaskView} />
                    )}
                    <button
                        className={`top-tab top-tab-settings${isSyncing? ' syncing':''}`}
                        onClick={() => sendMessage('MANUAL_SYNC')}
                        disabled={isSyncing&&!syncStuck}
                        aria-busy={isSyncing}
                        aria-label={isSyncing? t('lng_syncing'):t('lng_sync')}
                        title={isSyncing
                            ? (stageHint
                                ? t('lng_syncing_3',{stage:stageHint})
                                : t('lng_syncing'))
                            : t('lng_sync')}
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
                        title={t('lng_settings')}
                        aria-label={t('lng_settings')}
                    >
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
                            <circle cx="12" cy="12" r="3"></circle>
                            <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1 0 2.83 2 2 0 0 1-2.83 0l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-2 2 2 2 0 0 1-2-2v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83 0 2 2 0 0 1 0-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1-2-2 2 2 0 0 1 2-2h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 0-2.83 2 2 0 0 1 2.83 0l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 2-2 2 2 0 0 1 2 2v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 0 2 2 0 0 1 0 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 2 2 2 2 0 0 1-2 2h-.09a1.65 1.65 0 0 0-1.51 1z"></path>
                        </svg>
                    </button>
                    <span className="win-sep" aria-hidden="true" />
                    <div className="window-controls" role="group" aria-label={t('lng_window')}>
                        <button
                            className="win-btn"
                            onClick={() => sendMessage('WINDOW_MINIMIZE')}
                            title={t('lng_minimize_window')}
                            aria-label={t('lng_minimize_window')}
                        >
                            <svg width="10" height="10" viewBox="0 0 10 10" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round"><path d="M2 5h6" /></svg>
                        </button>
                        <button
                            className="win-btn"
                            onClick={() => sendMessage('WINDOW_TOGGLE_MAXIMIZE')}
                            title={maximized? t('lng_restore_window'):t('lng_maximize_window')}
                            aria-label={maximized? t('lng_restore_window'):t('lng_maximize_window')}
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
                            title={t('lng_close_window')}
                            aria-label={t('lng_close_window')}
                        >
                            <svg width="10" height="10" viewBox="0 0 10 10" fill="none" stroke="currentColor" strokeWidth="1.25" strokeLinecap="round"><path d="M2.2 2.2l5.6 5.6M7.8 2.2 2.2 7.8" /></svg>
                        </button>
                    </div>
                </div>
            </header>

            {(syncStuck)&&(
                <div className="app-alerts">
                    <div className="app-alert" role="status">
                        {t('lng_sync_responding_work_continues_press_sync_check_network')}
                    </div>
                </div>
            )}

            <div className="app-workspace">
                <SideRail active={tab} onSelect={setTab} />
                <div className="tab-content">
                    {tab==='tasks'&&(
                        <>
                            <div className="task-toolbar">
                                <TaskSearchBar
                                    onAdd={() => { setAddDate(null); setShowAdd(true); }}
                                    disabled={uiLocked}
                                />
                                <TaskFilterChips activeFilter={taskFilter} onFilterChange={setTaskFilter} />
                            </div>
                            <TaskQuickSearchChips />
                            <div
                                className="tab-content-body"
                                style={{'--taskas-tasks-scale': String(effectiveTaskScale/100)} as React.CSSProperties}
                            >
                                {effectiveTaskView==='list'? (
                                    <TaskList
                                        onEditTask={handleEditTask}
                                        onRescheduleTask={handleRescheduleTask}
                                        onSelectTag={handleSelectTagInList}
                                        disabled={uiLocked}
                                        activeFilter={taskFilter}
                                        onFilterChange={setTaskFilter}
                                    />
                                ):(
                                    <TaskBoard
                                        activeFilter={taskFilter}
                                        onEditTask={handleEditTask}
                                        onRescheduleTask={handleRescheduleTask}
                                        onSelectTag={handleSelectTagInList}
                                        onAddTask={(date) => { setAddDate(date); setShowAdd(true); }}
                                        disabled={uiLocked}
                                        boardColumns={boardColumns}
                                        customColumns={customColumns}
                                        boardFixedWidth={boardFixedWidth}
                                    />
                                )}
                            </div>
                        </>
                    )}
                    {tab==='notes'&&<NotesPanel disabled={uiLocked} />}
                    {tab==='canvas'&&(
                        <CanvasPanel disabled={uiLocked} onActiveTitleChange={setCanvasTitle} />
                    )}
                    {tab==='calendar'&&(
                        <CalendarPanel
                            disabled={uiLocked}
                            onAddTask={(d) => { setAddDate(d); setShowAdd(true); }}
                            onRescheduleTask={handleRescheduleTask}
                        />
                    )}
                    {tab==='tags'&&<TagCloud onSelectTag={handleSelectTag} />}
                    {tab==='share'&&<SharePanel />}
                </div>
            </div>

            <StatusBar sectionLabel={sectionLabel}/>

            {showAdd&&(
                <AddEditTaskDialog
                    initial={null}
                    initialDueDate={addDate}
                    onClose={() => { setShowAdd(false); setAddDate(null); }}
                />
            )}
            {editingTaskId&&editingTask&&(
                <AddEditTaskDialog
                    initial={editingTask}
                    onClose={() => setEditingTaskId(null)}
                />
            )}
            {reschedulingTask&&(
                <TaskDateDialog
                    mode="move"
                    taskTitle={reschedulingTask.text}
                    initialDate={reschedulingTask.hasDue
                        ? {
                            year: reschedulingTask.due_year??0,
                            month: reschedulingTask.due_month??0,
                            day: reschedulingTask.due_day??0,
                        }
                        : null}
                    onClose={() => setRescheduleTaskId(null)}
                    onConfirm={(date) => {
                        saveTask({
                            ...reschedulingTask,
                            hasDue: true,
                            due_year: date.year,
                            due_month: date.month,
                            due_day: date.day,
                        });
                        setRescheduleTaskId(null);
                    }}
                />
            )}
            {showSettings&&(
                <SettingsDialog
                    onClose={() => {
                        setShowSettings(false);
                        setTaskScalePreview(null);
                    }}
                    onPreviewTaskScale={(scale) => setTaskScalePreview(normalizeTaskScale(scale))}
                />
            )}
        </div>
    );
};

const App: React.FC=() => {
    const initialNoteId=(window as any).__taskas_note_id as string|undefined;
    const initialTagRaw=(window as any).__taskas_tag as string|undefined;
    const initialTag=typeof initialTagRaw==='string'? initialTagRaw.trim():'';
    const [noteWindow,setNoteWindow]=useState<{id:string;rev:number;token:number}|null>(
        initialNoteId?{id:initialNoteId,rev:0,token:0}:null);
    const [scriptIssues,setScriptIssues]=useState<ScriptIssue[]>([]);

    // C++ переиспользует скрытое окно заметки: по NOTE_WINDOW_LOAD редактор
    // перемонтируется под новый id и заново получает текст.
    useEffect(() => {
        if(!initialNoteId) return;
        return onMessage((msg) => {
            if(isNOTE_WINDOW_LOAD(msg)) {
                const id=msg.payload.id;
                const token=typeof msg.payload.token==='number'? msg.payload.token:0;
                setNoteWindow((prev) => ({id,rev:(prev?.rev??0)+1,token}));
            }
        });
    },[initialNoteId]);

    // UI готов принять новую заметку; после переключения скрытого окна
    // C++ показывает WebView только по этому сигналу.
    useEffect(() => {
        if(!noteWindow) return;
        sendMessage('NOTE_UI_READY',{
            id:noteWindow.id,
            rev:noteWindow.rev,
            token:noteWindow.token,
        });
    },[noteWindow]);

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
                            {t('lng_custom_js',{name:issue.name,message:issue.message})}
                            <button
                                className="app-alert-close"
                                onClick={() => setScriptIssues((prev) => prev.filter((_,j) => j!==i))}
                                title={t('lng_hide')}
                                aria-label={t('lng_hide_message')}
                            >×</button>
                        </div>
                    ))}
                </div>
            )}
            <ThemeProvider>
                {initialTag ? (
                    <TagSearchWindow tag={initialTag}/>
                ) : noteWindow ? (
                    <>
                        <MarkdownExtras onIssue={handleScriptIssue} />
                        <StandaloneNoteWindow
                            key={`${noteWindow.id}:${noteWindow.rev}`}
                            noteId={noteWindow.id}
                        />
                    </>
                ) : (
                    <SyncStatusProvider>
                        <TasksProvider>
                            <NotesProvider>
                                <ShareProvider>
                                    <CanvasesProvider>
                                        <MarkdownExtras onIssue={handleScriptIssue} />
                                        <AppInner />
                                    </CanvasesProvider>
                                </ShareProvider>
                            </NotesProvider>
                        </TasksProvider>
                    </SyncStatusProvider>
                )}
            </ThemeProvider>
        </>
    );
};

export default App;
