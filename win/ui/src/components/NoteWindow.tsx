import React,{useEffect,useRef,useState} from 'react';
import {
    Note,
    isNOTE_TEXT,
    isNOTE_SAVE_RESULT,
    isNOTE_SYNCED,
    isNOTES_UPDATED,
    isFLUSH_NOTE,
    isERROR,
    isNOTE_WINDOW_STATE,
} from '../ipc/types';
import {sendMessage,onMessage} from '../ipc';
import {useNotes} from '../store/notes';
import RenderedMarkdown from '../lib/markdown';
import {
    wrapSelection,
    prefixLines,
    insertBlock,
    insertLink,
    insertTable,
    insertCodeBlock,
    EditResult,
} from '../lib/mdToolbar';
import './notes.css';

interface Props {
    note: Note;
    onClose: () => void;
    initialX?: number;
    initialY?: number;
    standalone?: boolean;
    disabled?: boolean;
}

type SaveState='idle'|'saving'|'saved'|'error'|'conflict';
type SyncState='idle'|'pending'|'synced'|'failed';

// Общий счётчик z-index: клик по окну поднимает его поверх остальных.
let topZ=100;

// SAFE-01 (t43): текст ошибки для окна заметки. Приходит в NOTE_TEXT /
// NOTE_SAVE_RESULT; путь копии обычно уже в тексте C++, отдельное поле —
// на будущее. Возвращает null, если это обычный ответ без ошибки.
function noteBlockedText(payload: {
    error?: string;
    dataLoadError?: boolean;
    backupPath?: string;
}): string|null {
    if(payload.dataLoadError!==true&&!payload.error) return null;
    let msg=(payload.error??'').trim();
    if(!msg) {
        msg='Данные заметок не загружены: файл повреждён, запись заблокирована. '
            +'Устраните причину и перезапустите приложение';
    }
    if(payload.backupPath&&!msg.includes(payload.backupPath)) {
        msg+=` Резервная копия: ${payload.backupPath}.`;
    }
    return msg;
}

function folderPathFromStore(folders: {id:string;parentId:string;name:string}[], folderId?: string): string {
    if(!folderId) return '';
    const parts: string[]=[];
    let cur=folderId;
    const seen=new Set<string>();
    while(cur&&!seen.has(cur)) {
        seen.add(cur);
        const f=folders.find(x => x.id===cur);
        if(!f) break;
        if(f.name) parts.push(f.name);
        cur=f.parentId;
    }
    return parts.reverse().join(' / ');
}

function breadcrumbFromPath(rawPath: string, hasFolder: boolean): string {
    if(!hasFolder) return '';
    // Показываем реальный путь от верхней папки: «Разработка»,
    // «Taskas / markdown», «Разработка / Docs». Без искусственного префикса.
    return rawPath.split(/\s*\/\s*/).filter(Boolean).join(' / ');
}

const NoteWindow: React.FC<Props>=({
    note,
    onClose,
    initialX=60,
    initialY=60,
    standalone=false,
    disabled=false
}) => {
    const {saveNoteText,folders}=useNotes();
    const [tab,setTab]=useState<'edit'|'view'>('view');
    const [maximized,setMaximized]=useState(false);
    const [folderPath,setFolderPath]=useState('');
    const [text,setText]=useState('');
    const [loading,setLoading]=useState(true);
    const [saveState,setSaveState]=useState<SaveState>('idle');
    const [syncState,setSyncState]=useState<SyncState>('idle');
    const [saveError,setSaveError]=useState<string|null>(null);
    const [dirty,setDirty]=useState(false);
    const [loadError,setLoadError]=useState<string|null>(null);
    // SAFE-01 (t43): notes_local.json повреждён — окно только для чтения.
    const [dataLoadError,setDataLoadError]=useState<string|null>(null);
    const readOnly=!!dataLoadError;
    const readOnlyRef=useRef(false);
    readOnlyRef.current=readOnly;

    // Актуальные значения для async-колбэков (state в замыкании устаревает).
    const textRef=useRef('');
    const originalRef=useRef('');
    const dirtyRef=useRef(false);
    const setDirtyBoth=(v: boolean) => { dirtyRef.current=v; setDirty(v); };

    // Кастомная шапка нативного окна заметки: состояние maximize и команды
    // окну идут напрямую в NativeNoteWindow, минуя главное окно.
    useEffect(() => {
        if(!standalone) return;
        const off=onMessage((msg) => {
            if(isNOTE_WINDOW_STATE(msg)) setMaximized(msg.payload.maximized);
        });
        sendMessage('NOTE_WINDOW_GET_STATE');
        return off;
    },[standalone]);

    // Тексты, отправленные на сохранение и ещё не подтверждённые C++.
    // Очередь (а не одно поле), потому что при закрытии окна FLUSH_NOTE может
    // отправить более новый текст, пока предыдущий ещё в полёте: ответы
    // приходят по порядку, и нельзя подтвердить новым ответом старый текст
    // (иначе правка, набранная во время сохранения, снова «теряется»).
    const sentQueueRef=useRef<string[]>([]);
    const lastSent=(): string|null => {
        const q=sentQueueRef.current;
        return q.length>0? q[q.length-1]:null;
    };
    // Таймаут ожидания ответа на сохранение: главное окно может не прислать
    // NOTE_SAVE_RESULT (старые сборки C++), поэтому «Сохранение...» не
    // должно висеть вечно.
    const saveTimerRef=useRef<number|null>(null);
    // Проверка «не изменился ли текст на диске» перед сохранением:
    // GET_NOTE_TEXT → NOTE_TEXT. Нужна, чтобы окно со старым текстом не
    // перезаписало более свежую правку (из другого окна/синхронизации).
    const probeRef=useRef<{onSame: () => void; timer: number|null}|null>(null);
    // Принудительная перезагрузка текста с диска (кнопка «Загрузить новую
    // версию» при конфликте) — обычный NOTE_TEXT при dirty игнорируется.
    const forceReloadRef=useRef(false);
    // Очередь восстановления каретки в requestAnimationFrame: применяем
    // только последнюю операцию (два быстрых клика по тулбару).
    const editSeqRef=useRef(0);
    // Позиция каретки, которую нужно применить при переключении в «Редактор»
    // (textarea не смонтирован, пока открыт «Просмотр»).
    const pendingSelRef=useRef<{seq: number; start: number; end: number}|null>(null);
    // Актуальные loading/loadError/disabled для обработчика FLUSH_NOTE:
    // подписка создаётся один раз на note.id и видит устаревшие state.
    const saveGuardRef=useRef({
        loading: true,
        loadError: null as string|null,
        disabled: false,
        dataLoadError: null as string|null,
    });
    saveGuardRef.current={loading,loadError,disabled,dataLoadError};
    // Актуальное состояние сохранения для подписки IPC (иначе поздний ответ
    // видит устаревший saveState и затирает конфликт/ошибку).
    const saveStateRef=useRef<SaveState>('idle');
    saveStateRef.current=saveState;

    function clearSaveTimer() {
        if(saveTimerRef.current!==null) {
            window.clearTimeout(saveTimerRef.current);
            saveTimerRef.current=null;
        }
    }

    function armSaveTimer() {
        clearSaveTimer();
        // 12 с на ответ; при нескольких сохранениях в полёте таймер
        // перезапускается после каждого подтверждения.
        saveTimerRef.current=window.setTimeout(() => {
            saveTimerRef.current=null;
            if(sentQueueRef.current.length===0) return;
            sentQueueRef.current=[];
            setSaveState('error');
            setSaveError('приложение не подтвердило сохранение (нет ответа)');
            // Очередь очищена — текст может отличаться от подтверждённого:
            // dirty обязан остаться true, иначе закрытие потеряет правку.
            setDirtyBoth(textRef.current!==originalRef.current);
        },12000);
    }

    // ---- Проверка актуальности текста перед сохранением ----
    // Окно могло быть открыто до синхронизации (или до правки в другом окне).
    // Перед перезаписью спрашиваем текущий текст с диска: если он отличается
    // от того, что мы загрузили (originalRef), сохранять нельзя — иначе
    // затрём более свежую версию. UI-полей modified/rev в NOTE_TEXT нет,
    // поэтому сравниваем сам текст (эквивалентно поколению для заметки).
    function clearProbe() {
        const p=probeRef.current;
        if(!p) return;
        if(p.timer!==null) window.clearTimeout(p.timer);
        probeRef.current=null;
    }

    function requestProbe(onSame: () => void, timeoutMs=800) {
        if(probeRef.current) return;   // проверка уже идёт
        probeRef.current={
            onSame,
            timer: window.setTimeout(() => {
                // Ответа нет — не теряем правки пользователя: сохраняем как
                // раньше (лучше возможный конфликт, чем потеря ввода).
                const p=probeRef.current;
                probeRef.current=null;
                if(p) p.onSame();
            },timeoutMs),
        };
        sendMessage('GET_NOTE_TEXT',{id: note.id});
    }

    // Подтверждение сохранения (ok:true) — общая точка для NOTE_SAVE_RESULT
    // и NOTES_UPDATED (старые сборки главного окна).
    function applySaveConfirmed(cloudPending: boolean) {
        const done=sentQueueRef.current.shift();
        if(done===undefined) {
            // Поздний ответ, которому уже не соответствует отправка.
            // Не затираем конфликт/ошибку: пользователь должен увидеть
            // актуальное состояние, а не ложное «сохранено».
            if(saveStateRef.current==='conflict'||saveStateRef.current==='error') {
                return;
            }
            setSaveError(null);
            setSaveState(textRef.current===originalRef.current? 'saved':'idle');
            return;
        }
        // Сохранён именно подтверждённый текст (а не тот, что набрали
        // во время сохранения).
        originalRef.current=done;
        const stillSending=sentQueueRef.current.length>0;
        const lastQueued=lastSent();
        const stillDirty=textRef.current!==(lastQueued!==null? lastQueued:done);
        setDirtyBoth(stillDirty);
        setSaveError(null);
        if(stillSending) {
            // Ещё одно сохранение в полёте — ждём его ответ.
            setSaveState('saving');
            armSaveTimer();
        } else {
            clearSaveTimer();
            setSaveState(stillDirty? 'idle':'saved');
        }
        if(cloudPending) {
            setSyncState('pending');
        } else if(!stillSending) {
            // Не сбрасываем «Синхронизация...», если предыдущий ответ уже
            // поставил pending: NOTE_SYNCED придёт отдельно.
            setSyncState(prev => prev==='pending'? 'pending':'idle');
        }
    }

    // Отправить текст на сохранение (кнопка и автосохранение).
    function beginSave(saveText: string) {
        // saveGuardRef, а не state из замыкания: функция может вызываться из
        // подписки IPC (FLUSH_NOTE), созданной на первом рендере, где
        // loading ещё true — иначе закрытие окна не сохраняло бы правки.
        const g=saveGuardRef.current;
        if(g.disabled||g.loading||g.loadError||g.dataLoadError) return;
        // Неизменённый текст сохранять нельзя: C++ обновит modified/rev,
        // и заметка «помолодеет» без правок (HIGH из E2E), а при stale-тексте
        // это ещё и перезапишет чужую версию.
        if(saveText===originalRef.current) return;
        sentQueueRef.current.push(saveText);
        setSaveState('saving');
        setSyncState('idle');
        setSaveError(null);
        armSaveTimer();
        saveNoteText(note.id,note.title,saveText);
    }

    const [pos,setPos]=useState({x: initialX,y: initialY});
    const [z,setZ]=useState(100);
    const windowRef=useRef<HTMLDivElement|null>(null);
    const textareaRef=useRef<HTMLTextAreaElement|null>(null);
    const dragRef=useRef<{startX: number; startY: number; posX: number; posY: number}|null>(null);

    useEffect(() => {
        setLoading(true);
        setSaveState('idle');
        setSyncState('idle');
        setSaveError(null);
        setDataLoadError(null);
        setDirtyBoth(false);
        sentQueueRef.current=[];
        pendingSelRef.current=null;
        clearProbe();
        forceReloadRef.current=false;
        clearSaveTimer();
        // Для другой заметки история правок начинается заново.
        setHistory({past: [],future: []});
        typingBurst.current.active=false;
        if(typingBurst.current.timer!==null) {
            window.clearTimeout(typingBurst.current.timer);
            typingBurst.current.timer=null;
        }

        const off=onMessage((msg) => {
            if(import.meta.env.DEV) console.log('[NoteWindow] msg:',msg);
            if(isNOTE_TEXT(msg)&&msg.payload.id===note.id) {
                // C++ присылает полный путь папки: в отдельном окне заметки
                // список папок (GET_NOTES) не содержит folders.
                setFolderPath(msg.payload.folderPath??'');
                // SAFE-01 (t43): notes_local.json не загружен — показываем
                // постоянный баннер, поле только для чтения, сохранять нельзя.
                const blocked=noteBlockedText(msg.payload);
                if(blocked) {
                    clearProbe();
                    clearSaveTimer();
                    sentQueueRef.current=[];
                    setDataLoadError(blocked);
                    setSaveState('error');
                    setSaveError(blocked);
                    setSyncState('idle');
                    setLoading(false);
                    setLoadError(null);
                    const loaded=msg.payload.text??'';
                    setText(loaded);
                    textRef.current=loaded;
                    originalRef.current=loaded;
                    setDirtyBoth(false);
                    return;
                }
                // Принудительная перезагрузка после конфликта: выбрасываем
                // черновик и берём версию с диска.
                if(forceReloadRef.current) {
                    forceReloadRef.current=false;
                    const fresh=msg.payload.text;
                    setText(fresh);
                    textRef.current=fresh;
                    originalRef.current=fresh;
                    setDirtyBoth(false);
                    setSaveState('idle');
                    setSaveError(null);
                    setSyncState('idle');
                    setLoading(false);
                    return;
                }
                // Ответ на проверку актуальности перед сохранением.
                const probe=probeRef.current;
                if(probe) {
                    probeRef.current=null;
                    if(probe.timer!==null) window.clearTimeout(probe.timer);
                    const stored=msg.payload.text;
                    if(stored!==originalRef.current) {
                        if(stored===textRef.current) {
                            // На диске уже ровно наш текст (например, ответ на
                            // предыдущее сохранение потерялся): сохранять нечего.
                            originalRef.current=stored;
                            setDirtyBoth(false);
                            setSaveError(null);
                            clearSaveTimer();
                            setSaveState('saved');
                            setSyncState(prev => prev==='pending'? 'pending':'idle');
                            return;
                        }
                        // На диске уже другой текст (синхронизация/другое окно):
                        // старую версию не записываем, показываем конфликт.
                        sentQueueRef.current=[];
                        clearSaveTimer();
                        setSaveState('conflict');
                        setSaveError('Заметка была изменена в другом месте — ваши правки не сохранены.');
                        setSyncState('idle');
                        return;
                    }
                    probe.onSame();
                    return;
                }
                // Поздний ответ не должен затирать несохранённый черновик
                // (в т.ч. текст, набранный во время сохранения).
                if(dirtyRef.current||sentQueueRef.current.length>0) return;
                setText(msg.payload.text);
                textRef.current=msg.payload.text;
                originalRef.current=msg.payload.text;
                setLoading(false);
                setDataLoadError(null);
                setSaveState('idle');
                setSyncState('idle');
                setSaveError(null);
                setLoadError(null);
                setDirtyBoth(false);
            } else if(isNOTE_SAVE_RESULT(msg)&&msg.payload.id===note.id) {
                // SAFE-01 (t43): C++ отказал в записи из-за повреждённого
                // notes_local.json — переводим окно в read-only и не показываем
                // ложное «Сохранено». Обычные ошибки записи (без флага)
                // обрабатываются ниже как раньше.
                const saveBlocked=noteBlockedText(msg.payload);
                if(saveBlocked&&msg.payload.dataLoadError===true) {
                    sentQueueRef.current=[];
                    clearProbe();
                    clearSaveTimer();
                    setDataLoadError(saveBlocked);
                    setSaveState('error');
                    setSaveError(saveBlocked);
                    setSyncState('idle');
                    setDirtyBoth(textRef.current!==originalRef.current);
                    return;
                }
                if(msg.payload.ok) {
                    if(sentQueueRef.current.length===0) {
                        // Поздний ответ на сохранение, которое мы уже
                        // перестали ждать (таймаут): не трогаем originalRef,
                        // иначе можно потерять набранное после отправки.
                        // И не скрываем конфликт/ошибку, если они уже показаны.
                        clearSaveTimer();
                        if(saveStateRef.current==='conflict'||saveStateRef.current==='error') {
                            return;
                        }
                        setSaveError(null);
                        setSaveState(textRef.current===originalRef.current? 'saved':'idle');
                    } else {
                        applySaveConfirmed(!!msg.payload.cloudPending);
                    }
                } else {
                    sentQueueRef.current=[];
                    clearSaveTimer();
                    setSaveState('error');
                    setSaveError(msg.payload.error??'Не удалось сохранить');
                    setDirtyBoth(textRef.current!==originalRef.current);
                }
            } else if(isNOTES_UPDATED(msg)) {
                // Старые сборки главного окна не отвечают NOTE_SAVE_RESULT —
                // подтверждением служил обновлённый список заметок.
                if(sentQueueRef.current.length>0&&
                    msg.payload.notes.some((n) => n.id===note.id)) {
                    applySaveConfirmed(false);
                }
            } else if(isFLUSH_NOTE(msg)) {
                // Окно закрывают крестиком ОС: C++ ждёт SAVE_NOTE_TEXT ~400 мс
                // и затем уничтожает WebView2.
                // Без правок НЕ сохраняем вообще: иначе закрытие двигает
                // modified/rev и может перезаписать чужую версию (HIGH из E2E).
                const g=saveGuardRef.current;
                if(!g.disabled&&!g.loading&&!g.loadError&&!g.dataLoadError&&
                    dirtyRef.current&&textRef.current!==originalRef.current&&
                    lastSent()!==textRef.current) {
                    // Если автосохранение уже проверяет актуальность — ждать
                    // нельзя (C++ закроет окно через 400 мс): отменяем probe
                    // и сохраняем сразу. Иначе делаем быструю проверку 150 мс.
                    if(probeRef.current) {
                        clearProbe();
                        beginSave(textRef.current);
                    } else {
                        requestProbe(() => {
                            if(textRef.current!==originalRef.current) {
                                beginSave(textRef.current);
                            }
                        },150);
                    }
                }
            } else if(isNOTE_SYNCED(msg)) {
                // NOTE_SYNCED глобальный (без id заметки): не трогаем окна,
                // которые синхронизацию не ждут.
                setSyncState(prev => prev==='pending'
                    ? (msg.payload.ok? 'synced':'failed')
                    : prev);
            } else if(isERROR(msg)) {
                if(msg.payload.op==='note_text' &&
                    (!msg.payload.id||msg.payload.id===note.id)) {
                    setLoading(false);
                    setLoadError(msg.payload.message);
                } else if(msg.payload.op==='note_save' &&
                    (!msg.payload.id||msg.payload.id===note.id)) {
                    // Немой отказ сохранения: показываем в окне заметки.
                    sentQueueRef.current=[];
                    clearSaveTimer();
                    setSaveState('error');
                    setSaveError(msg.payload.message);
                    setDirtyBoth(textRef.current!==originalRef.current);
                    // SAFE-01: если это блокировка из-за повреждённого
                    // notes_local.json — окно только для чтения.
                    if(/данные заметок не загружены|запись заблокирована|notes_local\.json|повреждён/i.test(msg.payload.message)) {
                        setDataLoadError(msg.payload.message);
                        setSyncState('idle');
                    }
                }
            }
        });
        setLoadError(null);
        sendMessage('GET_NOTE_TEXT',{id: note.id});
        return () => {
            off();
            clearSaveTimer();
            clearProbe();
        };
    },[note.id]);

    const handleChange=(e: React.ChangeEvent<HTMLTextAreaElement>) => {
        if(readOnlyRef.current) return;
        const v=e.target.value;

        // Одна серия набора = один шаг истории: пауза 800 мс закрывает серию.
        if(!typingBurst.current.active) {
            const el=e.target;
            const prevText=textRef.current;
            const delta=v.length-prevText.length;
            pushUndo({
                text: prevText,
                selStart: Math.max(0,el.selectionStart-delta),
                selEnd: Math.max(0,el.selectionEnd-delta),
            });
            typingBurst.current.active=true;
        }
        if(typingBurst.current.timer!==null) {
            window.clearTimeout(typingBurst.current.timer);
        }
        typingBurst.current.timer=window.setTimeout(() => {
            typingBurst.current.active=false;
            typingBurst.current.timer=null;
        },800);

        setText(v);
        textRef.current=v;
        setDirtyBoth(v!==originalRef.current);
        if(saveState==='saved'||saveState==='error') {
            setSaveState('idle');
            setSaveError(null);
            setSyncState('idle');
        }
    };

    const handleSave=() => {
        if(readOnlyRef.current) return;
        if(saveState==='saving'||saveState==='conflict') return;
        if(!dirtyRef.current||textRef.current===originalRef.current) return;
        // originalRef обновляем только после подтверждения ok:true —
        // иначе кнопка «Сохранить» блокируется после ошибки, а при наборе
        // во время сохранения правка ошибочно считается сохранённой.
        requestProbe(() => beginSave(textRef.current));
    };

    const handleClose=() => {
        // Не теряем правки при закрытии окна: автосохранение, если есть.
        // В состоянии конфликта насильно не сохраняем — иначе затрём
        // более свежую версию. При dataLoadError писать нельзя вообще.
        if(!readOnlyRef.current&&dirtyRef.current&&saveState!=='saving'&&
            saveState!=='conflict'&&!disabled&&
            textRef.current!==originalRef.current) {
            beginSave(textRef.current);
        }
        onClose();
    };

    // Конфликт: взять версию с диска (черновик будет потерян — это осознанный
    // выбор пользователя, кнопка подписана).
    const reloadFromDisk=() => {
        forceReloadRef.current=true;
        setSaveError(null);
        sendMessage('GET_NOTE_TEXT',{id: note.id});
    };

    // Конфликт: сохранить свою версию поверх (явное действие пользователя).
    const forceSave=() => {
        if(textRef.current===originalRef.current) {
            setSaveState('idle');
            return;
        }
        setSaveState('idle');
        setSaveError(null);
        beginSave(textRef.current);
    };

    const retryLoad=() => {
        setLoading(true);
        setLoadError(null);
        sendMessage('GET_NOTE_TEXT',{id: note.id});
    };

    // ---------- Панель форматирования Markdown ----------
    // История правок: Ctrl+Z / Ctrl+Y и кнопки «Отменить»/«Вернуть».
    interface Snapshot { text: string; selStart: number; selEnd: number; }

    const [history,setHistory]=useState<{past: Snapshot[]; future: Snapshot[]}>(
        {past: [],future: []});
    const typingBurst=useRef<{active: boolean; timer: number|null}>(
        {active: false,timer: null});

    const currentSnapshot=(): Snapshot => {
        const el=textareaRef.current;
        return {
            text: textRef.current,
            selStart: el?el.selectionStart:0,
            selEnd: el?el.selectionEnd:0,
        };
    };

    const pushUndo=(snap: Snapshot) => {
        setHistory((h) => {
            const past=[...h.past,snap];
            // Ограничиваем историю не только числом шагов, но и объёмом:
            // 200 полных снимков заметки на 500 КБ — это ~100 МБ в WebView2.
            let total=past.reduce((n,s) => n+s.text.length,0);
            while(past.length>200||(past.length>1&&total>2_000_000)) {
                const dropped=past.shift();
                if(!dropped) break;
                total-=dropped.text.length;
            }
            return {past,future: []};
        });
    };

    // Единая точка применения текста: сохраняет позицию прокрутки, чтобы
    // при вставке кода окно не прыгало в конец (Controlled textarea после
    // setState временно ставит каретку в конец, и браузер скроллит туда).
    const setEditorText=(newText: string,selStart: number,selEnd: number) => {
        if(readOnlyRef.current) return;
        const el=textareaRef.current;
        const savedScroll=el?el.scrollTop:0;
        const seq=++editSeqRef.current;
        setText(newText);
        textRef.current=newText;
        setDirtyBoth(newText!==originalRef.current);
        if(saveState==='saved'||saveState==='error') {
            setSaveState('idle');
            setSaveError(null);
            setSyncState('idle');
        }
        pendingSelRef.current={seq,start: selStart,end: selEnd};
        requestAnimationFrame(() => {
            // Применяем только последнюю операцию: два быстрых клика по
            // тулбару дают два rAF, второй уже не актуален.
            if(seq!==editSeqRef.current) return;
            const t=textareaRef.current;
            if(!t) return;   // вкладка «Просмотр» — применим при переключении
            pendingSelRef.current=null;
            t.focus({preventScroll: true});
            t.setSelectionRange(selStart,selEnd);
            t.scrollTop=savedScroll;
        });
    };

    // Автосохранение: черновик уходит в C++ через 1.5 с после последней
    // правки, не дожидаясь закрытия окна (закрытие крестиком ОС может
    // уничтожить WebView2 без доставки postMessage). При наборе во время
    // сохранения таймер перезапускается после ответа.
    useEffect(() => {
        if(loading||loadError||disabled||readOnly||!dirty) return;
        if(saveState!=='idle'&&saveState!=='saved') return;
        const timer=window.setTimeout(() => {
            if(textRef.current===originalRef.current) return;
            // Перед автосохранением проверяем, что на диске всё ещё наша
            // версия: иначе окно со старым текстом перезапишет чужую правку.
            requestProbe(() => {
                if(textRef.current!==originalRef.current) {
                    beginSave(textRef.current);
                }
            });
        },1500);
        return () => window.clearTimeout(timer);
        // eslint-disable-next-line react-hooks/exhaustive-deps
    },[text,dirty,loading,loadError,disabled,readOnly,saveState]);

    const applyEdit=(result: EditResult) => {
        if(readOnlyRef.current) return;
        pushUndo(currentSnapshot());
        // Новая правка завершает серию набора.
        typingBurst.current.active=false;
        if(typingBurst.current.timer!==null) {
            window.clearTimeout(typingBurst.current.timer);
            typingBurst.current.timer=null;
        }
        setEditorText(result.text,result.selStart,result.selEnd);
    };

    const withSelection=(fn: (text: string,start: number,end: number) => EditResult) => {
        const el=textareaRef.current;
        const start=el?el.selectionStart:0;
        const end=el?el.selectionEnd:0;
        applyEdit(fn(textRef.current,start,end));
    };

    const undoEdit=() => {
        if(readOnlyRef.current) return;
        if(history.past.length===0) return;
        const snap=history.past[history.past.length-1];
        // Снимок текущего состояния надо взять ДО изменения текста: React
        // вызывает updater setHistory позже, когда textRef уже новый, иначе
        // в «future» попадёт отменённый текст и «Вернуть» перестанет работать.
        const current=currentSnapshot();
        setHistory((h) => ({
            past: h.past.slice(0,-1),
            future: [...h.future,current],
        }));
        setEditorText(snap.text,snap.selStart,snap.selEnd);
    };

    const redoEdit=() => {
        if(readOnlyRef.current) return;
        if(history.future.length===0) return;
        const snap=history.future[history.future.length-1];
        const current=currentSnapshot();
        setHistory((h) => ({
            past: [...h.past,current],
            future: h.future.slice(0,-1),
        }));
        setEditorText(snap.text,snap.selStart,snap.selEnd);
    };

    const mdBold=() => withSelection((t,s,e) => wrapSelection(t,s,e,'**'));
    const mdItalic=() => withSelection((t,s,e) => wrapSelection(t,s,e,'*'));
    const mdStrike=() => withSelection((t,s,e) => wrapSelection(t,s,e,'~~'));
    const mdH1=() => withSelection((t,s,e) => prefixLines(t,s,e,'# '));
    const mdH2=() => withSelection((t,s,e) => prefixLines(t,s,e,'## '));
    const mdH3=() => withSelection((t,s,e) => prefixLines(t,s,e,'### '));
    const mdBullet=() => withSelection((t,s,e) => prefixLines(t,s,e,'- '));
    const mdOrdered=() => withSelection((t,s,e) => prefixLines(t,s,e,'1. '));
    const mdCheckbox=() => withSelection((t,s,e) => prefixLines(t,s,e,'- [ ] '));
    const mdQuote=() => withSelection((t,s,e) => prefixLines(t,s,e,'> '));
    const mdInlineCode=() => withSelection((t,s,e) => wrapSelection(t,s,e,'`'));
    const mdCodeBlock=() => withSelection((t,s,e) => insertCodeBlock(t,s,e));
    const mdLink=() => withSelection((t,s,e) => insertLink(t,s,e));
    const mdTable=() => withSelection((t,s,e) => insertTable(t,s,e));
    const mdHr=() => withSelection((t,s,e) => insertBlock(t,s,e,'---'));

    // Перетаскивание: не даём утащить окно за пределы экрана и снимаем
    // document-слушатели, если окно закрыли прямо во время перетаскивания.
    const dragMoveRef=useRef<((e: MouseEvent) => void)|null>(null);
    const dragUpRef=useRef<((e: MouseEvent) => void)|null>(null);

    useEffect(() => {
        return () => {
            if(dragMoveRef.current) document.removeEventListener('mousemove',dragMoveRef.current);
            if(dragUpRef.current) document.removeEventListener('mouseup',dragUpRef.current);
        };
    },[]);

    // Если окно закрывают нативно (крестик ОС), успеть сохранить черновик.
    // Это лишь дополнительный путь: основной — debounce-автосохранение выше,
    // потому что при закрытии окна WebView2 доставка postMessage не
    // гарантирована.
    useEffect(() => {
        const save=() => {
            if(saveGuardRef.current.dataLoadError) return;
            if(dirtyRef.current&&!disabled&&
                textRef.current!==originalRef.current&&
                lastSent()!==textRef.current) {
                sentQueueRef.current.push(textRef.current);
                saveNoteText(note.id,note.title,textRef.current);
            }
        };
        const onVisibility=() => {
            if(document.visibilityState==='hidden') save();
        };
        window.addEventListener('pagehide',save);
        window.addEventListener('beforeunload',save);
        document.addEventListener('visibilitychange',onVisibility);
        return () => {
            window.removeEventListener('pagehide',save);
            window.removeEventListener('beforeunload',save);
            document.removeEventListener('visibilitychange',onVisibility);
        };
    },[note.id,note.title,disabled,saveNoteText]);

    // Переключение из «Просмотра» в «Редактор»: применяем отложенную
    // позицию каретки (пока textarea не было, выделение применить нельзя).
    useEffect(() => {
        if(tab!=='edit') return;
        const pending=pendingSelRef.current;
        if(!pending) return;
        const raf=requestAnimationFrame(() => {
            const t=textareaRef.current;
            if(!t) return;
            pendingSelRef.current=null;
            t.focus({preventScroll: true});
            t.setSelectionRange(pending.start,pending.end);
        });
        return () => cancelAnimationFrame(raf);
    },[tab]);

    const handleMouseDown=(e: React.MouseEvent) => {
        if(standalone) {
            const t=e.target as HTMLElement;
            if(t.closest('button, a, input, textarea, select, .note-tabs, .window-controls')) return;
            sendMessage('NOTE_WINDOW_DRAG');
            return;
        }
        bringToFront();
        dragRef.current={startX: e.clientX,startY: e.clientY,posX: pos.x,posY: pos.y};

        const onMove=(ev: MouseEvent) => {
            const d=dragRef.current;
            if(!d) return;
            const el=windowRef.current;
            const w=el?el.offsetWidth:480;
            const h=el?el.offsetHeight:360;
            const maxX=Math.max(0,window.innerWidth-w);
            const maxY=Math.max(0,window.innerHeight-h);
            setPos({
                x: Math.min(maxX,Math.max(0,d.posX+(ev.clientX-d.startX))),
                y: Math.min(maxY,Math.max(0,d.posY+(ev.clientY-d.startY))),
            });
        };
        const onUp=() => {
            dragRef.current=null;
            document.removeEventListener('mousemove',onMove);
            document.removeEventListener('mouseup',onUp);
            dragMoveRef.current=null;
            dragUpRef.current=null;
        };
        dragMoveRef.current=onMove;
        dragUpRef.current=onUp;
        document.addEventListener('mousemove',onMove);
        document.addEventListener('mouseup',onUp);
    };

    // Поднятие окна поверх остальных при клике.
    const bringToFront=() => {
        if(standalone) return;
        topZ+=1;
        setZ(topZ);
    };

    const canSave=!loading&&!disabled&&!readOnly&&saveState!=='saving'&&saveState!=='conflict'&&
        !loadError&&(dirty||saveState==='error');

    let statusText='';
    let statusIsError=false;
    if(loading) {
        statusText='Загрузка...';
    } else if(dataLoadError) {
        statusText='Запись недоступна: данные заметок не загружены';
        statusIsError=true;
    } else if(loadError) {
        statusText='Ошибка загрузки: '+loadError;
        statusIsError=true;
    } else if(saveState==='conflict') {
        statusText='Заметка изменена в другом месте — правки не сохранены';
        statusIsError=true;
    } else if(saveState==='saving') {
        statusText='Сохранение...';
    } else if(saveState==='error') {
        statusText='Ошибка сохранения'+(saveError? `: ${saveError}`:'');
        statusIsError=true;
    } else if(saveState==='saved') {
        if(syncState==='pending') {
            statusText='Синхронизация ...';
        } else if(syncState==='synced') {
            statusText='Сохранено и синхронизировано';
        } else if(syncState==='failed') {
            statusText='Сохранено локально (синхронизация не удалась)';
            statusIsError=true;
        } else {
            statusText='Сохранено локально';
        }
    } else if(dirty) {
        statusText='Есть несохранённые изменения';
    } else {
        statusText='Готово';
    }

    const storeFolderPath=folderPathFromStore(folders,note.folderId);
    const rawFolderPath=(folderPath||storeFolderPath).trim();
    const hasFolder=!!rawFolderPath||!!note.folderId;
    const breadcrumb=breadcrumbFromPath(rawFolderPath,hasFolder);
    const wordCount=text.trim()?text.trim().split(/\s+/).filter(Boolean).length:0;
    const mod10=wordCount%10, mod100=wordCount%100;
    const wordLabel=wordCount===0
        ? '0 слов'
        : mod10===1&&mod100!==11
            ? `${wordCount} слово`
            : mod10>=2&&mod10<=4&&!(mod100>=12&&mod100<=14)
                ? `${wordCount} слова`
                : `${wordCount} слов`;

    return (
        <div
            ref={windowRef}
            className={`note-floating-window${standalone?' note-window-standalone':''}`}
    onMouseDown={bringToFront}
    style={
        standalone
        ? {position: 'relative',width: '100%',height: '100%',borderRadius: 0,border: 'none',boxShadow: 'none',left: 0,top: 0}
                : {left: pos.x,top: pos.y,zIndex: z}
            }
        >
    <div
                className="note-floating-header"
onMouseDown={handleMouseDown}
style={{cursor:'default'}}
            >
                <div className="note-head-left">
                    <span className="note-head-icon" aria-hidden="true">
                        <svg width="17" height="17" viewBox="0 0 24 24" fill="none"
                            stroke="currentColor" strokeWidth="1.8" strokeLinecap="round"
                            strokeLinejoin="round">
                            <rect x="5" y="3.5" width="14" height="17" rx="2" />
                            <path d="M8.5 8h7M8.5 12h7M8.5 16h4" />
                        </svg>
                    </span>
                    <div className="note-head-text">
                        <div className="note-floating-title" title={note.title}>{note.title}</div>
                        {breadcrumb&&(
                            <div className="note-head-breadcrumb" title={breadcrumb}>{breadcrumb}</div>
                        )}
                    </div>
                </div>
                <div className="note-floating-actions">
                    <div className="note-tabs" onMouseDown={(e) => e.stopPropagation()}>
                        <button className={`note-tab${tab==='edit'? ' active':''}`} onClick={() => setTab('edit')}>
                            Редактор
                        </button>
                        <button className={`note-tab${tab==='view'? ' active':''}`} onClick={() => setTab('view')}>
                            Просмотр
                        </button>
                    </div>
                    <button
                        className="modal-btn primary note-save-btn"
                        onClick={handleSave}
                        disabled={!canSave}
                    >
                        {saveState==='saving'? 'Сохранение...':'Сохранить'}
                    </button>
                    {standalone? (
                        <div className="window-controls note-window-controls" role="group" aria-label="Окно заметки">
                            <span className="win-sep" />
                            <button className="win-btn" onClick={() => sendMessage('NOTE_WINDOW_MINIMIZE')}
                                title="Свернуть окно" aria-label="Свернуть окно">
                                <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                    stroke="currentColor" strokeWidth="1.25" strokeLinecap="round">
                                    <path d="M2 5h6" />
                                </svg>
                            </button>
                            <button className="win-btn" onClick={() => sendMessage('NOTE_WINDOW_TOGGLE_MAXIMIZE')}
                                title={maximized? 'Восстановить окно':'Развернуть окно'}
                                aria-label={maximized? 'Восстановить окно':'Развернуть окно'}>
                                {maximized? (
                                    <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                        stroke="currentColor" strokeWidth="1.15">
                                        <rect x="1.5" y="3.5" width="5" height="5" rx="0.4" />
                                        <path d="M3.5 3.5v-2h5v5h-2" />
                                    </svg>
                                ):(
                                    <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                        stroke="currentColor" strokeWidth="1.15">
                                        <rect x="2.1" y="2.1" width="5.8" height="5.8" rx="0.4" />
                                    </svg>
                                )}
                            </button>
                            <button className="win-btn close" onClick={() => sendMessage('NOTE_WINDOW_CLOSE')}
                                title="Закрыть окно" aria-label="Закрыть окно">
                                <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                    stroke="currentColor" strokeWidth="1.25" strokeLinecap="round">
                                    <path d="M2.2 2.2l5.6 5.6M7.8 2.2 2.2 7.8" />
                                </svg>
                            </button>
                        </div>
                    ):(
                        <button className="note-floating-close" onClick={handleClose} title="Закрыть">×</button>
                    )}
                </div>
            </div>

                {dataLoadError&&(
                    <div className="note-safe-banner" role="alert">
                        <div>{dataLoadError}</div>
                        <div className="note-safe-banner-hint">
                            Запись недоступна: данные заметок не загружены.
                            Окно можно закрыть — изменения не сохраняются.
                        </div>
                    </div>
                )}

                {tab==='edit'&&!loading&&!loadError&&(
    <fieldset className="note-md-toolbar" role="toolbar" aria-label="Форматирование Markdown"
        disabled={readOnly}>
        <button type="button" title="Отменить (Ctrl+Z)" aria-label="Отменить (Ctrl+Z)"
            aria-keyshortcuts="Control+Z" onClick={undoEdit} disabled={history.past.length===0}>&#8630;</button>
        <button type="button" title="Вернуть (Ctrl+Y)" aria-label="Вернуть (Ctrl+Y)"
            aria-keyshortcuts="Control+Y" onClick={redoEdit} disabled={history.future.length===0}>&#8631;</button>
        <span className="note-md-sep"/>
        <button type="button" title="Жирный (Ctrl+B)" onClick={mdBold}><b>B</b></button>
        <button type="button" title="Курсив (Ctrl+I)" onClick={mdItalic}><i>I</i></button>
        <button type="button" title="Зачёркнутый" onClick={mdStrike}><s>S</s></button>
        <span className="note-md-sep"/>
        <button type="button" title="Заголовок 1" onClick={mdH1}>H1</button>
        <button type="button" title="Заголовок 2" onClick={mdH2}>H2</button>
        <button type="button" title="Заголовок 3" onClick={mdH3}>H3</button>
        <span className="note-md-sep"/>
        <button type="button" title="Маркированный список" onClick={mdBullet}>&bull;</button>
        <button type="button" title="Нумерованный список" onClick={mdOrdered}>1.</button>
        <button type="button" title="Чекбокс" onClick={mdCheckbox}>&#9744;</button>
        <button type="button" title="Цитата" onClick={mdQuote}>&gt;</button>
        <span className="note-md-sep"/>
        <button type="button" title="Код в строке" onClick={mdInlineCode}>&lt;/&gt;</button>
        <button type="button" title="Блок кода" onClick={mdCodeBlock}>```</button>
        <button type="button" title="Ссылка (Ctrl+K)" onClick={mdLink}>&#128279;</button>
        <button type="button" title="Таблица" onClick={mdTable}>&#9638;</button>
        <button type="button" title="Горизонтальная линия" onClick={mdHr}>&mdash;</button>
    </fieldset>
                )}

                <div className="note-body">
                    {
                        loading?(
                    <div className="note-status">Загрузка...</div>
                ) : tab==='edit'? (
    <textarea
                        ref={textareaRef}
                        className="note-editor"
                        value={text}
readOnly={readOnly}
aria-readonly={readOnly||undefined}
onChange={handleChange}
onKeyDown={(e) => {
    if(!(e.ctrlKey||e.metaKey)) return;
    // SAFE-01: в read-only ничего не меняем и не сохраняем.
    if(readOnlyRef.current) return;
    // e.key зависит от раскладки: в русской Ctrl+B даёт 'и', Ctrl+Z — 'я'.
    // Поэтому ориентируемся на физическую клавишу (e.code), а e.key — запасной.
    const code=e.code;
    const key=e.key.toLowerCase();
    const isKey=(letter: string) =>
        code==='Key'+letter||key===letter.toLowerCase();

    // Собственная история: браузерный undo в controlled-textarea ненадёжен.
    // Если истории нет — не блокируем нативный undo (preventDefault).
    if(isKey('Z')&&!e.shiftKey) {
        if(history.past.length>0) { e.preventDefault(); undoEdit(); }
    }
    else if(isKey('Y')||(isKey('Z')&&e.shiftKey)) {
        if(history.future.length>0) { e.preventDefault(); redoEdit(); }
    }
    else if(isKey('B')) { e.preventDefault(); mdBold(); }
    else if(isKey('I')) { e.preventDefault(); mdItalic(); }
    else if(isKey('K')) { e.preventDefault(); mdLink(); }
    else if(isKey('S')) { e.preventDefault(); if(canSave) handleSave(); }
}}
    />
                ) : (
    <div className="note-preview">
    <RenderedMarkdown text={text}/>
        </div>
                )}
</div>

    <div className={`note-footer${statusIsError? ' error':''}`}>
        <div className="note-wordcount">{wordLabel}</div>
        <div className="note-footer-right">
            {saveState==='conflict'&&(
                <div className="note-conflict" role="group" aria-label="Конфликт версий заметки">
                    <button className="modal-btn" onClick={reloadFromDisk} title="Взять версию с диска, черновик будет потерян">
                        Загрузить новую версию
                    </button>
                    <button className="modal-btn primary" onClick={forceSave} title="Записать мою версию поверх">
                        Сохранить мою версию
                    </button>
                </div>
            )}
            {dirty&&saveState!=='saving'&&saveState!=='conflict'&&(
                <span className="note-autosave-hint" title="Правки сохраняются автоматически">
                    автосохранение
                </span>
            )}
            {loadError&&(
                <button className="modal-btn" onClick={retryLoad}>
                    Повторить
                </button>
            )}
            <div className="note-status" role="status" aria-live="polite">{statusText}</div>
        </div>
    </div>
            </div>
    );
};

export default NoteWindow;