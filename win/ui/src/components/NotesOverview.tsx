// NotesOverview.tsx — «Обзор» заметок: последняя, история и частые.
import React,{useEffect,useMemo,useState} from 'react';
import {Note,NoteActivity,NoteActivityPayload,NoteFolder,isNOTE_ACTIVITY} from '../ipc/types';
import {sendMessage,onMessage} from '../ipc';
import {t} from '../i18n';
import {formatDateShort} from '../lib/calendar';

interface Props {
    notes: Note[];
    folders: NoteFolder[];
    disabled?: boolean;
    onOpen: (note: Note) => void;
}

function clampPercent(pos: number,max: number): number {
    if(!Number.isFinite(pos)||!Number.isFinite(max)||max<=0) return 0;
    return Math.min(100,Math.max(0,Math.round(pos/max*100)));
}

function folderPathOf(note: Note,byId: Map<string,NoteFolder>): string {
    const names: string[]=[];
    const seen=new Set<string>();
    let cur=note.folderId;
    while(cur&&byId.has(cur)&&!seen.has(cur)) {
        seen.add(cur);
        const folder=byId.get(cur)!;
        names.push(folder.name);
        cur=folder.parentId;
    }
    return names.length>0? names.reverse().join(' / '):t('lng_no_folder');
}

function timeLabel(openedAt: number): string {
    if(!openedAt) return '';
    const date=new Date(openedAt);
    if(Number.isNaN(date.getTime())) return '';
    const now=new Date();
    const sameDay=(a: Date,b: Date) =>
        a.getFullYear()===b.getFullYear()&&
        a.getMonth()===b.getMonth()&&
        a.getDate()===b.getDate();
    if(sameDay(date,now)) return t('lng_today');
    const yesterday=new Date(now.getFullYear(),now.getMonth(),now.getDate()-1);
    if(sameDay(date,yesterday)) return t('lng_yesterday');
    return formatDateShort(date.getFullYear(),date.getMonth()+1,date.getDate());
}

const ActivityRow: React.FC<{
    note: Note;
    folder: string;
    meta: string;
    rank?: number;
    barPercent?: number;
    disabled?: boolean;
    onOpen: (note: Note) => void;
}>=({note,folder,meta,rank,barPercent,disabled,onOpen}) => {
    return (
        <button
            type="button"
            className="notes-overview-row"
            onClick={() => onOpen(note)}
            disabled={disabled}
            aria-label={`${t('lng_open_note')}: ${note.title}`}
        >
            {rank!==undefined&&<span className="notes-overview-rank">{rank}</span>}
            <span className="notes-overview-row-text">
                <span className="notes-overview-row-title">{note.title}</span>
                <span className="notes-overview-row-folder">{folder}</span>
            </span>
            <span className="notes-overview-row-side">
                <span className="notes-overview-row-meta">{meta}</span>
                {barPercent!==undefined&&(
                    <span className="notes-overview-row-bar">
                        <span style={{width: `${barPercent}%`}} />
                    </span>
                )}
            </span>
        </button>
    );
};

const NotesOverview: React.FC<Props>=({notes,folders,disabled,onOpen}) => {
    const [activity,setActivity]=useState<NoteActivityPayload|null>(null);

    useEffect(() => {
        let alive=true;
        const refresh=() => {
            if(alive) sendMessage('GET_NOTE_ACTIVITY');
        };
        const off=onMessage((msg) => {
            if(alive&&isNOTE_ACTIVITY(msg)) setActivity(msg.payload);
        });
        refresh();
        window.addEventListener('focus',refresh);
        return () => {
            alive=false;
            off();
            window.removeEventListener('focus',refresh);
        };
    },[]);

    const noteById=useMemo(() => new Map(notes.map((n) => [n.id,n])),[notes]);
    const folderById=useMemo(() => new Map(folders.map((f) => [f.id,f])),[folders]);

    const activityNote=(a: NoteActivity): Note|null => noteById.get(a.id)??null;

    const lastActivity=activity?.last??null;
    const lastNote=lastActivity? activityNote(lastActivity):null;
    const lastPercent=lastActivity? clampPercent(lastActivity.scrollPos,lastActivity.scrollMax):0;

    const history=useMemo(() => {
        const items: {note: Note;activity: NoteActivity}[]=[];
        for(const a of activity?.history??[]) {
            const note=activityNote(a);
            if(note) items.push({note,activity: a});
            if(items.length>=25) break;
        }
        return items;
    },[activity,noteById]);

    const frequent=useMemo(() => {
        const items: {note: Note;activity: NoteActivity}[]=[];
        for(const a of activity?.frequent??[]) {
            const note=activityNote(a);
            if(note) items.push({note,activity: a});
            if(items.length>=25) break;
        }
        return items;
    },[activity,noteById]);

    const maxViews=frequent.reduce((max,item) => Math.max(max,item.activity.viewCount),0);

    return (
        <div className="notes-overview">
            {lastNote&&lastActivity&&(
                <section className="notes-overview-hero">
                    <div className="notes-overview-hero-copy">
                        <div className="notes-overview-kicker">{t('lng_continue_reading')}</div>
                        <div className="notes-overview-hero-title">{lastNote.title}</div>
                        <div className="notes-overview-hero-meta">
                            <span className="notes-overview-folder-path">{folderPathOf(lastNote,folderById)}</span>
                            <span>{t('lng_last_opened')} · {timeLabel(lastActivity.openedAt)}</span>
                        </div>
                        <div className="notes-overview-progress">
                            <span className="notes-overview-progress-bar">
                                <span style={{width: `${lastPercent}%`}} />
                            </span>
                            <span className="notes-overview-progress-label">
                                {t('lng_read_percent',{percent:lastPercent})}
                            </span>
                        </div>
                    </div>
                    <button
                        type="button"
                        className="notes-overview-open"
                        onClick={() => onOpen(lastNote)}
                        disabled={disabled}
                    >
                        {t('lng_open_note')}
                    </button>
                </section>
            )}

            <div className="notes-overview-sections">
                <section className="notes-overview-section">
                    <header className="notes-overview-section-head">
                        <h3>{t('lng_viewing_history')}</h3>
                        <span>{t('lng_last_count',{count:history.length})}</span>
                    </header>
                    {history.length===0? (
                        <div className="notes-overview-empty">{t('lng_no_view_history')}</div>
                    ):(
                        <div className="notes-overview-list">
                            {history.map(({note,activity: a}) => (
                                <ActivityRow
                                    key={`history-${a.id}`}
                                    note={note}
                                    folder={folderPathOf(note,folderById)}
                                    meta={timeLabel(a.openedAt)}
                                    disabled={disabled}
                                    onOpen={onOpen}
                                />
                            ))}
                        </div>
                    )}
                </section>

                <section className="notes-overview-section">
                    <header className="notes-overview-section-head">
                        <h3>{t('lng_frequently_viewed')}</h3>
                    </header>
                    {frequent.length===0? (
                        <div className="notes-overview-empty">{t('lng_no_frequent_notes')}</div>
                    ):(
                        <div className="notes-overview-list">
                            {frequent.map(({note,activity: a},idx) => (
                                <ActivityRow
                                    key={`frequent-${a.id}`}
                                    note={note}
                                    folder={folderPathOf(note,folderById)}
                                    meta={String(a.viewCount)}
                                    rank={idx+1}
                                    barPercent={maxViews>0? Math.round(a.viewCount/maxViews*100):0}
                                    disabled={disabled}
                                    onOpen={onOpen}
                                />
                            ))}
                        </div>
                    )}
                </section>
            </div>
        </div>
    );
};

export default NotesOverview;
