import React,{createContext,useContext,useEffect,useState} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {SyncStatusPayload,isSYNC_STATUS} from '../ipc/types';

interface SyncStatusContextValue {
    status: SyncStatusPayload|null;
}

const SyncStatusContext=createContext<SyncStatusContextValue>({status: null});

export const SyncStatusProvider: React.FC<{children: React.ReactNode}>=({children}) => {
    const [status,setStatus]=useState<SyncStatusPayload|null>(null);

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isSYNC_STATUS(msg)) setStatus(msg.payload);
        });
        sendMessage('GET_SYNC_STATUS');
        return off;
    },[]);

    return React.createElement(SyncStatusContext.Provider,{value: {status}},children);
};

export function useSyncStatus(): SyncStatusContextValue {
    return useContext(SyncStatusContext);
}