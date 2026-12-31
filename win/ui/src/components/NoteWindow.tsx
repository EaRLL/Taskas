import React,{useEffect,useRef,useState} from 'react';
import {
    Note,
    isNOTE_TEXT,
    isNOTE_SAVE_RESULT,
    isNOTE_RENAME_RESULT,
    isNOTE_SYNCED,
    isNOTES_UPDATED,
    isFLUSH_NOTE,
    isERROR,
    isNOTE_WINDOW_STATE,
} from '../ipc/types';
import {sendMessage,onMessage} from '../ipc';
import {useNotesOptional} from '../store/notes';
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
import {t,pluralCategory} from '../i18n';
import './notes.css';

interface Props {
    note: Note;
    onClose: () => void;
    onSaveText?: (id: string,title: string,text: string) => void;
    initialX?: number;
    initialY?: number;
    standalone?: boolean;
    disabled?: boolean;
}

type SaveState='idle'|'saving'|'saved'|'error'|'conflict';
type SyncState='idle'|'pending'|'synced'|'failed';

// Общий счётчик z-index: клик по окну поднимает его поверх остальных.
let topZ=100;
const NOTE_TITLE_MAX=120;
const TITLE_SAVE_DEBOUNCE_MS=650;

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
    onSaveText,
    initialX=60,
    initialY=60,
    standalone=false,
    disabled=false
}) => {
    const notesStore=useNotesOptional();
    const folders=notesStore?.folders??[];
    const resolvedSaveNoteText=onSaveText??notesStore?.saveNoteText;
    if(!resolvedSaveNoteText) {
        throw new Error('NoteWindow must be inside <NotesProvider> or receive onSaveText');
    }
    const saveNoteText: (id: string,title: string,text: string) => void=resolvedSaveNoteText;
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
    const [title,setTitle]=useState(note.title);
    const [titleSaving,setTitleSaving]=useState(false);
    const [titleError,setTitleError]=useState<string|null>(null);
    const [statusNotice,setStatusNotice]=useState<{text:string;error:boolean}|null>(null);

    // Актуальные значения для async-колбэков (state в замыкании устаревает).
    const textRef=useRef('');
    const originalRef=useRef('');
    const dirtyRef=useRef(false);
    const setDirtyBoth=(v: boolean) => { dirtyRef.current=v; setDirty(v); };
    // Заголовок сохраняется отдельным RENAME_NOTE; очередь не смешивается
    // с автосохранением текста. В полёте всегда не более одного запроса.
    const titleRef=useRef(note.title);
    const savedTitleRef=useRef(note.title);
    const titleSentRef=useRef(note.title);
    const titleInFlightRef=useRef(false);
    const titleFlushPendingRef=useRef(false);
    const titleTimerRef=useRef<number|null>(null);
    const statusNoticeTimerRef=useRef<number|null>(null);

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

    // Имя заметки, как и имя холста, сохраняется после короткой паузы в наборе.
    useEffect(() => {
        if(loading||loadError||disabled) return;
        if(titleTimerRef.current!==null) {
            window.clearTimeout(titleTimerRef.current);
            titleTimerRef.current=null;
        }
        const trimmed=title.trim();
        if(!trimmed||trimmed===savedTitleRef.current||titleInFlightRef.current) return;
        titleTimerRef.current=window.setTimeout(() => {
            titleTimerRef.current=null;
            if(titleRef.current.trim()===trimmed) requestTitleSave();
        },TITLE_SAVE_DEBOUNCE_MS);
        return () => {
            if(titleTimerRef.current!==null) {
                window.clearTimeout(titleTimerRef.current);
                titleTimerRef.current=null;
            }
        };
        // eslint-disable-next-line react-hooks/exhaustive-deps
    },[title,loading,loadError,disabled]);

    // Временное сообщение в статусбаре для JS-расширений Markdown:
    // window.dispatchEvent(new CustomEvent('taskas-note-status',
    //   {detail:{text:'…', tone:'error', timeoutMs:4000}})).
    useEffect(() => {
        const onNoteStatus=(e: Event) => {
            const detail=(e as CustomEvent<{text?:unknown;tone?:unknown;timeoutMs?:unknown}>).detail;
            if(!detail||typeof detail.text!=='string'||!detail.text.trim()) return;
            const error=detail.tone==='error';
            const timeout=typeof detail.timeoutMs==='number'&&
                Number.isFinite(detail.timeoutMs)&&detail.timeoutMs>0
                ? Math.min(detail.timeoutMs,10000) : 3000;
            if(statusNoticeTimerRef.current!==null) window.clearTimeout(statusNoticeTimerRef.current);
            setStatusNotice({text:detail.text,error});
            statusNoticeTimerRef.current=window.setTimeout(() => {
                statusNoticeTimerRef.current=null;
                setStatusNotice(null);
            },timeout);
        };
        window.addEventListener('taskas-note-status',onNoteStatus);
        return () => {
            window.removeEventListener('taskas-note-status',onNoteStatus);
            if(statusNoticeTimerRef.current!==null) {
                window.clearTimeout(statusNoticeTimerRef.current);
                statusNoticeTimerRef.current=null;
            }
        };
    },[]);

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
    // NOTE_SAVE_RESULT, поэтому «Сохранение...» не должно висеть вечно.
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
    });
    saveGuardRef.current={loading,loadError,disabled};
    // Актуальное состояние сохранения для подписки IPC (иначе поздний ответ
    // видит устаревший saveState и затирает конфликт/ошибку).
    const saveStateRef=useRef<SaveState>('idle');
    saveStateRef.current=saveState;
    // Ожидается явный результат флаша при закрытии окна (NOTE_FLUSH_RESULT).
    const flushPendingRef=useRef(false);

    function sendFlushResult(ok: boolean) {
        if (!flushPendingRef.current) return;
        flushPendingRef.current=false;
        sendMessage('NOTE_FLUSH_RESULT',{ok});
    }

    function sendTitleRequest(value: string) {
        titleInFlightRef.current=true;
        titleSentRef.current=value;
        setTitleSaving(true);
        setTitleError(null);
        sendMessage('RENAME_NOTE',{id:note.id,title:value});
    }

    // true — заголовок ещё не подтверждён (запрос отправлен или уже в полёте).
    function requestTitleSave(): boolean {
        const desired=titleRef.current.trim();
        if(desired&&desired!==savedTitleRef.current) {
            if(!titleInFlightRef.current) sendTitleRequest(desired);
            return true;
        }
        return titleInFlightRef.current;
    }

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
            setSaveError(t('lng_application_confirm_save_no_response'));
            // Очередь очищена — текст может отличаться от подтверждённого:
            // dirty обязан остаться true, иначе закрытие потеряет правку.
            setDirtyBoth(textRef.current!==originalRef.current);
        },12000);
    }

    // ---- Проверка актуальности текста перед сохранением ----
    // Окно могло быть открыто до синхронизации (или до правки в другом окне).
    // Перед перезаписью спрашиваем текущий текст с диска: если он отличается
    // от того, что мы загрузили (originalRef), сохранять нельзя — иначе
    // затрём более свежую версию. Поколение загруженного текста мы не храним
    // (modified в NOTE_TEXT — текущее), поэтому сравниваем сам текст.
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
                // обычно (лучше возможный конфликт, чем потеря ввода).
                const p=probeRef.current;
                probeRef.current=null;
                if(p) p.onSame();
            },timeoutMs),
        };
        sendMessage('GET_NOTE_TEXT',{id: note.id});
    }

    // Подтверждение сохранения (ok:true) — общая точка для NOTE_SAVE_RESULT
    // и NOTES_UPDATED (подтверждение по обновлённому списку заметок).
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
        // Закрытие подтверждаем только когда все сохранения подтверждены
        // и более свежих несохранённых правок нет.
        if(flushPendingRef.current&&!stillSending) {
            if(stillDirty) beginSave(textRef.current);
            else sendFlushResult(true);
        }
    }

    // Отправить текст на сохранение (кнопка и автосохранение).
    function beginSave(saveText: string) {
        // saveGuardRef, а не state из замыкания: функция может вызываться из
        // подписки IPC (FLUSH_NOTE), созданной на первом рендере, где
        // loading ещё true — иначе закрытие окна не сохраняло бы правки.
        const g=saveGuardRef.current;
        if(g.disabled||g.loading||g.loadError) return;
        // Неизменённый текст сохранять нельзя: C++ обновит modified/rev,
        // и заметка «помолодеет» без правок, а при stale-тексте
        // это ещё и перезапишет чужую версию.
        if(saveText===originalRef.current) return;
        sentQueueRef.current.push(saveText);
        setSaveState('saving');
        setSyncState('idle');
        setSaveError(null);
        armSaveTimer();
        saveNoteText(note.id,savedTitleRef.current,saveText);
    }

    const [pos,setPos]=useState({x: initialX,y: initialY});
    const [z,setZ]=useState(100);
    const windowRef=useRef<HTMLDivElement|null>(null);
    const textareaRef=useRef<HTMLTextAreaElement|null>(null);
    const previewRef=useRef<HTMLDivElement|null>(null);
    const scrollRef=useRef<{pos: number;max: number}>({pos: 0,max: 0});
    const scrollNoteIdRef=useRef(note.id);
    const scrollReceivedRef=useRef(false);
    const scrollReadyRef=useRef(false);
    const scrollDirtyRef=useRef(false);
    const scrollTimerRef=useRef<number|null>(null);
    const prevTabRef=useRef<'edit'|'view'>(tab);
    const [scrollVersion,setScrollVersion]=useState(0);
    const dragRef=useRef<{startX: number; startY: number; posX: number; posY: number}|null>(null);

    const clampScroll=(value: unknown): number => {
        return typeof value==='number'&&Number.isFinite(value)? Math.max(0,Math.round(value)):0;
    };

    const acceptScroll=(payload: {scrollPos?: number; scrollMax?: number}) => {
        if(typeof payload.scrollPos!=='number'||!Number.isFinite(payload.scrollPos)||
            typeof payload.scrollMax!=='number'||!Number.isFinite(payload.scrollMax)) {
            return;
        }
        scrollNoteIdRef.current=note.id;
        scrollRef.current={pos: clampScroll(payload.scrollPos),max: clampScroll(payload.scrollMax)};
        scrollReceivedRef.current=true;
        scrollReadyRef.current=false;
        scrollDirtyRef.current=false;
        setScrollVersion((v) => v+1);
    };

    const sendScrollNow=(id: string=note.id) => {
        if(!scrollReadyRef.current||!scrollDirtyRef.current||scrollNoteIdRef.current!==id) return;
        const pos=clampScroll(scrollRef.current.pos);
        const max=clampScroll(scrollRef.current.max);
        scrollDirtyRef.current=false;
        sendMessage('NOTE_SCROLL',{id,pos,max});
    };

    const flushScrollTimer=() => {
        if(scrollTimerRef.current!==null) {
            window.clearTimeout(scrollTimerRef.current);
            scrollTimerRef.current=null;
        }
        sendScrollNow();
    };

    const handlePreviewScroll=() => {
        const el=previewRef.current;
        if(!el) return;
        // Сохраняем только измерение текущей заметки после готовности превью.
        if(!scrollReadyRef.current||scrollNoteIdRef.current!==note.id) return;
        scrollRef.current={
            pos: clampScroll(el.scrollTop),
            max: clampScroll(el.scrollHeight-el.clientHeight),
        };
        scrollDirtyRef.current=true;
        if(scrollTimerRef.current!==null) return;
        scrollTimerRef.current=window.setTimeout(() => {
            scrollTimerRef.current=null;
            sendScrollNow();
        },250);
    };

    useEffect(() => {
        setLoading(true);
        setSaveState('idle');
        setSyncState('idle');
        setSaveError(null);
        setDirtyBoth(false);
        const initialTitle=note.title||note.id;
        titleRef.current=initialTitle;
        savedTitleRef.current=initialTitle;
        titleSentRef.current=initialTitle;
        titleInFlightRef.current=false;
        titleFlushPendingRef.current=false;
        setTitle(initialTitle);
        setTitleSaving(false);
        setTitleError(null);
        if(titleTimerRef.current!==null) {
            window.clearTimeout(titleTimerRef.current);
            titleTimerRef.current=null;
        }
        sentQueueRef.current=[];
        pendingSelRef.current=null;
        clearProbe();
        forceReloadRef.current=false;
        clearSaveTimer();
        if(scrollTimerRef.current!==null) {
            window.clearTimeout(scrollTimerRef.current);
            scrollTimerRef.current=null;
        }
        scrollRef.current={pos: 0,max: 0};
        scrollNoteIdRef.current=note.id;
        scrollReceivedRef.current=false;
        scrollReadyRef.current=false;
        scrollDirtyRef.current=false;
        setScrollVersion(0);
        // Для другой заметки история правок начинается заново.
        setHistory({past: [],future: []});
        typingBurst.current.active=false;
        if(typingBurst.current.timer!==null) {
            window.clearTimeout(typingBurst.current.timer);
            typingBurst.current.timer=null;
        }

        const runFlushText=() => {
            const g=saveGuardRef.current;
            const needSave=!g.disabled&&!g.loading&&!g.loadError&&
                dirtyRef.current&&textRef.current!==originalRef.current;
            if(!needSave) {
                if(sentQueueRef.current.length===0) sendFlushResult(true);
                return;
            }
            if(lastSent()===textRef.current) return;   // сохранение уже в полёте
            if(probeRef.current) {
                clearProbe();
                beginSave(textRef.current);
            } else {
                requestProbe(() => {
                    if(textRef.current!==originalRef.current) {
                        beginSave(textRef.current);
                    }
                    else {
                        sendFlushResult(true);
                    }
                },150);
            }
        };

        const off=onMessage((msg) => {
            if(import.meta.env.DEV) console.log('[NoteWindow] msg:',msg);
            if(isNOTE_TEXT(msg)&&msg.payload.id===note.id) {
                // C++ присылает полный путь папки: в отдельном окне заметки
                // список папок (GET_NOTES) не содержит folders.
                setFolderPath(msg.payload.folderPath??'');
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
                    const freshTitle=(msg.payload.title??'').trim();
                    if(freshTitle) {
                        titleRef.current=freshTitle;
                        savedTitleRef.current=freshTitle;
                        titleSentRef.current=freshTitle;
                        setTitle(freshTitle);
                        setTitleError(null);
                    }
                    acceptScroll(msg.payload);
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
                            sendFlushResult(true);
                            return;
                        }
                        // На диске уже другой текст (синхронизация/другое окно):
                        // старую версию не записываем, показываем конфликт.
                        sentQueueRef.current=[];
                        clearSaveTimer();
                        setSaveState('conflict');
                        setSaveError(t('lng_note_changed_elsewhere_edits_saved_2'));
                        setSyncState('idle');
                        sendFlushResult(false);
                        return;
                    }
                    probe.onSame();
                    return;
                }
                // Поздний ответ не должен затирать несохранённый черновик
                // (в т.ч. текст, набранный во время сохранения).
                if(dirtyRef.current||sentQueueRef.current.length>0) return;
                const loadedTitle=(msg.payload.title??'').trim();
                const currentTitle=titleRef.current.trim();
                const titleDirty=!!currentTitle&&currentTitle!==savedTitleRef.current;
                if(loadedTitle&&!titleDirty&&!titleInFlightRef.current) {
                    titleRef.current=loadedTitle;
                    savedTitleRef.current=loadedTitle;
                    titleSentRef.current=loadedTitle;
                    setTitle(loadedTitle);
                    setTitleError(null);
                }
                setText(msg.payload.text);
                textRef.current=msg.payload.text;
                originalRef.current=msg.payload.text;
                setLoading(false);
                setSaveState('idle');
                setSyncState('idle');
                setSaveError(null);
                setLoadError(null);
                setDirtyBoth(false);
                acceptScroll(msg.payload);
            } else if(isNOTE_SAVE_RESULT(msg)&&msg.payload.id===note.id) {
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
                        if(flushPendingRef.current) {
                            if(textRef.current===originalRef.current) sendFlushResult(true);
                            else beginSave(textRef.current);
                        }
                    } else {
                        applySaveConfirmed(!!msg.payload.cloudPending);
                    }
                } else {
                    sentQueueRef.current=[];
                    clearSaveTimer();
                    setSaveState('error');
                    setSaveError(msg.payload.error??t('lng_failed_save'));
                    setDirtyBoth(textRef.current!==originalRef.current);
                    sendFlushResult(false);
                }
            } else if(isNOTES_UPDATED(msg)) {
                // Если NOTE_SAVE_RESULT не пришёл, подтверждением служит
                // обновлённый список заметок.
                if(sentQueueRef.current.length>0&&
                    msg.payload.notes.some((n) => n.id===note.id)) {
                    applySaveConfirmed(false);
                }
            } else if(isFLUSH_NOTE(msg)) {
                // Окно закрывают: C++ ждёт явный NOTE_FLUSH_RESULT и только
                // затем уничтожает окно. При конфликте/ошибке окно остаётся
                // открытым с уже существующими элементами решения конфликта.
                flushPendingRef.current=true;
                const desired=titleRef.current.trim();
                if(!desired) {
                    titleRef.current=savedTitleRef.current;
                    setTitle(savedTitleRef.current);
                    setTitleError(null);
                }
                if(requestTitleSave()) {
                    // Сначала дожидаемся сохранения имени, потом флашим текст.
                    titleFlushPendingRef.current=true;
                    return;
                }
                runFlushText();
            } else if(isNOTE_RENAME_RESULT(msg)&&msg.payload.id===note.id) {
                titleInFlightRef.current=false;
                setTitleSaving(false);
                if(msg.payload.ok) {
                    savedTitleRef.current=(msg.payload.title??titleSentRef.current).trim();
                    setTitleError(null);
                    if(requestTitleSave()) return;
                } else {
                    setTitleError(msg.payload.error??t('lng_failed_save'));
                    if(titleFlushPendingRef.current) {
                        titleFlushPendingRef.current=false;
                        sendFlushResult(false);
                        return;
                    }
                }
                if(titleFlushPendingRef.current) {
                    titleFlushPendingRef.current=false;
                    runFlushText();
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
                    sendFlushResult(false);
                }
            }
        });
        setLoadError(null);
        sendMessage('GET_NOTE_TEXT',{id: note.id});
        return () => {
            off();
            clearSaveTimer();
            clearProbe();
            if(titleTimerRef.current!==null) {
                window.clearTimeout(titleTimerRef.current);
                titleTimerRef.current=null;
            }
        };
    },[note.id]);

    const handleTitleChange=(e: React.ChangeEvent<HTMLInputElement>) => {
        titleRef.current=e.target.value;
        setTitle(e.target.value);
        setTitleError(null);
    };

    const handleTitleBlur=() => {
        const raw=titleRef.current;
        const trimmed=raw.trim();
        setTitleError(null);
        if(!trimmed) {
            titleRef.current=savedTitleRef.current;
            setTitle(savedTitleRef.current);
            return;
        }
        if(trimmed!==raw) {
            titleRef.current=trimmed;
            setTitle(trimmed);
        }
        if(titleInFlightRef.current) return;
        if(trimmed!==savedTitleRef.current) requestTitleSave();
    };

    const handleTitleKeyDown=(e: React.KeyboardEvent<HTMLInputElement>) => {
        if(e.key==='Enter') {
            e.preventDefault();
            e.currentTarget.blur();
        } else if(e.key==='Escape') {
            e.preventDefault();
            titleRef.current=savedTitleRef.current;
            setTitle(savedTitleRef.current);
            setTitleError(null);
            e.currentTarget.blur();
        }
    };

    const handleChange=(e: React.ChangeEvent<HTMLTextAreaElement>) => {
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
        // более свежую версию.
        if(dirtyRef.current&&saveState!=='saving'&&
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
        if(loading||loadError||disabled||!dirty) return;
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
    },[text,dirty,loading,loadError,disabled,saveState]);

    const applyEdit=(result: EditResult) => {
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
            if(dirtyRef.current&&!disabled&&
                textRef.current!==originalRef.current&&
                lastSent()!==textRef.current) {
                sentQueueRef.current.push(textRef.current);
                saveNoteText(note.id,savedTitleRef.current,textRef.current);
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

    // Восстановление сохранённой позиции чтения после рендера/перехода в «Просмотр».
    useEffect(() => {
        if(tab!=='view'||loading||loadError) return;
        if(!scrollReceivedRef.current||scrollNoteIdRef.current!==note.id) return;
        const raf=requestAnimationFrame(() => {
            const el=previewRef.current;
            if(!el) return;
            // Готовы отправлять только после появления реального preview.
            scrollReadyRef.current=true;
            const {pos}=scrollRef.current;
            const max=Math.max(0,el.scrollHeight-el.clientHeight);
            el.scrollTop=Math.min(Math.max(0,pos),max);
        });
        return () => cancelAnimationFrame(raf);
    },[tab,loading,loadError,text,scrollVersion,note.id]);

    // Перед уходом из «Просмотра» отдаём последнюю позицию сразу, не ждём throttle.
    useEffect(() => {
        if(prevTabRef.current==='view'&&tab!=='view') flushScrollTimer();
        prevTabRef.current=tab;
        // eslint-disable-next-line react-hooks/exhaustive-deps
    },[tab]);

    // Перед unmount/закрытием окна — последняя позиция чтения.
    useEffect(() => {
        const id=note.id;
        const flush=() => sendScrollNow(id);
        const onPageHide=() => flush();
        window.addEventListener('pagehide',onPageHide);
        window.addEventListener('beforeunload',onPageHide);
        return () => {
            window.removeEventListener('pagehide',onPageHide);
            window.removeEventListener('beforeunload',onPageHide);
            if(scrollTimerRef.current!==null) {
                window.clearTimeout(scrollTimerRef.current);
                scrollTimerRef.current=null;
            }
            flush();
        };
    },[note.id]);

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

    const canSave=!loading&&!disabled&&saveState!=='saving'&&saveState!=='conflict'&&
        !loadError&&(dirty||saveState==='error');

    let statusText='';
    let statusIsError=false;
    if(loading) {
        statusText=t('lng_loading');
    } else if(loadError) {
        statusText=t('lng_load_error',{error:loadError});
        statusIsError=true;
    } else if(saveState==='conflict') {
        statusText=t('lng_note_changed_elsewhere_edits_saved');
        statusIsError=true;
    } else if(saveState==='saving') {
        statusText=t('lng_saving');
    } else if(saveState==='error') {
        statusText=saveError? t('lng_save_error_2',{error:saveError}):t('lng_save_error');
        statusIsError=true;
    } else if(saveState==='saved') {
        if(syncState==='pending') {
            statusText=t('lng_syncing_2');
        } else if(syncState==='synced') {
            statusText=t('lng_saved_synced');
        } else if(syncState==='failed') {
            statusText=t('lng_saved_locally_sync_failed');
            statusIsError=true;
        } else {
            statusText=t('lng_saved_locally');
        }
    } else if(dirty) {
        statusText=t('lng_unsaved_changes');
    } else {
        statusText=t('lng_done');
    }
    const footerStatusText=statusNotice?statusNotice.text:statusText;
    const footerStatusIsError=statusNotice?statusNotice.error:statusIsError;

    const storeFolderPath=folderPathFromStore(folders,note.folderId);
    const rawFolderPath=(folderPath||storeFolderPath).trim();
    const hasFolder=!!rawFolderPath||!!note.folderId;
    const breadcrumb=breadcrumbFromPath(rawFolderPath,hasFolder);
    const wordCount=text.trim()?text.trim().split(/\s+/).filter(Boolean).length:0;
    const wordCategory=pluralCategory(wordCount);
    const wordLabel=wordCount===0
        ? t('lng_0_words')
        : wordCategory==='one'
            ? t('lng_word',{count:wordCount})
            : wordCategory==='few'
                ? t('lng_words_2',{count:wordCount})
                : t('lng_words',{count:wordCount});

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
                        <input
                            className={`note-title-input${titleError? ' has-error':''}`}
                            value={title}
                            maxLength={NOTE_TITLE_MAX}
                            placeholder={t('lng_note_name')}
                            aria-label={t('lng_note_name')}
                            aria-busy={titleSaving}
                            title={titleError??t('lng_note_name')}
                            disabled={disabled||loading||!!loadError}
                            autoComplete="off"
                            spellCheck={false}
                            onChange={handleTitleChange}
                            onBlur={handleTitleBlur}
                            onKeyDown={handleTitleKeyDown}
                            onMouseDown={(e) => e.stopPropagation()}
                        />
                        {titleError ? (
                            <div className="note-head-breadcrumb note-head-error" role="alert" title={titleError}>
                                {titleError}
                            </div>
                        ) : breadcrumb&&(
                            <div className="note-head-breadcrumb" title={breadcrumb}>{breadcrumb}</div>
                        )}
                    </div>
                </div>
                <div className="note-floating-actions">
                    <div className="note-tabs" onMouseDown={(e) => e.stopPropagation()}>
                        <button className={`note-tab${tab==='edit'? ' active':''}`} onClick={() => setTab('edit')}>
                            {t('lng_editor')}
                        </button>
                        <button className={`note-tab${tab==='view'? ' active':''}`} onClick={() => setTab('view')}>
                            {t('lng_preview')}
                        </button>
                    </div>
                    <button
                        className="modal-btn primary note-save-btn"
                        onClick={handleSave}
                        disabled={!canSave}
                    >
                        {saveState==='saving'? t('lng_saving'):t('lng_save')}
                    </button>
                    {standalone? (
                        <div className="window-controls note-window-controls" role="group" aria-label={t('lng_note_window')}>
                            <span className="win-sep" />
                            <button className="win-btn" onClick={() => sendMessage('NOTE_WINDOW_MINIMIZE')}
                                title={t('lng_minimize_window')} aria-label={t('lng_minimize_window')}>
                                <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                    stroke="currentColor" strokeWidth="1.25" strokeLinecap="round">
                                    <path d="M2 5h6" />
                                </svg>
                            </button>
                            <button className="win-btn" onClick={() => sendMessage('NOTE_WINDOW_TOGGLE_MAXIMIZE')}
                                title={maximized? t('lng_restore_window'):t('lng_maximize_window')}
                                aria-label={maximized? t('lng_restore_window'):t('lng_maximize_window')}>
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
                                title={t('lng_close_window')} aria-label={t('lng_close_window')}>
                                <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                    stroke="currentColor" strokeWidth="1.25" strokeLinecap="round">
                                    <path d="M2.2 2.2l5.6 5.6M7.8 2.2 2.2 7.8" />
                                </svg>
                            </button>
                        </div>
                    ):(
                        <button className="note-floating-close" onClick={handleClose} title={t('lng_close')}>×</button>
                    )}
                </div>
            </div>

                {tab==='edit'&&!loading&&!loadError&&(
    <div className="note-md-toolbar" role="toolbar" aria-label={t('lng_markdown_formatting')}>
        <button type="button" title={t('lng_undo_ctrl_z')} aria-label={t('lng_undo_ctrl_z')}
            aria-keyshortcuts="Control+Z" onClick={undoEdit} disabled={history.past.length===0}>&#8630;</button>
        <button type="button" title={t('lng_redo_ctrl_y')} aria-label={t('lng_redo_ctrl_y')}
            aria-keyshortcuts="Control+Y" onClick={redoEdit} disabled={history.future.length===0}>&#8631;</button>
        <span className="note-md-sep"/>
        <button type="button" title={t('lng_bold_ctrl_b')} onClick={mdBold}><b>B</b></button>
        <button type="button" title={t('lng_italic_ctrl')} onClick={mdItalic}><i>I</i></button>
        <button type="button" title={t('lng_strikethrough')} onClick={mdStrike}><s>S</s></button>
        <span className="note-md-sep"/>
        <button type="button" title={t('lng_heading_1')} onClick={mdH1}>H1</button>
        <button type="button" title={t('lng_heading_2')} onClick={mdH2}>H2</button>
        <button type="button" title={t('lng_heading_3')} onClick={mdH3}>H3</button>
        <span className="note-md-sep"/>
        <button type="button" title={t('lng_bulleted_list')} onClick={mdBullet}>&bull;</button>
        <button type="button" title={t('lng_numbered_list')} onClick={mdOrdered}>1.</button>
        <button type="button" title={t('lng_checkbox')} onClick={mdCheckbox}>&#9744;</button>
        <button type="button" title={t('lng_quote')} onClick={mdQuote}>&gt;</button>
        <span className="note-md-sep"/>
        <button type="button" title={t('lng_inline_code')} onClick={mdInlineCode}>&lt;/&gt;</button>
        <button type="button" title={t('lng_code_block')} onClick={mdCodeBlock}>```</button>
        <button type="button" title={t('lng_link_ctrl_k')} onClick={mdLink}>&#128279;</button>
        <button type="button" title={t('lng_table')} onClick={mdTable}>&#9638;</button>
        <button type="button" title={t('lng_horizontal_line')} onClick={mdHr}>&mdash;</button>
    </div>
                )}

                <div className="note-body">
                    {
                        loading?(
                    <div className="note-status">{t('lng_loading')}</div>
                ) : tab==='edit'? (
    <textarea
                        ref={textareaRef}
                        className="note-editor"
                        value={text}
onChange={handleChange}
onKeyDown={(e) => {
    if(!(e.ctrlKey||e.metaKey)) return;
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
    <div className="note-preview" ref={previewRef} onScroll={handlePreviewScroll}>
    <RenderedMarkdown text={text}/>
        </div>
                )}
</div>

    <div className={`note-footer${footerStatusIsError? ' error':''}`}>
        <div className="note-wordcount">{wordLabel}</div>
        <div className="note-footer-right">
            {saveState==='conflict'&&(
                <div className="note-conflict" role="group" aria-label={t('lng_note_version_conflict')}>
                    <button className="modal-btn" onClick={reloadFromDisk} title={t('lng_take_disk_version_draft_lost')}>
                        {t('lng_load_new_version')}
                    </button>
                    <button className="modal-btn primary" onClick={forceSave} title={t('lng_overwrite_version')}>
                        {t('lng_save_version')}
                    </button>
                </div>
            )}
            {dirty&&saveState!=='saving'&&saveState!=='conflict'&&(
                <span className="note-autosave-hint" title={t('lng_edits_saved_automatically')}>
                    {t('lng_autosave')}
                </span>
            )}
            {loadError&&(
                <button className="modal-btn" onClick={retryLoad}>
                    {t('lng_retry')}
                </button>
            )}
            <div className="note-status" role="status" aria-live="polite">{footerStatusText}</div>
        </div>
    </div>
            </div>
    );
};

export default NoteWindow;
