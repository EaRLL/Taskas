// canvases.ts — store списка холстов.
//
// Документ целиком приходит в data (JSON-строка), поэтому в памяти держим все
// холсты. Редактирование/автосохранение делает CanvasPanel через saveCanvas;
// после локальной записи C++ и после серверного pull приходит CANVASES_UPDATED.
import React,{
    createContext,
    useCallback,
    useContext,
    useEffect,
    useMemo,
    useReducer,
} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {Canvas,isCANVASES,isCANVASES_UPDATED,isERROR} from '../ipc/types';

interface CanvasesState {
    canvases: Canvas[];
    loading: boolean;
    error: string|null;
}

type Action=
    |{type: 'set_loading'; value: boolean}
    |{type: 'set_canvases'; canvases: Canvas[]}
    |{type: 'set_error'; message: string|null};

function reducer(state: CanvasesState,action: Action): CanvasesState {
    switch(action.type) {
        case 'set_loading':
            return {...state,loading: action.value};
        case 'set_canvases':
            return {...state,canvases: action.canvases,loading: false,error: null};
        case 'set_error':
            return {...state,error: action.message,loading: false};
        default:
            return state;
    }
}

function normalizeCanvases(raw: unknown): Canvas[] {
    if(!Array.isArray(raw)) return [];
    const out: Canvas[]=[];
    const seen=new Set<string>();
    for(const item of raw) {
        if(!item||typeof item!=='object') continue;
        const c=item as Record<string,unknown>;
        const id=typeof c.id==='string'?c.id:'';
        if(!id||seen.has(id)) continue;
        seen.add(id);
        out.push({
            id,
            title: typeof c.title==='string'?c.title:'',
            data: typeof c.data==='string'?c.data:'',
            modified: typeof c.modified==='string'?c.modified:'',
        });
    }
    return out;
}

const CANVAS_ERROR_OPS=['canvas_save','canvas_delete'];

interface CanvasesContextValue {
    canvases: Canvas[];
    loading: boolean;
    error: string|null;
    reload: () => void;
    saveCanvas: (canvas: Canvas) => void;
    deleteCanvas: (id: string) => void;
}

const CanvasesContext=createContext<CanvasesContextValue|null>(null);

export const CanvasesProvider: React.FC<{children: React.ReactNode}>=({children}) => {
    const [state,dispatch]=useReducer(reducer,{
        canvases: [],
        loading: true,
        error: null,
    });

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isCANVASES(msg)||isCANVASES_UPDATED(msg)) {
                dispatch({type: 'set_canvases',canvases: normalizeCanvases(msg.payload.canvases)});
            } else if(isERROR(msg)) {
                if(msg.payload.op&&CANVAS_ERROR_OPS.indexOf(msg.payload.op)>=0) {
                    dispatch({type: 'set_error',message: msg.payload.message});
                }
            }
        });
        sendMessage('GET_CANVASES');
        return off;
    },[]);

    const reload=useCallback(() => {
        dispatch({type: 'set_loading',value: true});
        sendMessage('GET_CANVASES');
    },[]);

    const saveCanvas=useCallback((canvas: Canvas) => {
        sendMessage('SAVE_CANVAS',{canvas});
    },[]);

    const deleteCanvas=useCallback((id: string) => {
        sendMessage('DELETE_CANVAS',{id});
    },[]);

    const value=useMemo<CanvasesContextValue>(
        () => ({...state,reload,saveCanvas,deleteCanvas}),
        [state,reload,saveCanvas,deleteCanvas]
    );

    return React.createElement(CanvasesContext.Provider,{value},children);
};

export function useCanvases(): CanvasesContextValue {
    const v=useContext(CanvasesContext);
    if(!v) throw new Error('useCanvases must be used inside <CanvasesProvider>');
    return v;
}
