import React,{useMemo} from 'react';
import {Task} from '../ipc/types';
import {findHashtags,splitLabels} from '../lib/hashtags';
import {formatDue} from '../lib/dates';
import {parseInlineCheckboxAt,toggleInlineCheckbox} from '../lib/inlineCheckbox';
import {t,useLanguageVersion} from '../i18n';
import './task-row.css';

function PriorityIcon({p}: {p: Task['priority']}) {
    if(p===-1) return null;
    if(p===0) return <div className="task-priority-icon">!</div>;
    if(p===1) return <div className="task-priority-icon" style={{color: 'var(--taskas-priority-urgent, #e53935)'}}>!!</div>;
    const color=p===2? 'var(--taskas-priority-urgent)':p===3? 'var(--taskas-priority-medium)':'var(--taskas-priority-low)';
    return <div className="task-priority-dot" style={{backgroundColor: color}} />;
}

function ClockIcon() {
    return (
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <circle cx="8" cy="8" r="5.8" />
            <path d="M8 4.8V8l2.2 1.3" />
        </svg>
    );
}

function CalendarIcon() {
    return (
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <rect x="2.4" y="3.5" width="11.2" height="10.2" rx="1.8" />
            <path d="M5.5 2v2.6M10.5 2v2.6M2.4 6.7h11.2" />
        </svg>
    );
}

interface Para {
    start: number;
    end: number;
    inline: ReturnType<typeof parseInlineCheckboxAt>;
}

function splitParas(text: string): Para[] {
    const paras: Para[]=[];
    let i=0;
    const n=text.length;
    while(i<=n) {
        const start=i;
        while(i<n&&text[i]!=='\n') i++;
        const end=i;
        const inline=parseInlineCheckboxAt(text,start);
        paras.push({start,end,inline});
        if(i<n&&text[i]==='\n') i++;
        else break;
    }
    return paras;
}

function renderInlineHashtags(
    text: string,
    from: number,
    to: number,
    hashtagSpans: {start: number; end: number}[],
    onSelectTag?: (tag: string) => void
): React.ReactNode[] {
    const out: React.ReactNode[]=[];
    let cursor=from;
    for(let i=0;i<hashtagSpans.length;i++) {
        const hs=hashtagSpans[i];
        const a=Math.max(hs.start,from);
        const b=Math.min(hs.end,to);
        if(b<=a) continue;
        if(a>cursor) out.push(text.slice(cursor,a));
        const tagText=text.slice(a,b);
        out.push(
            <span key={`hs-${hs.start}`} className="hashtag"
                role="link"
                tabIndex={0}
                onClick={(e) => {
                    e.stopPropagation();
                    if(onSelectTag) onSelectTag(tagText);
                }}
                onKeyDown={(e) => {
                    if(e.key==='Enter'||e.key===' ') {
                        e.preventDefault();
                        e.stopPropagation();
                        if(onSelectTag) onSelectTag(tagText);
                    }
                }}>
                {tagText}
            </span>
        );
        cursor=b;
    }
    if(cursor<to) out.push(text.slice(cursor,to));
    return out;
}

interface Props {
    task: Task;
    onToggle: (id: string) => void;
    onEdit?: (id: string) => void;
    onSelectTag?: (tag: string) => void;
    // Правка текста (инлайн-чекбоксы) с оптимистичным обновлением.
    onUpdateText: (id: string,text: string) => void;
    /** Открыть окно переноса срока (клик по чипсу/пометке даты). */
    onReschedule?: (id: string) => void;
    disabled?: boolean;
    dueMode?: 'badge'|'none'|'footer';
}

const TaskRow: React.FC<Props>=({task,onToggle,onEdit,onSelectTag,onUpdateText,onReschedule,disabled,dueMode='badge'}) => {
    const isDone=task.state===2;
    const isRed=task.state===0;
    // Подписка на версию словаря: React.memo не блокирует обновление от
    // useSyncExternalStore, поэтому aria-label и срок обновляются при
    // live-смене языка, хотя props строки не меняются.
    const languageVersion=useLanguageVersion();

    // Разбор текста/срока — только при изменении данных задачи или языка:
    // formatDue содержит локализованный текст срока.
    const due=useMemo(() => formatDue(task),[languageVersion,task.hasDue,task.state,task.due_year,task.due_month,task.due_day]);
    const labels=useMemo(() => splitLabels(task.extra1),[task.extra1]);
    const hashtagSpans=useMemo(() => findHashtags(task.text),[task.text]);
    const paras=useMemo(() => splitParas(task.text),[task.text]);

    const cls=['task-row'];
    if(task.priority>=0) cls.push('priority-'+task.priority);
    if(isDone) cls.push('done');
    else if(isRed) cls.push('red');
    if(disabled) cls.push('disabled');

    const handleCheck=(e: React.MouseEvent) => {
        e.stopPropagation();
        if(disabled) return;
        onToggle(task.id);
    };
    const handleDoubleClick=(e: React.MouseEvent) => {
        e.stopPropagation();
        if(disabled) return;
        if(onEdit) onEdit(task.id);
    };

    const handleInlineCheck=(start: number) => (e: React.MouseEvent) => {
        e.stopPropagation();
        if(disabled) return;
        const newText=toggleInlineCheckbox(task.text,start);
        if(newText===task.text) return;
        // Оптимистично: чекбокс переключается сразу.
        onUpdateText(task.id,newText);
    };

    const handleDueClick=(e: React.MouseEvent<HTMLButtonElement>) => {
        e.stopPropagation();
        if(disabled) return;
        onReschedule?.(task.id);
    };
    const handleDueDoubleClick=(e: React.MouseEvent) => {
        // Двойной клик по чипсу даты не должен открывать редактирование строки.
        e.stopPropagation();
    };
    const dueButtonDisabled=disabled||!onReschedule;
    const dueButtonTitle=onReschedule? t('lng_change_due_date'):undefined;

    // Клавиатурный доступ к «кнопкам»-div (Space/Enter).
    const keyActivate=(fn: () => void) => (e: React.KeyboardEvent) => {
        if(e.key===' '||e.key==='Enter') {
            e.preventDefault();
            e.stopPropagation();
            fn();
        }
    };

    return (
        <div className={cls.join(' ')} data-task-id={task.id} onDoubleClick={handleDoubleClick}>
            <div className="task-left">
                <div className="task-checkbox"
                    role="checkbox"
                    aria-checked={isDone}
                    aria-label={isDone? t('lng_mark_done_3'):t('lng_mark_done')}
                    tabIndex={disabled? -1:0}
                    onClick={handleCheck}
                    onKeyDown={keyActivate(() => { if(!disabled) onToggle(task.id); })}>
                    {isDone &&(
                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="3" strokeLinecap="round" strokeLinejoin="round">
                            <polyline points="20 6 9 17 4 12"></polyline>
                        </svg>
                    )}
                </div>
                <div className="task-priority-wrap">
                    <PriorityIcon p={task.priority} />
                </div>
            </div>

            <div className="task-content">
                <div className="task-text">
                    {paras.map((p,idx) => {
                        const isEmpty=p.end===p.start;
                        const hasInline=p.inline!==null;
                        return (
                            <div key={idx} className={`task-line${hasInline? ' has-inline':''}`}>
                                {hasInline &&(
                                    <span className={`task-inline-checkbox${p.inline!.checked? ' checked':''}`}
                                        onClick={handleInlineCheck(p.start)}
                                        role="checkbox"
                                        aria-checked={p.inline!.checked}
                                        aria-label={p.inline!.checked? t('lng_unmark'):t('lng_mark_done_2')}
                                        tabIndex={disabled? -1:0}
                                        onKeyDown={keyActivate(() => {
                                            if(disabled) return;
                                            const newText=toggleInlineCheckbox(task.text,p.start);
                                            if(newText===task.text) return;
                                            if(onUpdateText) onUpdateText(task.id,newText);
                                        })}>
                                        {p.inline!.checked&&(
                                            <svg width="10" height="10" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="3" strokeLinecap="round" strokeLinejoin="round">
                                                <polyline points="20 6 9 17 4 12"></polyline>
                                            </svg>
                                        )}
                                    </span>
                                )}
                                <span className="task-line-text">
                                    {renderInlineHashtags(
                                        task.text,
                                        p.start+(hasInline? p.inline!.prefixLen:0),
                                        p.end,
                                        hashtagSpans,
                                        onSelectTag
                                    )}
                                    {isEmpty&&!hasInline? '\u00A0':null}
                                </span>
                            </div>
                        );
                    })}
                </div>
                {labels.length>0&&(
                    <div className="task-labels">
                        {labels.map((lb,i) => (
                            <span key={i} className="label" onClick={(e) => {
                                e.stopPropagation();
                                if(onSelectTag) onSelectTag('@' +lb);
                            }}>
                                @{lb}
                            </span>
                        ))}
                    </div>
                )}
                {dueMode==='footer'&&due&&(
                    <button
                        type="button"
                        className={`task-row-footer-due${due.isRed? ' overdue':''}`}
                        onClick={handleDueClick}
                        onDoubleClick={handleDueDoubleClick}
                        disabled={dueButtonDisabled}
                        title={dueButtonTitle}
                        aria-haspopup={onReschedule? 'dialog':undefined}
                    >
                        {due.isRed? <ClockIcon />:<CalendarIcon />}
                        <span>{due.text}</span>
                    </button>
                )}
            </div>

            {due&&dueMode==='badge'&&(
                <button
                    type="button"
                    className={`task-due${due.isRed? ' red':''}`}
                    onClick={handleDueClick}
                    onDoubleClick={handleDueDoubleClick}
                    disabled={dueButtonDisabled}
                    title={dueButtonTitle}
                    aria-haspopup={onReschedule? 'dialog':undefined}
                >
                    {due.text}
                </button>
            )}
        </div>
    );
};

export default React.memo(TaskRow);
