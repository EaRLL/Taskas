import React,{
    useCallback,
    useEffect,
    useMemo,
    useRef,
    useState,
} from 'react';
import {useNotes} from '../store/notes';
import {Note,NoteFolder} from '../ipc/types';
import {sendMessage} from '../ipc';
import NoteNameDialog from './dialogs/NoteNameDialog';
import Modal from './dialogs/Modal';
import NotesOverview from './NotesOverview';
import {t,pluralCategory} from '../i18n';
import './notes.css';
import './notes-folders.css';

interface Props {
    disabled?: boolean;
}

type FolderView='all'|'unfiled'|string;
type FolderEditorState={
    mode: 'create';
    parentId: string;
}|{
    mode: 'edit';
    folder: NoteFolder;
};

const CONFIRM_TIMEOUT_MS=5000;
const SIDEBAR_KEY='taskas.notes.sidebarWidth';
const MIN_SIDEBAR=220;
const MIN_CONTENT=480;
const SPLITTER=10;
// Прогрев скрытого окна заметки запрашиваем один раз за жизнь окна.
let prewarmRequested=false;

const FOLDER_COLORS=[
    '#2B2A27','#5A5750','#8C877D','#B3A898','#D6CCBC',
    '#2F6A54','#4F8C75','#6E9C8F','#A8C3B5','#DCEBE3',
    '#8E3F28','#B85C3F','#C96A4B','#E2A45E','#F4D9B8',
    '#3D5A7A','#5B7FA6','#7E9CC4','#8E86B8','#C9C3E0',
    '#A94F6B','#D08A6A','#B58A5E','#6E9C8E','#C9C0B2',
];

function plural(n: number,one: string,few: string,many: string): string {
    // Для ru Intl даёт one/few/many по тем же правилам, что были вручную;
    // для en 1 → one, 2/21 → other → many.
    const category=pluralCategory(n);
    if(category==='one') return one;
    if(category==='few') return few;
    return many;
}
function notesCount(n: number): string {
    return t('lng_count_unit',{count:n,unit:plural(n,t('lng_note'),t('lng_notes_2'),t('lng_notes_3'))});
}
function foldersCount(n: number): string {
    return t('lng_count_unit',{count:n,unit:plural(n,t('lng_folder_2'),t('lng_folders_2'),t('lng_folders_3'))});
}
function countSummary(notes: number,folders: number): string {
    const parts: string[]=[];
    if(notes>0) parts.push(notesCount(notes));
    if(folders>0) parts.push(foldersCount(folders));
    return parts.length>0? parts.join(t('lng_and')):t('lng_empty');
}
function maxSidebarWidth(): number {
    const split=Math.max(0,window.innerWidth-48);
    return Math.max(MIN_SIDEBAR,split-SPLITTER-MIN_CONTENT);
}
function clampSidebarWidth(w: number): number {
    return Math.min(Math.max(w,MIN_SIDEBAR),maxSidebarWidth());
}
function readSidebarWidth(): number {
    try {
        const raw=localStorage.getItem(SIDEBAR_KEY);
        if(raw) {
            const n=Number(raw);
            if(Number.isFinite(n)) return clampSidebarWidth(n);
        }
    } catch { /* localStorage may be disabled */ }
    return 280;
}
function normalizeHexColor(raw: string): string {
    let c=(raw||'').replace(/^#/,'').toUpperCase();
    if(!/^[0-9A-F]{6}$/.test(c)) c='4F8C75';
    return c;
}

interface FolderCounts {
    notes: number;
    folders: number;
}

const FolderIcon: React.FC<{color: string;className?: string}>=({color,className})=>(
    <svg className={className??'tree-folder-svg'} style={{color}} viewBox="0 0 24 24"
        fill="none" stroke="currentColor" strokeWidth="1.7"
        strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="M3.5 7.5a2 2 0 0 1 2-2h4l2 2h7a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2v-10z" />
    </svg>
);
const LayersIcon: React.FC<{color: string}> = ({color}) => (
    <svg className="tree-folder-svg" style={{color}} viewBox="0 0 24 24"
        fill="none" stroke="currentColor" strokeWidth="1.7"
        strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="m12 3 9 5-9 5-9-5 9-5z" />
        <path d="m3 12 9 5 9-5" />
        <path d="m3 16 9 5 9-5" />
    </svg>
);
const Chevron: React.FC<{open: boolean}> = ({open}) => (
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2"
        strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d={open? 'm6 9 6 6 6-6':'m9 6 6 6-6 6'} />
    </svg>
);
const PlusIcon: React.FC=() => (
    <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        strokeWidth="2" strokeLinecap="round" aria-hidden="true">
        <path d="M12 5v14M5 12h14" />
    </svg>
);

function buildFolderCounts(folders: NoteFolder[],notes: Note[]): Map<string,FolderCounts> {
    const byId=new Map(folders.map((f)=>[f.id,f]));
    const directNotes=new Map<string,number>();
    for(const n of notes) {
        directNotes.set(n.folderId,(directNotes.get(n.folderId)??0)+1);
    }
    const children=new Map<string,NoteFolder[]>();
    for(const f of folders) {
        const parent=byId.has(f.parentId)? f.parentId:'';
        const list=children.get(parent)??[];
        list.push(f);
        children.set(parent,list);
    }
    const result=new Map<string,FolderCounts>();
    const visiting=new Set<string>();
    const walk=(f: NoteFolder): FolderCounts => {
        if(result.has(f.id)) return result.get(f.id)!;
        if(visiting.has(f.id)) return {notes: 0,folders: 0};
        visiting.add(f.id);
        let notesCnt=directNotes.get(f.id)??0;
        let foldersCnt=0;
        for(const child of children.get(f.id)??[]) {
            const c=walk(child);
            notesCnt+=c.notes;
            foldersCnt+=c.folders+1;
        }
        visiting.delete(f.id);
        const value={notes: notesCnt,folders: foldersCnt};
        result.set(f.id,value);
        return value;
    };
    for(const f of folders) walk(f);
    return result;
}

function buildFolderPath(byId: Map<string,NoteFolder>,folderId: string): NoteFolder[] {
    const path: NoteFolder[]=[];
    const seen=new Set<string>();
    let cur=folderId;
    while(cur&&byId.has(cur)&&!seen.has(cur)) {
        seen.add(cur);
        const f=byId.get(cur)!;
        path.push(f);
        cur=f.parentId;
    }
    return path.reverse();
}

const FolderEditor: React.FC<{
    mode: 'create'|'edit';
    folder?: NoteFolder;
    parentLabel: string;
    onSubmit: (name: string,color: string)=>void;
    onClose: ()=>void;
}>=({mode,folder,parentLabel,onSubmit,onClose}) => {
    const [name,setName]=useState(folder?.name??'');
    const [color,setColor]=useState(normalizeHexColor(folder?.color??'4F8C75'));
    const [error,setError]=useState<string|null>(null);
    const inputRef=useRef<HTMLInputElement|null>(null);

    useEffect(() => {
        inputRef.current?.focus();
        inputRef.current?.select();
    },[]);

    const handleSubmit=() => {
        const trimmed=name.trim();
        if(!trimmed) {
            setError(t('lng_folder_name_cannot_empty'));
            return;
        }
        if(trimmed.length>64) {
            setError(t('lng_name_too_long_maximum_64_characters'));
            return;
        }
        onSubmit(trimmed,normalizeHexColor(color));
        onClose();
    };

    return (
        <div className="folder-editor-layer" onMouseDown={onClose}>
            <div className="folder-popover" onMouseDown={(e) => e.stopPropagation()}>
                <div className="folder-popover-title">
                    {mode==='create'? t('lng_new_folder'):t('lng_folder')}
                </div>
                <div className="folder-popover-sub">{parentLabel}</div>
                <label className="folder-form-label" htmlFor="taskas-folder-name">{t('lng_name')}</label>
                <input
                    id="taskas-folder-name"
                    ref={inputRef}
                    className="folder-name-input"
                    value={name}
                    maxLength={64}
                    autoComplete="off"
                    onChange={(e) => {setName(e.target.value); setError(null);}}
                    onKeyDown={(e) => {if(e.key==='Enter') handleSubmit();}}
                />
                {error&&<div className="folder-form-error" role="alert">{error}</div>}
                <label className="folder-form-label">{t('lng_color')}</label>
                <div className="swatch-grid" role="group" aria-label={t('lng_folder_color')}>
                    {FOLDER_COLORS.map((c) => {
                        const value=c.slice(1).toUpperCase();
                        return (
                            <button
                                key={c}
                                type="button"
                                className={`swatch${color===value? ' selected':''}`}
                                style={{background:c}}
                                title={value}
                                aria-label={t('lng_color_2',{value})}
                                onClick={() => setColor(value)}
                            />
                        );
                    })}
                </div>
                <div className="folder-popover-actions">
                    <button className="modal-btn" onClick={onClose}>{t('lng_cancel')}</button>
                    <button className="modal-btn primary" onClick={handleSubmit}>
                        {mode==='create'? t('lng_create'):t('lng_save')}
                    </button>
                </div>
            </div>
        </div>
    );
};

const NotesPanel: React.FC<Props>=({disabled}) => {
    const {
        notes,folders,loading,error,
        createNote,deleteNote,moveNote,
        createFolder,renameFolder,moveFolder,deleteFolder,
    }=useNotes();

    // Пока пользователь выбирает заметку, заранее поднимаем WebView2.
    // Окно остаётся скрытым; повторное открытие заметок станет быстрым.
    useEffect(() => {
        if(prewarmRequested||disabled||notes.length===0) return;
        const note=notes[0];
        const timer=window.setTimeout(() => {
            if(prewarmRequested) return;
            prewarmRequested=true;
            sendMessage('PREWARM_NOTE_WINDOW',{id:note.id,title:note.title});
        },300);
        return () => window.clearTimeout(timer);
    },[notes,disabled]);

    const [view,setView]=useState<FolderView>('all');
    const [mode,setMode]=useState<'folders'|'overview'>('folders');
    const [collapsed,setCollapsed]=useState<Set<string>>(() => new Set());
    const [searchQuery,setSearchQuery]=useState('');
    const [showAdd,setShowAdd]=useState(false);
    const [confirmId,setConfirmId]=useState<string|null>(null);
    const [actionError,setActionError]=useState<string|null>(null);
    const [sidebarWidth,setSidebarWidth]=useState<number>(readSidebarWidth);
    const [editor,setEditor]=useState<FolderEditorState|null>(null);
    const [deleteTarget,setDeleteTarget]=useState<NoteFolder|null>(null);
    const [folderMenuId,setFolderMenuId]=useState<string|null>(null);
    const [dropTarget,setDropTarget]=useState<string|null>(null);
    const confirmTimerRef=useRef<number|null>(null);
    const pendingCreateRef=useRef<{name: string;parentId: string}|null>(null);
    const splitterDragRef=useRef<{startX: number;startWidth: number}|null>(null);

    const locked=!!disabled;

    const byId=useMemo(() => new Map(folders.map((f) => [f.id,f])),[folders]);
    const childrenByParent=useMemo(() => {
        const map=new Map<string,NoteFolder[]>();
        for(const f of folders) {
            const parent=byId.has(f.parentId)? f.parentId:'';
            const list=map.get(parent)??[];
            list.push(f);
            map.set(parent,list);
        }
        return map;
    },[folders,byId]);
    const counts=useMemo(() => buildFolderCounts(folders,notes),[folders,notes]);
    const totalNotes=notes.length;
    const unfiledNotes=useMemo(() => notes.filter((n) => !n.folderId),[notes]);
    const currentFolder=view!=='all'&&view!=='unfiled'? byId.get(view)??null:null;
    const currentCounts=currentFolder
        ? counts.get(currentFolder.id)??{notes:0,folders:0}
        : view==='all'
            ? {notes: totalNotes,folders: folders.length}
            : {notes: unfiledNotes.length,folders: 0};
    const directNotes=useMemo(() => {
        let list: Note[];
        if(view==='all') list=notes;
        else if(view==='unfiled') list=unfiledNotes;
        else list=notes.filter((n) => n.folderId===view);
        const q=searchQuery.trim().toLowerCase();
        if(q) list=list.filter((n) => n.title.toLowerCase().includes(q));
        return list;
    },[notes,unfiledNotes,view,searchQuery]);
    const directNotesAll=useMemo(() => {
        if(view==='all') return notes;
        if(view==='unfiled') return unfiledNotes;
        return notes.filter((n) => n.folderId===view);
    },[notes,unfiledNotes,view]);
    const subfolders=useMemo(() => {
        if(!currentFolder||searchQuery.trim()) return [];
        return childrenByParent.get(currentFolder.id)??[];
    },[currentFolder,childrenByParent,searchQuery]);
    const path=useMemo(() => {
        if(currentFolder) return buildFolderPath(byId,currentFolder.id);
        return [];
    },[byId,currentFolder]);
    const menuFolder=folderMenuId? byId.get(folderMenuId)??null:null;

    // Если выбранную папку удалили (в т.ч. с другого устройства) — на «Все».
    useEffect(() => {
        if(view!=='all'&&view!=='unfiled'&&!byId.has(view)) setView('all');
    },[view,byId]);

    // Только что созданную папку выбираем, когда C++ пришлёт её id.
    useEffect(() => {
        const pending=pendingCreateRef.current;
        if(!pending) return;
        const found=folders.find((f) => f.name===pending.name&&f.parentId===pending.parentId);
        if(found) {
            pendingCreateRef.current=null;
            setView(found.id);
            setMode('folders');
            setCollapsed((prev) => {
                const next=new Set(prev);
                let cur=found.parentId;
                const seen=new Set<string>();
                let changed=false;
                while(cur&&byId.has(cur)&&!seen.has(cur)) {
                    seen.add(cur);
                    if(next.delete(cur)) changed=true;
                    cur=byId.get(cur)?.parentId??'';
                }
                return changed? next:prev;
            });
        }
    },[folders,byId]);

    useEffect(() => {
        const onResize=() => setSidebarWidth((w) => clampSidebarWidth(w));
        window.addEventListener('resize',onResize);
        return () => window.removeEventListener('resize',onResize);
    },[]);

    useEffect(() => {
        try { localStorage.setItem(SIDEBAR_KEY,String(sidebarWidth)); } catch { /* ignore */ }
    },[sidebarWidth]);

    useEffect(() => {
        if(!folderMenuId) return;
        const onDown=(e: MouseEvent) => {
            const target=e.target as HTMLElement|null;
            if(target&&(target.closest('.folder-menu')||target.closest('.folder-menu-trigger'))) return;
            setFolderMenuId(null);
        };
        document.addEventListener('mousedown',onDown,true);
        return () => document.removeEventListener('mousedown',onDown,true);
    },[folderMenuId]);

    const clearConfirmTimer=useCallback(() => {
        if(confirmTimerRef.current!==null) {
            window.clearTimeout(confirmTimerRef.current);
            confirmTimerRef.current=null;
        }
    },[]);

    useEffect(() => clearConfirmTimer,[]);
    useEffect(() => {
        if(locked) {
            clearConfirmTimer();
            setConfirmId(null);
        }
    },[locked]);

    const armConfirm=(id: string) => {
        clearConfirmTimer();
        setConfirmId(id);
        confirmTimerRef.current=window.setTimeout(() => {
            confirmTimerRef.current=null;
            setConfirmId(null);
        },CONFIRM_TIMEOUT_MS);
    };

    const selectFolder=(id: string) => {
        setView(id);
        setMode('folders');
        setFolderMenuId(null);
        // Раскрываем всех предков, чтобы строка была видна.
        const ancestors: string[]=[];
        let cur=byId.get(id)?.parentId??'';
        const seen=new Set<string>();
        while(cur&&byId.has(cur)&&!seen.has(cur)) {
            seen.add(cur);
            ancestors.push(cur);
            cur=byId.get(cur)?.parentId??'';
        }
        if(ancestors.length) {
            setCollapsed((prev) => {
                let changed=false;
                const next=new Set(prev);
                for(const a of ancestors) {
                    if(next.delete(a)) changed=true;
                }
                return changed? next:prev;
            });
        }
    };

    const toggleFolder=(id: string) => {
        setCollapsed((prev) => {
            const next=new Set(prev);
            if(next.has(id)) next.delete(id);
            else next.add(id);
            return next;
        });
    };

    const openCreateFolder=(parentId: string) => {
        setMode('folders');
        setActionError(null);
        setEditor({mode: 'create',parentId});
    };
    const openEditFolder=(folder: NoteFolder) => {
        setMode('folders');
        setActionError(null);
        setEditor({mode: 'edit',folder});
    };

    const pendingCreateNoteFolderRef=useRef<string>('');
    const handleSelect=() => {
        if(locked) return;
        setMode('folders');
        pendingCreateNoteFolderRef.current=currentFolder? currentFolder.id:'';
        setShowAdd(true);
    };

    const handleOpen=(n: Note) => {
        if(locked) return;
        sendMessage('OPEN_NOTE_WINDOW',{id: n.id,title: n.title});
    };

    const handleDeleteNote=(n: Note) => {
        if(locked) return;
        if(confirmId===n.id) {
            clearConfirmTimer();
            setConfirmId(null);
            deleteNote(n.id);
        }
        else armConfirm(n.id);
    };

    const folderHasChildren=(id: string) => (childrenByParent.get(id)??[]).length>0;

    const isFolderDescendant=(ancestorId: string,nodeId: string): boolean => {
        let cur=nodeId;
        const seen=new Set<string>();
        while(cur&&byId.has(cur)&&!seen.has(cur)) {
            seen.add(cur);
            if(cur===ancestorId) return true;
            cur=byId.get(cur)?.parentId??'';
        }
        return false;
    };
    const handleDropOnFolder=(targetId: string,e: React.DragEvent) => {
        e.preventDefault();
        e.stopPropagation();
        setDropTarget(null);
        if(locked) return;
        const noteId=e.dataTransfer.getData('application/x-taskas-note');
        const draggedFolderId=e.dataTransfer.getData('application/x-taskas-folder');
        if(noteId) {
            moveNote(noteId,targetId);
            return;
        }
        if(draggedFolderId) {
            if(draggedFolderId===targetId||isFolderDescendant(draggedFolderId,targetId)) {
                setActionError(t('lng_folder_cannot_nested_itself'));
                return;
            }
            moveFolder(draggedFolderId,targetId);
        }
    };
    const dragOver=(key: string,e: React.DragEvent) => {
        e.preventDefault();
        e.stopPropagation();
        if(!locked) setDropTarget(key);
    };
    const dragLeave=(key: string) => {
        if(dropTarget===key) setDropTarget(null);
    };
    const startDragNote=(e: React.DragEvent,n: Note) => {
        if(locked) {e.preventDefault(); return;}
        e.dataTransfer.setData('application/x-taskas-note',n.id);
        e.dataTransfer.effectAllowed='move';
    };
    const startDragFolder=(e: React.DragEvent,f: NoteFolder) => {
        if(locked) {e.preventDefault(); return;}
        e.dataTransfer.setData('application/x-taskas-folder',f.id);
        e.dataTransfer.effectAllowed='move';
    };

    const handleSplitterDown=(e: React.PointerEvent) => {
        if(e.button!==0) return;
        e.preventDefault();
        splitterDragRef.current={startX: e.clientX,startWidth: sidebarWidth};
        const onMove=(ev: PointerEvent) => {
            const d=splitterDragRef.current;
            if(!d) return;
            setSidebarWidth(clampSidebarWidth(d.startWidth+ev.clientX-d.startX));
        };
        const onUp=() => {
            splitterDragRef.current=null;
            document.removeEventListener('pointermove',onMove);
            document.removeEventListener('pointerup',onUp);
            document.body.style.cursor='';
            document.body.style.userSelect='';
        };
        document.body.style.cursor='col-resize';
        document.body.style.userSelect='none';
        document.addEventListener('pointermove',onMove);
        document.addEventListener('pointerup',onUp);
    };
    const handleSplitterKey=(e: React.KeyboardEvent) => {
        if(e.key==='ArrowLeft'||e.key==='ArrowRight') {
            e.preventDefault();
            setSidebarWidth((w) => clampSidebarWidth(w+(e.key==='ArrowLeft'? -16:16)));
        }
    };

    const editorParentLabel=editor?.mode==='create'
        ? (editor.parentId&&byId.get(editor.parentId)
            ? t('lng_in_folder',{name:byId.get(editor.parentId)!.name})
            : t('lng_at_root'))
        : (editor?.folder? t('lng_quoted_name',{name:editor.folder.name}) : '');

    const directTargetNotes=deleteTarget
        ? notes.filter((n) => n.folderId===deleteTarget.id)
        : [];

    const folderMenu=(f: NoteFolder) => (
        <div className="folder-menu" role="menu">
            <button role="menuitem" onClick={() => {setFolderMenuId(null); openCreateFolder(f.id);}}>
                {t('lng_new_subfolder')}
            </button>
            <button role="menuitem" onClick={() => {setFolderMenuId(null); openEditFolder(f);}}>
                {t('lng_rename_color')}
            </button>
            <button role="menuitem" className="danger" onClick={() => {
                setFolderMenuId(null);
                setDeleteTarget(f);
            }}>
                {t('lng_delete_folder')}
            </button>
        </div>
    );

    const renderTreeFolder=(f: NoteFolder,level: number): React.ReactNode => {
        const children=childrenByParent.get(f.id)??[];
        const isOpen=!collapsed.has(f.id);
        const cnt=counts.get(f.id)??{notes:0,folders:0};
        return (
            <React.Fragment key={f.id}>
                <div
                    className={`notes-tree-row${mode==='folders'&&view===f.id? ' active':''}${dropTarget===f.id? ' drop-target':''}`}
                    style={{paddingLeft: 10+level*14}}
                    role="treeitem"
                    aria-selected={mode==='folders'&&view===f.id}
                    aria-expanded={children.length? isOpen:undefined}
                    draggable={!locked}
                    onDragStart={(e) => startDragFolder(e,f)}
                    onDragOver={(e) => dragOver(f.id,e)}
                    onDragLeave={() => dragLeave(f.id)}
                    onDrop={(e) => handleDropOnFolder(f.id,e)}
                    onClick={() => selectFolder(f.id)}
                    title={countSummary(cnt.notes,cnt.folders)}
                >
                    {children.length>0? (
                        <button
                            type="button"
                            className="tree-chevron-btn"
                            onClick={(e) => {e.stopPropagation(); toggleFolder(f.id);}}
                            aria-label={isOpen? t('lng_collapse_folder'):t('lng_expand_folder')}
                        >
                            <Chevron open={isOpen} />
                        </button>
                    ):<span className="tree-spacer" />}
                    <FolderIcon color={f.color} />
                    <span className="tree-name">{f.name}</span>
                    <span className="tree-count">{cnt.notes}</span>
                    <button
                        type="button"
                        className="tree-more-btn folder-menu-trigger"
                        onClick={(e) => {
                            e.stopPropagation();
                            selectFolder(f.id);
                            setFolderMenuId(f.id);
                        }}
                        aria-label={t('lng_actions_folder',{name:f.name})}
                        title={t('lng_folder_actions')}
                    >⋯</button>
                </div>
                {children.length>0&&isOpen&&children.map((ch) => renderTreeFolder(ch,level+1))}
            </React.Fragment>
        );
    };

    const rootFolders=childrenByParent.get('')??[];

    return (
        <div className="notes-panel">
            <div className="notes-toolbar">
                <button
                    className="task-search-add"
                    onClick={handleSelect}
                    disabled={locked}
                    title={t('lng_create_note')}
                >
                    {t('lng_note_2')}
                </button>
                <div
                    className="notes-mode-toggle"
                    role="tablist"
                    aria-label={`${t('lng_folders')} / ${t('lng_overview')}`}
                >
                    <button
                        type="button"
                        role="tab"
                        aria-selected={mode==='folders'}
                        className={`notes-mode-btn${mode==='folders'? ' active':''}`}
                        onClick={() => setMode('folders')}
                    >
                        {t('lng_folders')}
                    </button>
                    <button
                        type="button"
                        role="tab"
                        aria-selected={mode==='overview'}
                        className={`notes-mode-btn${mode==='overview'? ' active':''}`}
                        onClick={() => setMode('overview')}
                    >
                        {t('lng_overview')}
                    </button>
                </div>
                {mode==='folders'&&(
                    <input
                        className="task-search-input"
                        type="search"
                        placeholder={t('lng_search_note_name')}
                        aria-label={t('lng_search_notes_name')}
                        autoComplete="off"
                        value={searchQuery}
                        onChange={(e) => setSearchQuery(e.target.value)}
                        style={{flex: 1}}
                    />
                )}
            </div>

            {(error||actionError)&&(
                <div className="notes-error-banner" role="alert">
                    {actionError??error}
                </div>
            )}

            <div
                className="notes-split"
                style={{gridTemplateColumns: `${sidebarWidth}px ${SPLITTER}px minmax(0,1fr)`}}
            >
                <aside className="notes-sidebar">
                    <div className="notes-sidebar-title">{t('lng_folders')}</div>
                    <div className="notes-tree-scroll" role="tree" aria-label={t('lng_note_folders')}>
                        <div
                            className={`notes-tree-row root${mode==='folders'&&view==='all'? ' active':''}`}
                            role="treeitem"
                            aria-selected={mode==='folders'&&view==='all'}
                            onClick={() => {setMode('folders'); setView('all'); setFolderMenuId(null);}}
                        >
                            <span className="tree-spacer" />
                            <LayersIcon color="var(--taskas-text-muted)" />
                            <span className="tree-name">{t('lng_all_notes')}</span>
                            <span className="tree-count">{totalNotes}</span>
                        </div>
                        <div className="notes-tree-sep" />
                        {rootFolders.map((f) => renderTreeFolder(f,0))}
                        <div className="notes-tree-sep" />
                        <div
                            className={`notes-tree-row${mode==='folders'&&view==='unfiled'? ' active':''}${dropTarget==='__unfiled__'? ' drop-target':''}`}
                            role="treeitem"
                            aria-selected={mode==='folders'&&view==='unfiled'}
                            onDragOver={(e) => dragOver('__unfiled__',e)}
                            onDragLeave={() => dragLeave('__unfiled__')}
                            onDrop={(e) => handleDropOnFolder('',e)}
                            onClick={() => {setMode('folders'); setView('unfiled'); setFolderMenuId(null);}}
                        >
                            <span className="tree-spacer" />
                            <FolderIcon color="var(--taskas-text-muted)" />
                            <span className="tree-name">{t('lng_no_folder')}</span>
                            <span className="tree-count">{unfiledNotes.length}</span>
                        </div>
                    </div>
                    <button
                        type="button"
                        className="notes-new-folder"
                        disabled={locked}
                        onClick={() => openCreateFolder(currentFolder? currentFolder.id:'')}
                    >
                        <PlusIcon />
                        {t('lng_new_folder')}
                    </button>
                </aside>

                <div
                    className="notes-splitter"
                    role="separator"
                    aria-orientation="vertical"
                    aria-valuemin={MIN_SIDEBAR}
                    aria-valuemax={maxSidebarWidth()}
                    aria-valuenow={Math.round(sidebarWidth)}
                    tabIndex={0}
                    onPointerDown={handleSplitterDown}
                    onKeyDown={handleSplitterKey}
                    title={t('lng_drag_resize')}
                >
                    <span className="notes-splitter-grip"><i /><i /><i /></span>
                </div>

                <div className="notes-content">
                    {mode==='overview'? (
                        <NotesOverview
                            notes={notes}
                            folders={folders}
                            disabled={locked}
                            onOpen={handleOpen}
                        />
                    ):(
                        <>
                    <div className="folder-head">
                        <div className="breadcrumbs">
                            {currentFolder? (
                                <>
                                    <button
                                        className="breadcrumb-link"
                                        onClick={() => {setView('all'); setFolderMenuId(null);}}
                                    >{t('lng_all_notes')}</button>
                                    {path.map((f,idx) => (
                                        <React.Fragment key={f.id}>
                                            <span className="breadcrumb-sep">/</span>
                                            {idx===path.length-1? (
                                                <span className="breadcrumb-current">{f.name}</span>
                                            ):(
                                                <button
                                                    className="breadcrumb-link"
                                                    onClick={() => selectFolder(f.id)}
                                                >{f.name}</button>
                                            )}
                                        </React.Fragment>
                                    ))}
                                </>
                            ):(
                                <span className="breadcrumb-current">
                                    {view==='unfiled'? t('lng_no_folder'):t('lng_all_notes')}
                                </span>
                            )}
                        </div>
                        <div className="folder-title-row">
                            {currentFolder
                                ? <FolderIcon color={currentFolder.color} className="folder-title-icon" />
                                : view==='unfiled'
                                    ? <FolderIcon color="var(--taskas-text-muted)" className="folder-title-icon" />
                                    : <LayersIcon color="var(--taskas-text-muted)" />}
                            <span className="folder-title">
                                {currentFolder? currentFolder.name:(view==='unfiled'? t('lng_no_folder'):t('lng_all_notes'))}
                            </span>
                            <span className="folder-title-count">
                                {notesCount(currentCounts.notes)}
                                {currentCounts.folders>0&&<> · {foldersCount(currentCounts.folders)}</>}
                            </span>
                            {currentFolder&&(
                                <div className="folder-title-actions">
                                    <button
                                        type="button"
                                        className="folder-action folder-menu-trigger"
                                        onClick={() => setFolderMenuId((id) => id===currentFolder.id? null:currentFolder.id)}
                                        title={t('lng_folder_actions')}
                                        aria-label={t('lng_folder_actions')}
                                    >⋯</button>
                                </div>
                            )}
                        </div>
                        {menuFolder&&menuFolder.id===currentFolder?.id&&folderMenu(menuFolder)}
                    </div>

                    {currentFolder&&subfolders.length>0&&(
                        <>
                            <div className="section-label">{t('lng_subfolders')}</div>
                            <div className="subfolder-cards">
                                {subfolders.map((f) => {
                                    const c=counts.get(f.id)??{notes:0,folders:0};
                                    return (
                                        <div
                                            key={f.id}
                                            className={`subfolder-card${dropTarget===f.id? ' drop-target':''}`}
                                            role="button"
                                            tabIndex={0}
                                            draggable={!locked}
                                            onDragStart={(e) => startDragFolder(e,f)}
                                            onDragOver={(e) => dragOver(f.id,e)}
                                            onDragLeave={() => dragLeave(f.id)}
                                            onDrop={(e) => handleDropOnFolder(f.id,e)}
                                            onClick={() => selectFolder(f.id)}
                                            onKeyDown={(e) => {if(e.key==='Enter'||e.key===' ') {e.preventDefault(); selectFolder(f.id);}}}
                                        >
                                            <span className="subfolder-icon"><FolderIcon color={f.color} /></span>
                                            <span className="subfolder-text">
                                                <span className="subfolder-name">{f.name}</span>
                                                <span className="subfolder-sub">{countSummary(c.notes,c.folders)}</span>
                                            </span>
                                            <svg className="subfolder-chevron" viewBox="0 0 24 24" fill="none"
                                                stroke="currentColor" strokeWidth="2" strokeLinecap="round"
                                                strokeLinejoin="round" aria-hidden="true">
                                                <path d="m9 6 6 6-6 6" />
                                            </svg>
                                        </div>
                                    );
                                })}
                                <button
                                    type="button"
                                    className="subfolder-add"
                                    disabled={locked}
                                    onClick={() => openCreateFolder(currentFolder.id)}
                                >
                                    <PlusIcon />
                                    {t('lng_subfolder')}
                                </button>
                            </div>
                        </>
                    )}

                    {currentFolder&&subfolders.length===0&&!searchQuery.trim()&&(
                        <>
                            <div className="section-label">{t('lng_subfolders')}</div>
                            <div className="subfolder-cards">
                                <button
                                    type="button"
                                    className="subfolder-add"
                                    disabled={locked}
                                    onClick={() => openCreateFolder(currentFolder.id)}
                                >
                                    <PlusIcon />
                                    {t('lng_subfolder')}
                                </button>
                            </div>
                        </>
                    )}

                    <div className="section-label">
                        {t('lng_notes')}
                        <span className="count">{directNotes.length}</span>
                    </div>

                    {loading? (
                        <div className="notes-loading">{t('lng_loading')}</div>
                    ):directNotes.length===0? (
                        <div className="notes-content-empty">
                            {searchQuery.trim()
                                ? t('lng_nothing_found')
                                : directNotesAll.length===0&&(currentFolder? subfolders.length===0:true)
                                    ? t('lng_no_notes_yet')
                                    : t('lng_no_direct_notes')}
                        </div>
                    ):(
                        <div className="notes-note-list">
                            {directNotes.map((n) => {
                                const folder=n.folderId? byId.get(n.folderId):undefined;
                                return (
                                    <div
                                        key={n.id}
                                        className="note-item"
                                        draggable={!locked}
                                        onDragStart={(e) => startDragNote(e,n)}
                                        onDoubleClick={() => handleOpen(n)}
                                    >
                                        <span className="note-item-title">{n.title}</span>
                                        {view==='all'&&folder&&(
                                            <span className="note-folder-tag">
                                                <span className="folder-tag-dot" style={{background:folder.color}} />
                                                {folder.name}
                                            </span>
                                        )}
                                        <button
                                            type="button"
                                            className={`note-item-del${confirmId===n.id? ' confirm':''}`}
                                            title={locked
                                                ? t('lng_deletion_unavailable_sync')
                                                : (confirmId===n.id? t('lng_click_delete'):t('lng_delete_note'))}
                                            aria-label={confirmId===n.id? t('lng_confirm_note_deletion'):t('lng_delete_note')}
                                            disabled={locked}
                                            onClick={(e) => {e.stopPropagation(); handleDeleteNote(n);}}
                                            onDoubleClick={(e) => e.stopPropagation()}
                                        >{confirmId===n.id? t('lng_sure'):'×'}</button>
                                    </div>
                                );
                            })}
                        </div>
                    )}
                        </>
                    )}
                </div>
            </div>

            {editor&&(
                <FolderEditor
                    mode={editor.mode}
                    folder={editor.mode==='edit'? editor.folder:undefined}
                    parentLabel={editorParentLabel}
                    onSubmit={(name,color) => {
                        if(editor.mode==='create') {
                            pendingCreateRef.current={name,parentId:editor.parentId};
                            createFolder(name,color,editor.parentId);
                        }
                        else {
                            renameFolder(editor.folder.id,name,color);
                        }
                    }}
                    onClose={() => setEditor(null)}
                />
            )}

            {deleteTarget&&(
                <Modal
                    title={folderHasChildren(deleteTarget.id)
                        ? t('lng_cannot_delete_folder',{name:deleteTarget.name})
                        : t('lng_delete_folder_2',{name:deleteTarget.name})}
                    onClose={() => setDeleteTarget(null)}
                    footer={folderHasChildren(deleteTarget.id)? (
                        <button className="modal-btn primary" onClick={() => setDeleteTarget(null)}>
                            {t('lng_got_it')}
                        </button>
                    ):directTargetNotes.length>0? (
                        <>
                            <button
                                className="modal-btn danger"
                                onClick={() => {
                                    const id=deleteTarget.id;
                                    setDeleteTarget(null);
                                    if(view===id) setView('all');
                                    deleteFolder(id,'delete_notes');
                                }}
                            >
                                {t('lng_delete_nested_notes')}
                            </button>
                            <button
                                className="modal-btn primary"
                                onClick={() => {
                                    const id=deleteTarget.id;
                                    setDeleteTarget(null);
                                    if(view===id) setView('all');
                                    deleteFolder(id,'move_up');
                                }}
                            >
                                {t('lng_move_one_level_up')}
                            </button>
                        </>
                    ):(
                        <>
                            <button className="modal-btn" onClick={() => setDeleteTarget(null)}>{t('lng_cancel')}</button>
                            <button
                                className="modal-btn danger"
                                onClick={() => {
                                    const id=deleteTarget.id;
                                    setDeleteTarget(null);
                                    if(view===id) setView('all');
                                    deleteFolder(id,'delete_notes');
                                }}
                            >
                                {t('lng_delete_folder')}
                            </button>
                        </>
                    )}
                >
                    {folderHasChildren(deleteTarget.id)? (
                        <>
                            <div className="folder-warning">
                                {t('lng_folder_nested_subfolders_emptied_continuing_2')}
                            </div>
                            <div className="folder-warning-sub">
                                {t('lng_first_delete_move_nested_folders_return_deleting',{name:deleteTarget.name})}
                            </div>
                        </>
                    ):(
                        <>
                            <div className="folder-dialog-text">
                                {directTargetNotes.length>0
                                    ? t('lng_folder_contains_no_nested_folders_choose_what_notes',{summary:notesCount(directTargetNotes.length)})
                                    : t('lng_folder_no_notes_nested_folders')}
                            </div>
                            {directTargetNotes.length>0&&(
                                <div className="folder-dialog-note">
                                    {t('lng_moved_one_level_up_notes_go',{
                                        name: deleteTarget.parentId&&byId.get(deleteTarget.parentId)
                                            ? byId.get(deleteTarget.parentId)!.name
                                            : t('lng_no_folder'),
                                    })}
                                </div>
                            )}
                        </>
                    )}
                </Modal>
            )}

            {showAdd&&(
                <NoteNameDialog
                    onClose={() => setShowAdd(false)}
                    onConfirm={(name) => {
                        if(locked) return;
                        createNote(name,pendingCreateNoteFolderRef.current);
                    }}
                />
            )}
        </div>
    );
};

export default NotesPanel;
