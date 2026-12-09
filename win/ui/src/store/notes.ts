// notes.ts — store для заметок и папок (список метаданных).
// Текст заметки не держим в памяти: загружаем по требованию через
// GET_NOTE_TEXT. Это соответствует NotesStore в C++.
import React,{
    createContext,
    useCallback,
    useContext,
    useEffect,
    useMemo,
    useReducer,
} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {Note,NoteFolder,isNOTES,isNOTES_UPDATED,isERROR} from '../ipc/types';

// SAFE-01 (t46): причина блокировки локального хранилища заметок.
export interface NotesLoadError {
    message: string;
    backupPath?: string;
}

interface NotesState {
    notes: Note[];
    folders: NoteFolder[];
    loading: boolean;
    error: string|null;
    /** Данные заметок не загружены (повреждён notes_local.json). */
    loadError: NotesLoadError|null;
}

type Action=
    |{type: 'set_loading'; value: boolean}
    |{type: 'set_notes'; notes: Note[]; folders: NoteFolder[]; loadError: NotesLoadError|null}
    |{type: 'set_error'; message: string|null};

function reducer(state: NotesState,action: Action): NotesState {
    switch(action.type) {
        case 'set_loading':
            return {...state,loading: action.value};
        case 'set_notes':
            return {
                ...state,
                notes: action.notes,
                folders: action.folders,
                loadError: action.loadError,
                loading: false,
                error: action.loadError? action.loadError.message:null,
            };
        case 'set_error':
            return {...state,error: action.message,loading: false};
        default:
            return state;
    }
}

// Guard'ы проверяют только массив: id/title/modified после синхронизации с
// С сервера Taskas могут прийти не строки — нормализуем, иначе рендер падает.
function normalizeNotes(raw: unknown): Note[] {
    if(!Array.isArray(raw)) return [];
    const out: Note[]=[];
    for(const item of raw) {
        if(!item||typeof item!=='object') continue;
        const n=item as Record<string,unknown>;
        const id=typeof n.id==='string'? n.id:'';
        if(!id) continue;
        out.push({
            id,
            title: typeof n.title==='string'? n.title:(n.title==null? id:String(n.title)),
            folderId: typeof n.folderId==='string'? n.folderId:'',
            modified: typeof n.modified==='string'? n.modified:(n.modified==null? '':String(n.modified)),
        });
    }
    return out;
}

function normalizeFolders(raw: unknown): NoteFolder[] {
    if(!Array.isArray(raw)) return [];
    const out: NoteFolder[]=[];
    const seen=new Set<string>();
    for(const item of raw) {
        if(!item||typeof item!=='object') continue;
        const f=item as Record<string,unknown>;
        const id=typeof f.id==='string'? f.id:'';
        if(!id||seen.has(id)) continue;
        seen.add(id);
        const parentId=typeof f.parentId==='string'? f.parentId:'';
        out.push({
            id,
            parentId: parentId===id? '':parentId,
            name: typeof f.name==='string'? f.name:id,
            color: typeof f.color==='string'? f.color:'4F8C75',
            modified: typeof f.modified==='string'? f.modified:'',
        });
    }
    return out;
}

// Ошибки, которые относятся к заметкам/папкам.
const NOTES_ERROR_OPS=[
    'notes','create_note','note_save','note_delete','note_window',
    'note_move','folder_create','folder_rename','folder_move','folder_delete',
];

export type FolderDeleteMode='delete_notes'|'move_up';

interface NotesContextValue {
    notes: Note[];
    folders: NoteFolder[];
    loading: boolean;
    error: string|null;
    /** SAFE-01: локальные данные заметок не загружены. */
    loadError: NotesLoadError|null;
    createNote: (title: string,folderId?: string) => void;
    saveNoteText: (id: string,title: string,text: string) => void;
    deleteNote: (id: string) => void;
    moveNote: (id: string,folderId: string) => void;
    createFolder: (name: string,color: string,parentId: string) => void;
    renameFolder: (id: string,name: string,color: string) => void;
    moveFolder: (id: string,parentId: string) => void;
    deleteFolder: (id: string,mode: FolderDeleteMode) => void;
    reload: () => void;
}

const NotesContext=createContext<NotesContextValue|null>(null);

export const NotesProvider: React.FC<{children: React.ReactNode}>=({
    children,
}) => {
    const [state,dispatch]=useReducer(reducer,{
        notes: [],
        folders: [],
        loading: true,
        error: null,
        loadError: null,
    });

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isNOTES(msg)||isNOTES_UPDATED(msg)) {
                const p=msg.payload;
                const blocked=p.dataLoadError===true||
                    (typeof p.error==='string'&&p.error.trim()!=='');
                const loadError: NotesLoadError|null=blocked
                    ? {
                        message: (p.error&&p.error.trim()!=='')
                            ? p.error.trim()
                            : 'Данные заметок не загружены: файл повреждён, запись заблокирована.',
                        backupPath: p.backupPath,
                    }
                    : null;
                dispatch({
                    type: 'set_notes',
                    notes: normalizeNotes(p.notes),
                    folders: normalizeFolders(p.folders),
                    loadError,
                });
            } else if(isERROR(msg)) {
                if(msg.payload.op&&NOTES_ERROR_OPS.indexOf(msg.payload.op)>=0) {
                    dispatch({type: 'set_error',message: msg.payload.message});
                }
            }
        });
        sendMessage('GET_NOTES');
        return off;
    },[]);

    const reload=useCallback(() => {
        dispatch({type: 'set_loading',value: true});
        sendMessage('GET_NOTES');
    },[]);

    const createNote=useCallback((title: string,folderId?: string) => {
        sendMessage('CREATE_NOTE',{title,folderId: folderId??''});
    },[]);

    const saveNoteText=useCallback(
        (id: string,title: string,text: string) => {
            sendMessage('SAVE_NOTE_TEXT',{id,title,text});
        },
        []
    );

    const deleteNote=useCallback((id: string) => {
        sendMessage('DELETE_NOTE',{id});
    },[]);

    const moveNote=useCallback((id: string,folderId: string) => {
        sendMessage('MOVE_NOTE',{id,folderId});
    },[]);

    const createFolder=useCallback((name: string,color: string,parentId: string) => {
        sendMessage('CREATE_FOLDER',{name,color,parentId});
    },[]);

    const renameFolder=useCallback((id: string,name: string,color: string) => {
        sendMessage('RENAME_FOLDER',{id,name,color});
    },[]);

    const moveFolder=useCallback((id: string,parentId: string) => {
        sendMessage('MOVE_FOLDER',{id,parentId});
    },[]);

    const deleteFolder=useCallback((id: string,mode: FolderDeleteMode) => {
        sendMessage('DELETE_FOLDER',{id,mode});
    },[]);

    const value=useMemo<NotesContextValue>(
        () => ({
            notes: state.notes,
            folders: state.folders,
            loading: state.loading,
            error: state.error,
            loadError: state.loadError,
            createNote,
            saveNoteText,
            deleteNote,
            moveNote,
            createFolder,
            renameFolder,
            moveFolder,
            deleteFolder,
            reload,
        }),
        [state.notes,state.folders,state.loading,state.error,state.loadError,
         createNote,saveNoteText,deleteNote,moveNote,createFolder,renameFolder,
         moveFolder,deleteFolder,reload]
    );

    return React.createElement(NotesContext.Provider,{value},children);
};

export function useNotes(): NotesContextValue {
    const v=useContext(NotesContext);
    if(!v) {
        throw new Error('useNotes must be used inside <NotesProvider>');
    }
    return v;
}
