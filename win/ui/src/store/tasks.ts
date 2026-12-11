// tasks.ts — store на React Context + useReducer.
import React,{
    createContext,
    useCallback,
    useContext,
    useEffect,
    useMemo,
    useReducer,
    useRef,
} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {Task,isTASKS,isTASKS_UPDATED,isERROR,isSETTINGS} from '../ipc/types';

interface TasksState {
    tasks: Task[];
    loading: boolean;
    error: string|null;
    searchQuery: string;
    hideCompleted: boolean;
    quickSearch: string;
}

type Action=
    |{type: 'set_loading'; value: boolean}
    |{type: 'set_tasks'; tasks: Task[]}
    |{type: 'set_error'; message: string|null}
    |{type: 'set_search'; query: string}
    |{type: 'set_hide_completed'; value: boolean}
    |{type: 'set_quick_search'; value: string}
    |{type: 'set_task_text'; id: string; text: string}
    |{type: 'toggle_state_optimistic'; id: string};

function reducer(state: TasksState,action: Action): TasksState {
    switch(action.type) {
        case 'set_loading':
            return {...state,loading: action.value};
        case 'set_tasks':
            return {...state,tasks: action.tasks,loading: false,error: null};
        case 'set_error':
            return {...state,error: action.message,loading: false};
        case 'set_search':
            return {...state,searchQuery: action.query};
        case 'set_hide_completed':
            return {...state,hideCompleted: action.value};
        case 'set_quick_search':
            return {...state,quickSearch: action.value};
        case 'set_task_text': {
            const tasks=state.tasks.map((t) => t.id===action.id
                ? {...t,text: action.text}
                : t);
            return {...state,tasks};
        }
        case 'toggle_state_optimistic': {
            const tasks=state.tasks.map((t) => {
                if(t.id!==action.id) return t;
                if(t.state===2) {
                    return {...t,state: (t.wasRed? 0:1) as Task['state']};
                }
                return {
                    ...t,
                    state: 2 as Task['state'],
                    wasRed: t.state===0,
                };
            });
            return {...state,tasks};
        }
        default:
            return state;
    }
}

// ---- Нормализация задач из IPC ----
// Guard'ы isTASKS проверяют только Array.isArray(tasks): после синхронизации
// с сервера Taskas в text/extra* теоретически может прийти не-строка, а данные
// из локального хранилища вообще не валидируются. Без нормализации
// такой объект роняет рендер всего дерева (нет ErrorBoundary — пустое окно).
function asString(v: unknown): string {
    return typeof v==='string'? v:(v===null||v===undefined? '':String(v));
}

function asFiniteInt(v: unknown,def: number,min: number,max: number): number {
    const n=typeof v==='number'? v:Number(v);
    if(!Number.isFinite(n)) return def;
    return Math.min(max,Math.max(min,Math.trunc(n)));
}

export function normalizeTask(raw: unknown): Task|null {
    if(!raw||typeof raw!=='object') return null;
    const r=raw as Record<string,unknown>;
    const id=asString(r.id);
    if(!id) return null;
    const rawState=asFiniteInt(r.state,1,0,2);
    const state=(rawState===2? 2:(rawState===0? 0:1)) as Task['state'];
    const task: Task={
        id,
        text: asString(r.text),
        state,
        wasRed: r.wasRed===true,
        hasDue: r.hasDue===true,
        priority: asFiniteInt(r.priority,-1,-1,4) as Task['priority'],
        extra1: asString(r.extra1),
        extra2: asString(r.extra2),
        extra3: asString(r.extra3),
        extra4: asString(r.extra4),
        extra5: asString(r.extra5),
    };
    if(task.hasDue) {
        task.due_year=asFiniteInt(r.due_year,0,0,9999);
        task.due_month=asFiniteInt(r.due_month,0,0,12);
        task.due_day=asFiniteInt(r.due_day,0,0,31);
    }
    return task;
}

export function normalizeTasks(raw: unknown): Task[] {
    if(!Array.isArray(raw)) return [];
    const out: Task[]=[];
    for(const item of raw) {
        const t=normalizeTask(item);
        if(t) out.push(t);
    }
    return out;
}

// ---- Неподтверждённые локальные правки ----
// Оптимистичные toggle/text/delete отправляются в C++ без ответа, поэтому
// поздний TASKS/TASKS_UPDATED (снимок до SAVE_TASK или фоновая синхронизация)
// не должен затирать то, что пользователь уже видит на экране.
type Pending=
    |{kind: 'toggle'; nextState: number; nextWasRed: boolean; at: number}
    |{kind: 'text'; text: string; at: number}
    |{kind: 'delete'; at: number};

const PENDING_TTL_MS=15000;

function mergeServerTasks(
    incoming: Task[],
    local: Task[],
    pending: Map<string,Pending>
): Task[] {
    const now=Date.now();
    for(const [id,p] of pending) {
        if(now-p.at>PENDING_TTL_MS) pending.delete(id);
    }
    if(pending.size===0) return incoming;

    const localById=new Map(local.map((t) => [t.id,t]));
    const out: Task[]=[];
    const incomingIds=new Set<string>();
    for(const t of incoming) {
        incomingIds.add(t.id);
        const p=pending.get(t.id);
        if(!p) {
            out.push(t);
            continue;
        }
        if(p.kind==='delete') {
            // Удаление ещё не подтверждено — задачу не показываем.
            continue;
        }
        if(p.kind==='toggle'&&t.state===p.nextState&&t.wasRed===p.nextWasRed) {
            pending.delete(t.id);   // сервер подтвердил
            out.push(t);
            continue;
        }
        if(p.kind==='text'&&t.text===p.text) {
            pending.delete(t.id);   // сервер подтвердил
            out.push(t);
            continue;
        }
        // Сервер прислал устаревший снимок — оставляем локальное состояние.
        const lt=localById.get(t.id);
        if(!lt) {
            out.push(t);
            continue;
        }
        out.push(p.kind==='toggle'
            ? {...t,state: lt.state,wasRed: lt.wasRed}
            : {...t,text: lt.text});
    }
    // Удаления, которых в снимке нет, подтверждены.
    for(const [id,p] of pending) {
        if(p.kind==='delete'&&!incomingIds.has(id)) pending.delete(id);
    }
    return out;
}

interface TasksContextValue {
    tasks: Task[];
    loading: boolean;
    error: string|null;
    searchQuery: string;
    hideCompleted: boolean;
    quickSearch: string;
    toggleTask: (id: string) => void;
    deleteTask: (id: string) => void;
    saveTask: (t: Task) => void;
    // Правка текста задачи с оптимистичным обновлением (инлайн-чекбоксы).
    updateTaskText: (id: string, text: string) => void;
    setSearchQuery: (q: string) => void;
    // Перечитать список с диска (кнопка «Повторить», откат после ошибки).
    refresh: () => void;
}

const TasksContext=createContext<TasksContextValue|null>(null);

export const TasksProvider: React.FC<{children: React.ReactNode}>=({
    children,
}) => {
    const [state,dispatch]=useReducer(reducer,{
        tasks: [],
        loading: true,
        error: null,
        searchQuery: '',
        hideCompleted: false,
        quickSearch: '',
    });

    const stateRef=useRef(state);
    useEffect(() => {
        stateRef.current=state;
    },[state]);

    const pendingRef=useRef<Map<string,Pending>>(new Map());

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isTASKS(msg)||isTASKS_UPDATED(msg)) {
                const incoming=normalizeTasks(msg.payload.tasks);
                const merged=mergeServerTasks(
                    incoming,
                    stateRef.current.tasks,
                    pendingRef.current
                );
                dispatch({type: 'set_tasks',tasks: merged});
            } else if(isERROR(msg)) {
                // Ошибки с op относятся к другим подсистемам (заметки и т.п.).
                if(!msg.payload.op) {
                    // SAVE_TASK/DELETE_TASK не несут op: сбрасываем оптимистичные
                    // правки и перечитываем список, иначе UI показывает
                    // «сохранённое», которого нет на диске.
                    pendingRef.current.clear();
                    dispatch({type: 'set_error',message: msg.payload.message});
                    sendMessage('GET_TASKS');
                }
            } else if(isSETTINGS(msg)) {
                dispatch({
                    type: 'set_hide_completed',
                    value: msg.payload.system.hideCompleted,
                });
                const qs=msg.payload.tasks?.quickSearch;
                dispatch({
                    type: 'set_quick_search',
                    value: typeof qs==='string'? qs:'',
                });
            }
        });

        sendMessage('GET_TASKS');
        sendMessage('GET_SETTINGS');
        return off;
    },[]);

    const refresh=useCallback(() => {
        pendingRef.current.clear();
        dispatch({type: 'set_loading',value: true});
        sendMessage('GET_TASKS');
    },[]);

    const toggleTask=useCallback((id: string) => {
        const t=stateRef.current.tasks.find((x) => x.id===id);
        if(!t) return;

        let next: Task;
        if(t.state===2) {
            next={...t,state: (t.wasRed? 0:1) as Task['state']};
        } else {
            next={...t,state: 2 as Task['state'],wasRed: t.state===0};
        }
        pendingRef.current.set(id,{
            kind: 'toggle',
            nextState: next.state,
            nextWasRed: next.wasRed,
            at: Date.now(),
        });
        dispatch({type: 'toggle_state_optimistic',id});
        sendMessage('SAVE_TASK',{task: next});
    },[]);

    const saveTask=useCallback((t: Task) => {
        sendMessage('SAVE_TASK',{task: t});
    },[]);

    const deleteTask=useCallback((id: string) => {
        const cur=stateRef.current.tasks;
        pendingRef.current.set(id,{kind: 'delete',at: Date.now()});
        dispatch({
            type: 'set_tasks',
            tasks: cur.filter((t) => t.id!==id),
        });
        sendMessage('DELETE_TASK',{id});
    },[]);

    const updateTaskText=useCallback((id: string,text: string) => {
        const t=stateRef.current.tasks.find((x) => x.id===id);
        if(!t||t.text===text) return;
        // Сначала обновляем UI, потом отправляем в C++ — чекбокс в тексте
        // мгновенно переключается, даже если ответ придёт с задержкой.
        pendingRef.current.set(id,{kind: 'text',text,at: Date.now()});
        dispatch({type: 'set_task_text',id,text});
        sendMessage('SAVE_TASK',{task: {...t,text}});
    },[]);

    const setSearchQuery=useCallback((q: string) => {
        dispatch({type: 'set_search',query: q});
    },[]);

    useEffect(() => {
        const w=window as unknown as {
            __taskas_sendTask?: (t: Task) => void;
        };
        w.__taskas_sendTask=saveTask;
        return () => {
            if(w.__taskas_sendTask===saveTask) {
                delete w.__taskas_sendTask;
            }
        };
    },[saveTask]);

    const value=useMemo<TasksContextValue>(
        () => ({
            tasks: state.tasks,
            loading: state.loading,
            error: state.error,
            searchQuery: state.searchQuery,
            hideCompleted: state.hideCompleted,
            quickSearch: state.quickSearch,
            toggleTask,
            deleteTask,
            saveTask,
            updateTaskText,
            setSearchQuery,
            refresh,
        }),
        [
            state.tasks,
            state.loading,
            state.error,
            state.searchQuery,
            state.hideCompleted,
            state.quickSearch,
            toggleTask,
            deleteTask,
            saveTask,
            updateTaskText,
            setSearchQuery,
            refresh,
        ]
    );

    return React.createElement(TasksContext.Provider,{value},children);
};

export function useTasks(): TasksContextValue {
    const v=useContext(TasksContext);
    if(!v) {
        throw new Error('useTasks must be used inside <TasksProvider>');
    }
    return v;
}

export function taskMatchesQuery(task: Task,query: string): boolean {
    // trim: случайный пробел в начале/конце не должен скрывать все задачи.
    const q=query.trim();
    if(!q) return true;
    if(q[0]==='@') {
        const needle=q.slice(1).toLowerCase();
        if(!needle) return true;
        return asString(task.extra1).toLowerCase().includes(needle);
    }
    return asString(task.text).toLowerCase().includes(q.toLowerCase());
}
