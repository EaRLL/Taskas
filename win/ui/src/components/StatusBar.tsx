import React,{useEffect,useState} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {isLANG_CHANGED,isSETTINGS} from '../ipc/types';
import {useSyncStatus} from '../store/syncStatus';
import {getLanguagePayload,t} from '../i18n';
import './status-bar.css';

function formatAgo(seconds: number): string {
    if(seconds<60) return t('lng_s_ago',{count:seconds});
    if(seconds<3600) return t('lng_min_ago',{count:Math.floor(seconds/60)});
    return t('lng_h_ago',{count:Math.floor(seconds/3600)});
}

function stageText(status: {stage: number; errorText: string; stageCur?: number; stageTotal?: number}): {text: string; isError: boolean} {
    switch(status.stage) {
        case 1: return {text: t('lng_connecting'),isError: false};
        case 2: return {text: t('lng_connected_successfully'),isError: false};
        case 3: return {text: t('lng_syncing_tasks'),isError: false};
        case 4: return {text: t('lng_syncing_tasks'),isError: false};
        case 5: return {text: t('lng_syncing_notes'),isError: false};
        case 6: {
            const cur=status.stageCur??0;
            const tot=status.stageTotal??0;
            if(tot>0&&cur>0) return {text: t('lng_syncing_notes_2',{cur,total:tot}),isError: false};
            return {text: t('lng_syncing_notes'),isError: false};
        }
        case 8: return {text: '⚠ '+(status.errorText||t('lng_sync_error')),isError: true};
        // Неизвестная стадия: лучше показать, что синхронизация идёт,
        // чем пустую строку.
        default: return {text: t('lng_syncing_2'),isError: false};
    }
}

interface Props {
    /** Текущий раздел (и представление задач) для центральной части статусбара. */
    sectionLabel?: string;
}

const StatusBar: React.FC<Props>=({sectionLabel}) => {
    const {status}=useSyncStatus();
    const [now,setNow]=useState(Date.now());
    const [syncTime,setSyncTime]=useState<number|null>(null);
    const [languageCode,setLanguageCode]=useState(() => getLanguagePayload().code);
    const [themeName,setThemeName]=useState('');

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

    // 3. Язык и тема — для левой части статусбара. Значения приходят
    // из SETTINGS; язык может прийти отдельным LANG_CHANGED.
    useEffect(() => {
        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                const language=msg.payload.language;
                if(language&&typeof language.code==='string'&&language.code) {
                    setLanguageCode(language.code);
                }
                const themes=msg.payload.themes;
                if(themes&&typeof themes.current==='string') {
                    setThemeName(themes.current);
                }
            } else if(isLANG_CHANGED(msg)) {
                if(msg.payload.code) setLanguageCode(msg.payload.code);
            }
        });
        const current=getLanguagePayload();
        if(current.code) setLanguageCode(current.code);
        sendMessage('GET_SETTINGS');
        return off;
    },[]);

    let text='';
    let isError=false;

    if(status) {
        // C++ (t40) присылает причину в errorText и число неподтверждённых
        // изменений в unsentCount. Пока есть одно из них — «Синхронизировано»
        // показывать нельзя: данные на сервере не совпадают с локальными.
        const errorText=(status.errorText??'').trim();
        const unsentCount=typeof status.unsentCount==='number'&&Number.isFinite(status.unsentCount)
            ? Math.max(0,Math.trunc(status.unsentCount))
            : 0;
        const unsentText=unsentCount>0? t('lng_unconfirmed_changes',{count:unsentCount}):'';
        const syncWarning=errorText||unsentText;

        if(status.stage===8) {
            text=syncWarning? `⚠ ${syncWarning}`:`⚠ ${t('lng_sync_error')}`;
            isError=true;
        } else if((status.stage===7||status.stage===0)&&syncWarning) {
            // stage Done, но остались неподтверждённые изменения/предупреждение:
            // вместо «Синхронизировано» показываем причину.
            text=`⚠ ${syncWarning}`;
            isError=true;
        } else if(status.offline&&(status.stage===7||status.stage===0)) {
            text=t('lng_offline_data_stored_local_database');
        } else if(status.stage===7||status.stage===0) {
            if(status.haveLastSync&&status.lastSyncHms) {
                // Отсчёт — от реального времени последней синхронизации
                // (lastSyncMs), а не от момента, когда UI увидел stage Done:
                // после перезапуска приложения показывалось «0 сек назад».
                const anchor=typeof status.lastSyncMs==='number'&&Number.isFinite(status.lastSyncMs)
                    ? status.lastSyncMs
                    : (syncTime??null);
                if(anchor===null) {
                    text=t('lng_synced_at',{time:status.lastSyncHms});
                } else {
                    const elapsedSec=Math.max(0,Math.floor((now-anchor)/1000));
                    text=t('lng_synced_at_2',{
                        time:status.lastSyncHms,
                        ago:formatAgo(elapsedSec),
                    });
                }
            }
        } else {
            const s=stageText(status);
            text=s.text;
            isError=s.isError;
        }
    }

    return (
        <div
            className={`status-bar${isError? ' error':''}`}
            role="status"
            aria-live="polite"
            title={text||undefined}
        >
            <div className="status-shell-meta">
                <span
                    className="status-lang"
                    title={`${t('lng_language')}${languageCode.toLocaleUpperCase()}`}
                >
                    {languageCode.toLocaleUpperCase()}
                </span>
                {themeName&&(
                    <span className="status-theme" title={`${t('lng_theme')}${themeName}`}>
                        {themeName}
                    </span>
                )}
            </div>

            <div className="status-section">{sectionLabel}</div>

            <div className="status-sync">
                {text&&<span className="status-sync-dot" aria-hidden="true" />}
                <span className="status-sync-text">{text}</span>
            </div>
        </div>
    );
};

export default StatusBar;
