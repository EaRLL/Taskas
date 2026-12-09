// dataLoad.ts — состояние SAFE-01 (t40): локальные JSON повреждены.
//
// C++ присылает:
//   * DATA_LOAD_ERROR {tasks?:{failed,message,backupPath}, notes?:{...}}
//     после готовности WebView (в ответ на GET_TASKS/GET_SETTINGS);
//   * те же флаги в SETTINGS/SYNC_STATUS (dataLoadError/tasksMessage/
//     tasksBackupPath/... + dataLoadErrorText) — чтобы состояние было
//     постоянным и переживало переоткрытие вкладок.
//
// UI обязан: показать постоянный баннер, заблокировать запись и не показывать
// ложное «Синхронизировано». Старые сборки C++ этих полей не присылают —
// тогда поведение остаётся прежним (никаких баннеров/блокировок).
import React,{
    createContext,
    useContext,
    useEffect,
    useMemo,
    useState,
} from 'react';
import {onMessage} from '../ipc';
import {
    DataLoadErrorFlags,
    DataLoadErrorPayload,
    isDATA_LOAD_ERROR,
    isSETTINGS,
    isSYNC_STATUS,
} from '../ipc/types';

export interface DataLoadSectionError {
    message: string;
    backupPath?: string;
}

export interface DataLoadState {
    tasks: DataLoadSectionError|null;
    notes: DataLoadSectionError|null;
}

interface DataLoadContextValue extends DataLoadState {
    /** Хотя бы одна секция не загружена — запись заблокирована. */
    blocked: boolean;
    /** Текст для статус-бара вместо «Синхронизировано» (фиксированный). */
    syncText: string;
    /** Есть ли ошибка по задачам / заметкам (удобные флаги). */
    tasksBlocked: boolean;
    notesBlocked: boolean;
}

const DEFAULT_SYNC_TEXT='Синхронизация недоступна: данные не загружены';

const DEFAULT_STATE: DataLoadState={tasks: null,notes: null};

function sectionError(
    label: 'задач'|'заметок',
    message?: string,
    backupPath?: string
): DataLoadSectionError {
    const text=(message&&message.trim()!=='')
        ? message.trim()
        : `Данные не загружены: файл ${label} повреждён. Запись заблокирована.`;
    return {message: text,backupPath: backupPath&&backupPath.trim()!==''? backupPath:undefined};
}

// Применяем флаги из SETTINGS/SYNC_STATUS. Поля необязательны: если флага
// нет — состояние по этой секции не трогаем (старый C++/неполный payload).
function applyFlags(
    prev: DataLoadState,
    flags: DataLoadErrorFlags|undefined,
    fallbackText?: string
): DataLoadState {
    if(!flags) return prev;
    let {tasks,notes}=prev;
    if(flags.tasks===false) {
        tasks=null;
    } else if(flags.tasks===true&&!tasks) {
        tasks=sectionError('задач',flags.tasksMessage??fallbackText,flags.tasksBackupPath);
    } else if(flags.tasks===true&&tasks&&flags.tasksMessage) {
        tasks=sectionError('задач',flags.tasksMessage,flags.tasksBackupPath??tasks.backupPath);
    }
    if(flags.notes===false) {
        notes=null;
    } else if(flags.notes===true&&!notes) {
        notes=sectionError('заметок',flags.notesMessage??fallbackText,flags.notesBackupPath);
    } else if(flags.notes===true&&notes&&flags.notesMessage) {
        notes=sectionError('заметок',flags.notesMessage,flags.notesBackupPath??notes.backupPath);
    }
    return {tasks,notes};
}

function applyPayload(prev: DataLoadState,payload: DataLoadErrorPayload): DataLoadState {
    let {tasks,notes}=prev;
    if(payload.tasks) {
        tasks=payload.tasks.failed===false
            ? null
            : sectionError('задач',payload.tasks.message,payload.tasks.backupPath);
    }
    if(payload.notes) {
        notes=payload.notes.failed===false
            ? null
            : sectionError('заметок',payload.notes.message,payload.notes.backupPath);
    }
    return {tasks,notes};
}

const DataLoadContext=createContext<DataLoadContextValue>({
    ...DEFAULT_STATE,
    blocked: false,
    syncText: DEFAULT_SYNC_TEXT,
    tasksBlocked: false,
    notesBlocked: false,
});

export const DataLoadProvider: React.FC<{children: React.ReactNode}>=({
    children,
}) => {
    const [state,setState]=useState<DataLoadState>(DEFAULT_STATE);

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isDATA_LOAD_ERROR(msg)) {
                setState((prev) => applyPayload(prev,msg.payload));
                return;
            }
            if(isSETTINGS(msg)) {
                setState((prev) => applyFlags(prev,msg.payload.dataLoadError,msg.payload.dataLoadErrorText));
                return;
            }
            if(isSYNC_STATUS(msg)) {
                setState((prev) => applyFlags(prev,msg.payload.dataLoadError,msg.payload.dataLoadErrorText));
            }
        });
        return off;
    },[]);

    const value=useMemo<DataLoadContextValue>(() => {
        const tasksBlocked=!!state.tasks;
        const notesBlocked=!!state.notes;
        return {
            ...state,
            blocked: tasksBlocked||notesBlocked,
            tasksBlocked,
            notesBlocked,
            syncText: DEFAULT_SYNC_TEXT,
        };
    },[state]);

    return React.createElement(DataLoadContext.Provider,{value},children);
};

export function useDataLoad(): DataLoadContextValue {
    return useContext(DataLoadContext);
}
