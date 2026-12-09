// share.ts — store для вкладки «Обмен»: выбор файла, upload, download.
import React,{
    createContext,
    useCallback,
    useContext,
    useEffect,
    useMemo,
    useReducer,
} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {
    PickedFilePayload,
    ProgressPayload,
    UploadDonePayload,
    DownloadDonePayload,
    isPICKED_FILE,
    isUPLOAD_PROGRESS,
    isUPLOAD_DONE,
    isDOWNLOAD_PROGRESS,
    isDOWNLOAD_DONE,
} from '../ipc/types';

export type FilePhase='idle'|'picking'|'uploading'|'downloading'|'done'|'error';

interface ShareState {
    phase: FilePhase;
    picked: PickedFilePayload|null;
    progress: ProgressPayload|null;
    uploadResult: UploadDonePayload|null;
    downloadResult: DownloadDonePayload|null;
    error: string|null;
    cancelling: boolean;
    /** Операция завершилась по кнопке «Отменить» (это не ошибка). */
    cancelled: boolean;
    /** Пользователь уже закрыл окно с QR текущей загрузки. */
    uploadModalDismissed: boolean;
}

type Action=
    |{type: 'reset'}
    |{type: 'begin_pick'}
    |{type: 'begin_download'}
    |{type: 'set_phase'; phase: FilePhase}
    |{type: 'set_picked'; picked: PickedFilePayload|null}
    |{type: 'set_progress'; progress: ProgressPayload|null}
    |{type: 'set_upload'; payload: UploadDonePayload}
    |{type: 'set_download'; payload: DownloadDonePayload}
    |{type: 'set_error'; message: string|null}
    |{type: 'dismiss_upload_modal'}
    |{type: 'set_cancelling'; value: boolean};

function reducer(state: ShareState,action: Action): ShareState {
    switch(action.type) {
        case 'reset':
            return {
                phase: 'idle',
                picked: state.picked,
                progress: null,
                uploadResult: null,
                downloadResult: null,
                error: null,
                cancelling: false,
                cancelled: false,
                uploadModalDismissed: false,
            };
        case 'begin_pick':
            // Открытие диалога выбора НЕ стирает уже показанный код/QR:
            // если пользователь отменит выбор, результат останется.
            return {...state,phase: 'picking',cancelled: false};
        case 'begin_download':
            // Новая попытка скачивания не должна стирать код/QR прошлой
            // загрузки (сбрасываем только результат скачивания).
            return {
                ...state,
                phase: 'downloading',
                progress: null,
                downloadResult: null,
                error: null,
                cancelling: false,
                cancelled: false,
            };
        case 'set_phase':
            return {...state,phase: action.phase,cancelled: false};
        case 'set_picked':
            // Поздний PICKED_FILE после сброса/смены фазы игнорируем.
            if(state.phase!=='picking') return state;
            return {...state,picked: action.picked,error: null,cancelled: false};
        case 'set_progress':
            // Прогресс от завершённой/сброшенной операции не показываем.
            if(state.phase!=='uploading'&&state.phase!=='downloading') return state;
            return {...state,progress: action.progress};
        case 'set_upload':
            // Поздний UPLOAD_DONE после «Сбросить»/новой операции не должен
            // перетирать текущий результат или ошибку.
            if(state.phase!=='uploading') return state;
            // Пользователь нажал «Отменить» — C++ вернёт ok:false, но это
            // не ошибка: показываем нейтральное «Отменено».
            if(state.cancelling&&!action.payload.ok) {
                return {
                    ...state,
                    phase: 'idle',
                    uploadResult: null,
                    progress: null,
                    error: null,
                    cancelling: false,
                    cancelled: true,
                };
            }
            return {
                ...state,
                phase: action.payload.ok? 'done':'error',
                uploadResult: action.payload,
                progress: null,
                error: action.payload.ok? null:action.payload.error,
                cancelling: false,
                cancelled: false,
                // Новый успешный результат снова показывает окно с QR.
                uploadModalDismissed: false,
            };
        case 'set_download':
            if(state.phase!=='downloading') return state;
            if(state.cancelling&&!action.payload.ok) {
                return {
                    ...state,
                    phase: 'idle',
                    downloadResult: null,
                    progress: null,
                    error: null,
                    cancelling: false,
                    cancelled: true,
                };
            }
            return {
                ...state,
                phase: action.payload.ok? 'done':'error',
                downloadResult: action.payload,
                progress: null,
                error: action.payload.ok? null:action.payload.error,
                cancelling: false,
                cancelled: false,
            };
        case 'set_error':
            return {...state,error: action.message,phase: 'error'};
        case 'dismiss_upload_modal':
            return {...state,uploadModalDismissed: true};
        case 'set_cancelling':
            return {...state,cancelling: action.value};
        default:
            return state;
    }
}

interface ShareContextValue extends ShareState {
    pickFile: () => void;
    upload: () => void;
    download: (opId: string) => void;
    cancel: () => void;
    reset: () => void;
    dismissUploadModal: () => void;
}

const ShareContext=createContext<ShareContextValue|null>(null);

export const ShareProvider: React.FC<{children: React.ReactNode}>=({
    children,
}) => {
    const [state,dispatch]=useReducer(reducer,{
        phase: 'idle',
        picked: null,
        progress: null,
        uploadResult: null,
        downloadResult: null,
        error: null,
        cancelling: false,
        cancelled: false,
        uploadModalDismissed: false,
    });

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isPICKED_FILE(msg)) {
                if(msg.payload.ok) {
                    dispatch({type: 'set_picked',picked: msg.payload});
                    dispatch({type: 'set_phase',phase: 'idle'});
                } else {
                    dispatch({type: 'set_phase',phase: 'idle'});
                }
            } else if(isUPLOAD_PROGRESS(msg)) {
                dispatch({type: 'set_progress',progress: msg.payload});
            } else if(isUPLOAD_DONE(msg)) {
                dispatch({type: 'set_upload',payload: msg.payload});
            } else if(isDOWNLOAD_PROGRESS(msg)) {
                dispatch({type: 'set_progress',progress: msg.payload});
            } else if(isDOWNLOAD_DONE(msg)) {
                dispatch({type: 'set_download',payload: msg.payload});
            }
        });
        return off;
    },[]);

    const pickFile=useCallback(() => {
        // Не reset: отмена диалога не должна стирать показанный код/QR.
        dispatch({type: 'begin_pick'});
        sendMessage('PICK_FILE');
    },[]);

    const upload=useCallback(() => {
        if(!state.picked||!state.picked.ok) return;
        // Новая загрузка — единственное место, где старый код/QR сбрасывается.
        dispatch({type: 'reset'});
        dispatch({type: 'set_phase',phase: 'uploading'});
        sendMessage('UPLOAD_FILE',{
            path: state.picked.path,
            originalName: state.picked.name,
        });
    },[state.picked]);

    const download=useCallback((opId: string) => {
        if(!opId) return;
        // Сохраняем код/QR прошлой загрузки: скачивание — отдельная операция.
        dispatch({type: 'begin_download'});
        sendMessage('DOWNLOAD_FILE',{opId});
    },[]);

    const cancel=useCallback(() => {
        if(state.phase==='uploading') {
            dispatch({type: 'set_cancelling',value: true});
            sendMessage('CANCEL_UPLOAD');
        } else if(state.phase==='downloading') {
            dispatch({type: 'set_cancelling',value: true});
            sendMessage('CANCEL_DOWNLOAD');
        }
    },[state.phase]);

    const reset=useCallback(() => dispatch({type: 'reset'}),[]);
    const dismissUploadModal=useCallback(
        () => dispatch({type: 'dismiss_upload_modal'}),[]);

    const value=useMemo<ShareContextValue>(
        () => ({
            ...state,
            pickFile,
            upload,
            download,
            cancel,
            reset,
            dismissUploadModal,
        }),
        [state,pickFile,upload,download,cancel,reset,dismissUploadModal]
    );

    return React.createElement(ShareContext.Provider,{value},children);
};

export function useShare(): ShareContextValue {
    const v=useContext(ShareContext);
    if(!v) {
        throw new Error('useShare must be used inside <ShareProvider>');
    }
    return v;
}