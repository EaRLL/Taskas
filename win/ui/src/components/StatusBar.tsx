import React,{useEffect,useState} from 'react';
import {useSyncStatus} from '../store/syncStatus';
import {useDataLoad} from '../store/dataLoad';
import './status-bar.css';

function formatAgo(seconds: number): string {
    if(seconds<60) return `${seconds} сек назад`;
    if(seconds<3600) return `${Math.floor(seconds/60)} мин назад`;
    return `${Math.floor(seconds/3600)} ч назад`;
}

function stageText(status: {stage: number; errorText: string; stageCur?: number; stageTotal?: number}): {text: string; isError: boolean} {
    switch(status.stage) {
        case 1: return {text: 'Подключение ...',isError: false};
        case 2: return {text: 'Успешное подключение',isError: false};
        case 3: return {text: 'Синхронизация задач ...',isError: false};
        case 4: return {text: 'Синхронизация задач ...',isError: false};
        case 5: return {text: 'Синхронизация заметок ...',isError: false};
        case 6: {
            const cur=status.stageCur??0;
            const tot=status.stageTotal??0;
            if(tot>0&&cur>0) return {text: `Синхронизация заметок ${cur}/${tot}`,isError: false};
            return {text: 'Синхронизация заметок ...',isError: false};
        }
        case 8: return {text: '⚠ '+(status.errorText||'Ошибка синхронизации'),isError: true};
        // Неизвестная стадия: лучше показать, что синхронизация идёт,
        // чем пустую строку.
        default: return {text: 'Синхронизация ...',isError: false};
    }
}

const StatusBar: React.FC=() => {
    const {status}=useSyncStatus();
    // SAFE-01 (t40): «Синхронизировано» нельзя показывать, если локальные
    // данные не загружены — синхронизация заблокирована в C++.
    const {blocked: dataBlocked,syncText}=useDataLoad();
    const [now,setNow]=useState(Date.now());
    const [syncTime,setSyncTime]=useState<number|null>(null);

    // 1. Тикаем каждую секунду
    useEffect(() => {
        const id=window.setInterval(() => setNow(Date.now()),1000);
        return () => window.clearInterval(id);
    },[]);

    // 2. Ловим МОМЕНТ, когда статус стал "Done"
    useEffect(() => {
        if(!status) return;

        // Если сейчас активная синхронизация — сбрасываем таймер (чтобы при новом "Done" заново засечь)
        if(status.stage!==7&&status.stage!==0) {
            setSyncTime(null);
            return;
        }

        // Если статус "Done", но мы ещё не засекли время — засекаем СЕЙЧАС
        if(syncTime===null) {
            setSyncTime(Date.now());
        }
    },[status?.stage,syncTime]);

    if(!status&&!dataBlocked) return <div className="status-bar" role="status" aria-live="polite"/>;

    let text='';
    let isError=false;

    if(dataBlocked) {
        text=syncText||'Синхронизация недоступна: данные не загружены';
        isError=true;
    } else if(status?.offline&&(status.stage===7||status.stage===0)) {
        text='Оффлайн — данные хранятся в локальной базе';
    } else if(status&&(status.stage===7||status.stage===0)) {
        if(status.haveLastSync&&status.lastSyncHms) {
            // Отсчёт — от реального времени последней синхронизации
            // (lastSyncMs), а не от момента, когда UI увидел stage Done:
            // после перезапуска приложения показывалось «0 сек назад».
            const anchor=typeof status.lastSyncMs==='number'&&Number.isFinite(status.lastSyncMs)
                ? status.lastSyncMs
                : (syncTime??null);
            if(anchor===null) {
                text=`Синхронизировано в ${status.lastSyncHms}`;
            } else {
                const elapsedSec=Math.max(0,Math.floor((now-anchor)/1000));
                text=`Синхронизировано в ${status.lastSyncHms} (${formatAgo(elapsedSec)})`;
            }
        }
    } else if(status) {
        const s=stageText(status);
        text=s.text;
        isError=s.isError;
    }

    return (
        <div
            className={`status-bar${isError? ' error':''}`}
            role="status"
            aria-live="polite"
        >
            {text}
        </div>
    );
};

export default StatusBar;
