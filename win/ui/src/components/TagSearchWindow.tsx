// TagSearchWindow.tsx — отдельное окно поиска заметок по хештегу.
//
// Открывается из просмотра заметки (md_node_hashtags.js → OPEN_TAG_SEARCH).
// Список заметок приходит из GET_NOTES, затем тексты читаются по одному через
// GET_NOTE_TEXT: так виден прогресс «Обработано X из Y», а найденные заметки
// появляются по мере чтения. Клик по строке открывает заметку отдельным окном.
import React,{useEffect,useMemo,useState} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {
    Note,NoteTextPayload,
    isERROR,isNOTES,isNOTE_TEXT,isNOTE_WINDOW_STATE,
} from '../ipc/types';
import {t} from '../i18n';
import {buildTagExcerpt,findHashtagsInText,normalizeTag} from '../lib/tagSearch';
import './tagSearch.css';

interface Props {
    tag: string;
}

type SearchStatus='loading'|'searching'|'done'|'error';

interface SearchMatch {
    id: string;
    title: string;
    count: number;
    excerpt: ReturnType<typeof buildTagExcerpt>;
}

interface NotesResult {
    notes: Note[]|null;
    error: boolean;
}

const NOTE_LIST_TIMEOUT_MS=6000;
const NOTE_TEXT_TIMEOUT_MS=8000;
const SEARCH_PACE_MS=1800;

function SearchIcon({className}: {className?: string}) {
    return (
        <svg className={className} width="16" height="16" viewBox="0 0 24 24" fill="none"
            stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"
            aria-hidden="true">
            <circle cx="11" cy="11" r="7" />
            <path d="m20 20-3.8-3.8" />
        </svg>
    );
}

function LoaderIcon({className}: {className?: string}) {
    return (
        <svg className={className} width="16" height="16" viewBox="0 0 24 24" fill="none"
            stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true">
            <path d="M21 12a9 9 0 1 1-2.64-6.36" />
        </svg>
    );
}

function CheckIcon({className}: {className?: string}) {
    return (
        <svg className={className} width="16" height="16" viewBox="0 0 24 24" fill="none"
            stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round"
            aria-hidden="true">
            <path d="m20 6-11 11-5-5" />
        </svg>
    );
}

function AlertIcon({className}: {className?: string}) {
    return (
        <svg className={className} width="16" height="16" viewBox="0 0 24 24" fill="none"
            stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"
            aria-hidden="true">
            <circle cx="12" cy="12" r="9" />
            <path d="M12 7.5v5.5" />
            <path d="M12 16.5h.01" />
        </svg>
    );
}

function DocumentIcon({className}: {className?: string}) {
    return (
        <svg className={className} width="17" height="17" viewBox="0 0 24 24" fill="none"
            stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round"
            aria-hidden="true">
            <path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8Z" />
            <path d="M14 3v5h5" />
            <path d="M9 13h6M9 17h4" />
        </svg>
    );
}

function OpenInWindowIcon({className}: {className?: string}) {
    return (
        <svg className={className} width="15" height="15" viewBox="0 0 24 24" fill="none"
            stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round"
            aria-hidden="true">
            <path d="M14 4h6v6" />
            <path d="m20 4-9 9" />
            <path d="M18 13v5a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h5" />
        </svg>
    );
}

const TagSearchWindow: React.FC<Props>=({tag}) => {
    const displayTag=useMemo(() => normalizeTag(tag),[tag]);
    const wantedKey=displayTag.toLocaleLowerCase();
    const [status,setStatus]=useState<SearchStatus>('loading');
    const [total,setTotal]=useState(0);
    const [processed,setProcessed]=useState(0);
    const [matches,setMatches]=useState<SearchMatch[]>([]);
    const [currentTitle,setCurrentTitle]=useState('');
    const [failed,setFailed]=useState(0);
    const [retryKey,setRetryKey]=useState(0);
    const [maximized,setMaximized]=useState(false);

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isNOTE_WINDOW_STATE(msg)) setMaximized(msg.payload.maximized);
        });
        sendMessage('NOTE_WINDOW_GET_STATE');
        return off;
    },[]);

    useEffect(() => {
        const onKey=(ev: KeyboardEvent) => {
            if(ev.key!=='Escape') return;
            ev.preventDefault();
            sendMessage('NOTE_WINDOW_CLOSE');
        };
        window.addEventListener('keydown',onKey);
        return () => window.removeEventListener('keydown',onKey);
    },[]);

    useEffect(() => {
        let cancelled=false;
        let notesResolve: ((value: NotesResult) => void)|null=null;
        let textResolve: ((value: NoteTextPayload|null) => void)|null=null;
        let waitingTextId: string|null=null;
        let timer: number|null=null;

        setStatus('loading');
        setTotal(0);
        setProcessed(0);
        setMatches([]);
        setCurrentTitle('');
        setFailed(0);

        const clearTimer=() => {
            if(timer!==null) {
                window.clearTimeout(timer);
                timer=null;
            }
        };
        const finishNotes=(value: NotesResult) => {
            const resolve=notesResolve;
            notesResolve=null;
            clearTimer();
            resolve?.(value);
        };
        const finishText=(value: NoteTextPayload|null) => {
            const resolve=textResolve;
            textResolve=null;
            waitingTextId=null;
            clearTimer();
            resolve?.(value);
        };

        const off=onMessage((msg) => {
            if(isNOTES(msg)&&notesResolve) {
                const hasError=typeof msg.payload.error==='string'&&msg.payload.error.trim()!=='';
                if(hasError) finishNotes({notes:null,error:true});
                else finishNotes({notes:msg.payload.notes,error:false});
                return;
            }
            if(isNOTE_TEXT(msg)&&textResolve&&waitingTextId!==null&&
                msg.payload.id===waitingTextId) {
                finishText(msg.payload);
                return;
            }
            if(isERROR(msg)&&textResolve&&waitingTextId!==null&&
                msg.payload.op==='note_text'&&
                (!msg.payload.id||msg.payload.id===waitingTextId)) {
                finishText(null);
            }
        });

        const requestNotes=() => new Promise<NotesResult>((resolve) => {
            notesResolve=resolve;
            timer=window.setTimeout(() => {
                finishNotes({notes:null,error:true});
            },NOTE_LIST_TIMEOUT_MS);
            sendMessage('GET_NOTES');
        });

        const requestText=(id: string) => new Promise<NoteTextPayload|null>((resolve) => {
            textResolve=resolve;
            waitingTextId=id;
            timer=window.setTimeout(() => {
                finishText(null);
            },NOTE_TEXT_TIMEOUT_MS);
            sendMessage('GET_NOTE_TEXT',{id});
        });

        const sleep=(ms: number) => new Promise<void>((resolve) => {
            window.setTimeout(resolve,ms);
        });

        void (async () => {
            const list=await requestNotes();
            if(cancelled) return;
            if(list.error||!list.notes) {
                setStatus('error');
                return;
            }
            const ordered=list.notes
                .filter((note) => note&&typeof note.id==='string'&&note.id.length>0)
                .slice()
                .sort((a,b) => {
                    const byTitle=(a.title||'').localeCompare(b.title||'','ru',{
                        sensitivity:'base',
                        numeric:true,
                    });
                    return byTitle!==0? byTitle: a.id.localeCompare(b.id);
                });

            setTotal(ordered.length);
            setStatus('searching');

            const delay=ordered.length>0
                ? Math.min(40,Math.max(10,Math.round(SEARCH_PACE_MS/ordered.length)))
                : 0;
            let unread=0;

            for(let i=0;i<ordered.length;i++) {
                if(cancelled) return;
                const note=ordered[i];
                const title=(note.title||'').trim()||note.id;
                setCurrentTitle(title);
                const payload=await requestText(note.id);
                if(cancelled) return;
                if(!payload||payload.found===false) {
                    unread++;
                    setFailed(unread);
                } else {
                    const hits=findHashtagsInText(payload.text||'')
                        .filter((hit) => hit.tag.toLocaleLowerCase()===wantedKey);
                    if(hits.length>0) {
                        const excerpt=buildTagExcerpt(payload.text||'',hits[0]);
                        setMatches((prev) => [...prev,{
                            id:note.id,
                            title,
                            count:hits.length,
                            excerpt,
                        }]);
                    }
                }
                setProcessed(i+1);
                if(delay>0) await sleep(delay);
            }
            if(cancelled) return;
            setCurrentTitle('');
            setStatus('done');
        })().catch(() => {
            if(!cancelled) setStatus('error');
        });

        return () => {
            cancelled=true;
            off();
            clearTimer();
            const pendingNotes=notesResolve;
            notesResolve=null;
            pendingNotes?.({notes:null,error:true});
            const pendingText=textResolve;
            textResolve=null;
            waitingTextId=null;
            pendingText?.(null);
        };
        // wantedKey меняется только вместе с текстом хештега.
    },[wantedKey,retryKey]);

    const statusText=status==='loading'
        ? t('lng_hashtag_search_loading_notes')
        : status==='searching'
            ? t('lng_hashtag_search_running')
            : status==='done'
                ? t('lng_hashtag_search_done')
                : t('lng_hashtag_search_failed');
    const progressText=total>0
        ? t('lng_hashtag_search_processed',{done:processed,total})
        : status==='done'
            ? t('lng_hashtag_search_processed',{done:0,total:0})
            : '';
    const percent=status==='done'
        ? 100
        : total>0
            ? Math.round((processed/total)*100)
            : 0;
    const isLoading=status==='loading';
    const isRunning=isLoading||status==='searching';
    const isError=status==='error';
    const footerHint=status==='searching'
        ? t('lng_hashtag_search_fill_hint')
        : status==='done'&&matches.length>0
            ? t('lng_hashtag_search_open_hint')
            : '';

    const openNote=(item: SearchMatch) => {
        sendMessage('OPEN_NOTE_WINDOW',{id:item.id,title:item.title});
    };

    const handleTitlebarMouseDown=(ev: React.MouseEvent) => {
        const target=ev.target as HTMLElement;
        if(target.closest('button, a, input, textarea, select, .window-controls')) return;
        sendMessage('NOTE_WINDOW_DRAG');
    };

    return (
        <div className="tag-search-window">
            <header className="tag-search-titlebar" onMouseDown={handleTitlebarMouseDown}>
                <div className="tag-search-titlebar-left">
                    <span className="tag-search-titlebar-icon" aria-hidden="true">#</span>
                    <span className="tag-search-titlebar-title">{t('lng_hashtag_search_title')}</span>
                </div>
                <div className="window-controls tag-search-window-controls" role="group"
                    aria-label={t('lng_hashtag_search_title')}>
                    <span className="win-sep" />
                    <button type="button" className="win-btn"
                        onClick={() => sendMessage('NOTE_WINDOW_MINIMIZE')}
                        title={t('lng_minimize_window')} aria-label={t('lng_minimize_window')}>
                        <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                            stroke="currentColor" strokeWidth="1.25" strokeLinecap="round">
                            <path d="M2 5h6" />
                        </svg>
                    </button>
                    <button type="button" className="win-btn"
                        onClick={() => sendMessage('NOTE_WINDOW_TOGGLE_MAXIMIZE')}
                        title={maximized? t('lng_restore_window'):t('lng_maximize_window')}
                        aria-label={maximized? t('lng_restore_window'):t('lng_maximize_window')}>
                        {maximized? (
                            <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                stroke="currentColor" strokeWidth="1.15">
                                <rect x="1.5" y="3.5" width="5" height="5" rx="0.4" />
                                <path d="M3.5 3.5v-2h5v5h-2" />
                            </svg>
                        ):(
                            <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                                stroke="currentColor" strokeWidth="1.15">
                                <rect x="2.1" y="2.1" width="5.8" height="5.8" rx="0.4" />
                            </svg>
                        )}
                    </button>
                    <button type="button" className="win-btn close"
                        onClick={() => sendMessage('NOTE_WINDOW_CLOSE')}
                        title={t('lng_close_window')} aria-label={t('lng_close_window')}>
                        <svg width="10" height="10" viewBox="0 0 10 10" fill="none"
                            stroke="currentColor" strokeWidth="1.25" strokeLinecap="round">
                            <path d="M2.2 2.2l5.6 5.6M7.8 2.2 2.2 7.8" />
                        </svg>
                    </button>
                </div>
            </header>

            <main className="tag-search-main">
                <section className="tag-search-hero" aria-labelledby="tag-search-heading">
                    <div className="tag-search-kicker">
                        <SearchIcon className="tag-search-kicker-icon" />
                        <span>{t('lng_hashtag_search_kicker')}</span>
                    </div>
                    <h1 id="tag-search-heading" className="tag-search-tag" title={`#${displayTag}`}>
                        <span className="tag-search-hash" aria-hidden="true">#</span>
                        <span className="tag-search-tag-text">{displayTag}</span>
                    </h1>
                    <p className="tag-search-subtitle">{t('lng_hashtag_search_subtitle')}</p>
                </section>

                <section
                    className={`tag-search-progress${isLoading?' is-loading':''}${status==='searching'?' is-running':''}${isError?' is-error':''}`}
                    role="group"
                    aria-label={t('lng_hashtag_search_progress_label')}
                >
                    <div className="tag-search-progress-head">
                        <div className={`tag-search-state${isRunning?' is-running':''}${isError?' is-error':''}`}>
                            {isRunning ? (
                                <LoaderIcon className="tag-search-state-icon tag-search-spin" />
                            ):isError ? (
                                <AlertIcon className="tag-search-state-icon" />
                            ):(
                                <CheckIcon className="tag-search-state-icon" />
                            )}
                            <span aria-live="polite">{statusText}</span>
                        </div>
                        {progressText&&(
                            <div className="tag-search-counter">{progressText}</div>
                        )}
                    </div>
                    <div className="tag-search-progress-track" role="progressbar"
                        aria-label={t('lng_hashtag_search_progress_label')}
                        aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent}
                        aria-valuetext={progressText||statusText}>
                        <div className="tag-search-progress-fill" style={{width: `${percent}%`}} />
                    </div>
                    {((status==='searching'&&currentTitle)||failed>0)&&(
                        <div className="tag-search-progress-meta">
                            {status==='searching'&&currentTitle&&(
                                <div className="tag-search-reading" title={currentTitle}>
                                    {t('lng_hashtag_search_reading',{title:currentTitle})}
                                </div>
                            )}
                            {failed>0&&(
                                <div className="tag-search-warning">
                                    <AlertIcon className="tag-search-warning-icon" />
                                    <span>{t('lng_hashtag_search_unread',{count:failed})}</span>
                                </div>
                            )}
                        </div>
                    )}
                </section>

                <section className="tag-search-results" role="region"
                    aria-label={t('lng_hashtag_search_results_label')}>
                    {isError? (
                        <div className="tag-search-error" role="alert">
                            <span className="tag-search-error-icon" aria-hidden="true">
                                <AlertIcon className="tag-search-error-icon-svg" />
                            </span>
                            <div className="tag-search-error-body">
                                <div className="tag-search-error-title">{t('lng_hashtag_search_failed')}</div>
                                <div className="tag-search-error-text">{t('lng_failed_load_notes')}</div>
                            </div>
                            <button type="button" className="modal-btn"
                                onClick={() => setRetryKey((value) => value+1)}>
                                {t('lng_retry')}
                            </button>
                        </div>
                    ):(
                        <>
                            <div className="tag-search-results-head">
                                <div className="tag-search-results-title-wrap">
                                    <span className="tag-search-results-icon" aria-hidden="true">
                                        <SearchIcon className="tag-search-results-icon-svg" />
                                    </span>
                                    <h2>{t('lng_hashtag_search_results')}</h2>
                                </div>
                                <span className="tag-search-results-count">
                                    {t('lng_hashtag_search_found_count',{count:matches.length})}
                                </span>
                            </div>

                            {isLoading? (
                                <div className="tag-search-skeleton" aria-hidden="true">
                                    {[0,1,2,3].map((index) => (
                                        <div className="tag-search-skeleton-row" key={index}>
                                            <span className="tag-search-skeleton-icon" />
                                            <span className="tag-search-skeleton-lines">
                                                <span className="tag-search-skeleton-line is-title" />
                                                <span className="tag-search-skeleton-line" />
                                            </span>
                                        </div>
                                    ))}
                                </div>
                            ):matches.length===0? (
                                <div className="tag-search-empty">
                                    <span className="tag-search-empty-icon" aria-hidden="true">
                                        <SearchIcon className="tag-search-empty-icon-svg" />
                                    </span>
                                    <div className="tag-search-empty-title">
                                        {status==='done'
                                            ? total===0
                                                ? t('lng_no_notes_yet')
                                                : t('lng_hashtag_search_no_matches',{tag:displayTag})
                                            : t('lng_hashtag_search_nothing_yet')}
                                    </div>
                                </div>
                            ):(
                                <div className="tag-search-list">
                                    {matches.map((item) => (
                                        <button
                                            type="button"
                                            className="tag-search-result"
                                            key={item.id}
                                            onClick={() => openNote(item)}
                                            title={t('lng_open_note')}
                                            aria-label={`${item.title}: ${t('lng_open_note')}`}
                                        >
                                            <span className="tag-search-result-icon" aria-hidden="true">
                                                <DocumentIcon className="tag-search-result-icon-svg" />
                                            </span>
                                            <span className="tag-search-result-main">
                                                <span className="tag-search-result-title">{item.title}</span>
                                                <span className="tag-search-result-excerpt">
                                                    {item.excerpt.prefix&&(
                                                        <span>{item.excerpt.prefix}{' '}</span>
                                                    )}
                                                    {item.excerpt.before&&(
                                                        <span>{item.excerpt.before}{' '}</span>
                                                    )}
                                                    <mark>{item.excerpt.hashtag}</mark>
                                                    {item.excerpt.after&&(
                                                        <span>{' '}{item.excerpt.after}</span>
                                                    )}
                                                    {item.excerpt.suffix&&(
                                                        <span>{' '}{item.excerpt.suffix}</span>
                                                    )}
                                                </span>
                                            </span>
                                            <span className="tag-search-result-side">
                                                <span className="tag-search-result-mentions"
                                                    title={t('lng_hashtag_search_mentions',{count:item.count})}>
                                                    {item.count}
                                                </span>
                                                <span className="tag-search-result-open" aria-hidden="true">
                                                    <OpenInWindowIcon className="tag-search-result-open-svg" />
                                                </span>
                                            </span>
                                        </button>
                                    ))}
                                </div>
                            )}
                        </>
                    )}
                </section>
            </main>

            <footer className="tag-search-footer">
                <span className="tag-search-footer-hint">{footerHint}</span>
                <span className="tag-search-esc-hint">{t('lng_hashtag_search_esc_hint')}</span>
            </footer>
        </div>
    );
};

export default TagSearchWindow;
