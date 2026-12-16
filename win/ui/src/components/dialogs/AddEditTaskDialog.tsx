import React,{useEffect,useMemo,useRef,useState} from 'react';
import Modal from './Modal';
import TaskDateDialog from './TaskDateDialog';
import {Task,TaskPriority,TagCountPayload,isTAGS_FOR_DIALOG} from '../../ipc/types';
import {sendMessage,onMessage} from '../../ipc';
import {useTasks} from '../../store/tasks';
import {makeTaskId} from '../../lib/makeTaskId';
import {daysInMonth,todayYMD} from '../../lib/calendar';
import {t} from '../../i18n';
import './dialogs.css';

interface Props {
    initial: Task|null;
    /** Для создания из календаря: сразу выставить этот срок. */
    initialDueDate?: {year: number; month: number; day: number}|null;
    onClose: () => void;
}

const PRIORITY_OPTIONS: {value: TaskPriority; color?: string; label?: string}[]=[
    {value: -1,label: 'none'},
    {value: 0,label: '!',color: 'var(--taskas-priority-info, #1e88e5)'},
    {value: 1,label: '!!',color: 'var(--taskas-priority-urgent, #e53935)'},
    {value: 2,label: '',color: 'var(--taskas-priority-high, #e53935)'},
    {value: 3,label: '',color: 'var(--taskas-priority-medium, #fbbc05)'},
    {value: 4,label: '',color: 'var(--taskas-priority-low, #43a047)'},
];

function toInputDate(y?: number,m?: number,d?: number): string {
    if(!y||!m||!d) return '';
    const pad=(n: number) => String(n).padStart(2,'0');
    return `${y}-${pad(m)}-${pad(d)}`;
}

function parseInputDate(v: string): {y: number; m: number; d: number}|null {
    const parts=v.split('-');
    if(parts.length!==3) return null;
    const y=parseInt(parts[0],10);
    const m=parseInt(parts[1],10);
    const d=parseInt(parts[2],10);
    if(!Number.isFinite(y)||!Number.isFinite(m)||!Number.isFinite(d)) return null;
    // Проверяем диапазоны: 2026-02-31/2026-13-05 не должны уходить в C++.
    if(y<1900||y>9999) return null;
    if(m<1||m>12) return null;
    if(d<1||d>daysInMonth(m,y)) return null;
    return {y,m,d};
}

// Вставка тега в текстовое поле с учётом каретки/выделения
function insertTagAtCursor(
    el: HTMLTextAreaElement|HTMLInputElement|null,
    tag: string,
    currentValue: string,
    setValue: (v: string) => void
) {
    if(!el) {
        // Fallback: просто в конец
        const needsSpace=currentValue.length>0&&!/\s$/.test(currentValue);
        setValue(currentValue+(needsSpace? ' ':'')+tag+' ');
        return;
    }

    const start=el.selectionStart??currentValue.length;
    const end=el.selectionEnd??currentValue.length;
    const before=currentValue.slice(0,start);
    const after=currentValue.slice(end);

    // 1. Есть выделение — заменяем его
    if(start!==end) {
        const needsSpaceBefore=before.length>0&&!/\s$/.test(before);
        const needsSpaceAfter=after.length>0&&!/^\s/.test(after);
        const insert=(needsSpaceBefore? ' ':'')+tag+(needsSpaceAfter? ' ':'');
        const newValue=before+insert+after;
        setValue(newValue);
        // Восстанавливаем каретку после вставки
        requestAnimationFrame(() => {
            const pos=before.length+insert.length;
            el.setSelectionRange(pos,pos);
            el.focus();
        });
        return;
    }

    // 2. Нет выделения, есть каретка
    const isEmpty=currentValue.length===0;
    if(isEmpty) {
        // Просто тег без пробелов
        setValue(tag);
        requestAnimationFrame(() => {
            el.setSelectionRange(tag.length,tag.length);
            el.focus();
        });
        return;
    }

    // Определяем, нужен ли пробел до/после
    const needsSpaceBefore=before.length>0&&!/\s$/.test(before);
    const needsSpaceAfter=after.length>0? !/^\s/.test(after):true;

    // Вставляем
    const insert=(needsSpaceBefore? ' ':'')+tag+(needsSpaceAfter&&start<currentValue.length? ' ':'');
    const newValue=before+insert+after;
    setValue(newValue);

    requestAnimationFrame(() => {
        const pos=start+insert.length;
        el.setSelectionRange(pos,pos);
        el.focus();
    });
}

const PRIORITY_LABELS: Record<number,string>={
    [-1]: 'lng_no_priority',
    0: 'lng_informational',
    1: 'lng_important_2',
    2: 'lng_urgent',
    3: 'lng_medium',
    4: 'lng_low',
};

function priorityAriaLabel(v: TaskPriority): string {
    const label=PRIORITY_LABELS[v];
    return t('lng_priority_2',{value:label? t(label):String(v)});
}

const AddEditTaskDialog: React.FC<Props>=({initial,initialDueDate,onClose}) => {
    const {tasks,saveTask,deleteTask}=useTasks();
    const isEdit=initial!==null;

    const [text,setText]=useState(initial?.text??'');
    const [important,setImportant]=useState(
        initial? initial.state===0||(initial.state===2&&initial.wasRed):false
    );
    const [hasDue,setHasDue]=useState(initial?.hasDue??!!initialDueDate);
    const [dueDate,setDueDate]=useState(
        initial
            ? toInputDate(initial.due_year,initial.due_month,initial.due_day)
            : toInputDate(initialDueDate?.year,initialDueDate?.month,initialDueDate?.day)
    );
    const [priority,setPriority]=useState<TaskPriority>(initial?.priority??-1);
    const [labels,setLabels]=useState(initial?.extra1??'');
    const [tags,setTags]=useState<TagCountPayload>({hashtags: [],labels: []});
    const [error,setError]=useState<string|null>(null);
    const [showDatePicker,setShowDatePicker]=useState(false);

    const textareaRef=useRef<HTMLTextAreaElement|null>(null);
    const labelsInputRef=useRef<HTMLInputElement|null>(null);

    const openDatePicker=() => {
        if(!hasDue) return;
        setShowDatePicker(true);
    };

    useEffect(() => {
        const off=onMessage((msg) => {
            if(isTAGS_FOR_DIALOG(msg)) {
                setTags(msg.payload);
            }
        });
        sendMessage('GET_TAGS_FOR_DIALOG');
        return off;
    },[]);

    const existingIds=useMemo(
        () => new Set(tasks.map((t) => t.id)),
        [tasks]
    );

    const insertHashtag=(tag: string) => {
        insertTagAtCursor(textareaRef.current,tag,text,setText);
    };

    const insertLabel=(tag: string) => {
        // tag приходит как "@APP" — убираем ведущий '@' для поля "Метки"
        const clean=tag.startsWith('@')? tag.slice(1):tag;
        insertTagAtCursor(labelsInputRef.current,clean,labels,setLabels);
    };

    const handleSave=() => {
        const trimmed=text.trim();
        if(!trimmed) {
            setError(t('lng_task_text_empty'));
            return;
        }
        let parsedDate: {y: number; m: number; d: number}|null=null;
        if(hasDue) {
            parsedDate=parseInputDate(dueDate);
            if(!parsedDate) {
                setError(dueDate
                    ? t('lng_invalid_date_enter_existing_date_yyyy_mm_dd')
                    : t('lng_specify_due_date_clear_checkbox'));
                return;
            }
        }

        const base=initial;
        const id=base?.id??makeTaskId(existingIds);

        let state: Task['state']=base? base.state:1;
        let wasRed=base? base.wasRed:false;
        if(state!==2) {
            state=important? 0:1;
            wasRed=false;
        } else {
            wasRed=important;
        }

        const taskDraft: Task={
            id,
            text: trimmed,
            state,
            wasRed,
            hasDue: !!parsedDate,
            priority,
            extra1: labels.trim(),
            extra2: base?.extra2??'',
            extra3: base?.extra3??'',
            extra4: base?.extra4??'',
            extra5: base?.extra5??'',
        };
        if(parsedDate) {
            taskDraft.due_year=parsedDate.y;
            taskDraft.due_month=parsedDate.m;
            taskDraft.due_day=parsedDate.d;
        }

        saveTask(taskDraft);
        onClose();
    };

    const [confirmDelete,setConfirmDelete]=useState(false);

    // Подтверждение удаления сбрасывается через 5 с (иначе «Точно удалить?»
    // висит вечно и удаление происходит случайным вторым кликом).
    const confirmTimerRef=useRef<number|null>(null);
    const armConfirmDelete=() => {
        if(confirmTimerRef.current!==null) {
            window.clearTimeout(confirmTimerRef.current);
            confirmTimerRef.current=null;
        }
        setConfirmDelete(true);
        confirmTimerRef.current=window.setTimeout(() => {
            confirmTimerRef.current=null;
            setConfirmDelete(false);
        },5000);
    };
    useEffect(() => {
        return () => {
            if(confirmTimerRef.current!==null) {
                window.clearTimeout(confirmTimerRef.current);
                confirmTimerRef.current=null;
            }
        };
    },[]);

    const handleDelete=() => {
        if(!initial) return;
        // window.confirm в WebView2 отключён (AreDefaultScriptDialogsEnabled
        // = false) и всегда возвращает false — поэтому подтверждение своё.
        if(!confirmDelete) {
            armConfirmDelete();
            return;
        }
        // Оптимистичное удаление через store (строка исчезает сразу).
        deleteTask(initial.id);
        onClose();
    };

    const parsedDueDate=parseInputDate(dueDate);
    const pickerInitialDate=parsedDueDate
        ? {year: parsedDueDate.y,month: parsedDueDate.m,day: parsedDueDate.d}
        : todayYMD();

    return (
        <>
        <Modal
            title={isEdit? t('lng_edit_task'): t('lng_new_task')}
    onClose={onClose}
    footer={
                <>
    {
        isEdit&&(
            <button className={`modal-btn danger${confirmDelete? ' confirm':''}`}
                onClick={handleDelete}>
                {confirmDelete? t('lng_really_delete'):t('lng_delete')}
                </button>
                    )}
<button className="modal-btn" onClick={onClose}>{t('lng_cancel')}</button>
    <button className="modal-btn primary" onClick={handleSave}>
    {isEdit? t('lng_save'): t('lng_add')}
        </button>
        </>
            }
        >
            <div className="modal-field">
        <textarea
                    ref={textareaRef}
className="modal-textarea"
value={text}
onChange={(e) => {setText(e.target.value); setError(null);}}
placeholder={t('lng_task_text_2')}
aria-label={t('lng_task_text')}
rows={4}
    />
{error &&<div className="modal-error" role="alert">{error}</div>}
</div>

{
    tags.hashtags.length>0&&(
        <div className="dlg-tag-section">
            <div className="dlg-tag-title">{t('lng_popular_hashtags')}</div>
                <div className="dlg-tag-list">
                {
                    tags.hashtags.map((h) => (
                        <button
                            key={h.tag}
                            type="button"
                            className="dlg-tag-chip hashtag"
                            onClick={() => insertHashtag(h.tag)}
                        >
                {h.tag}
                    </button>
                        ))
}
</div>
    </div>
            )}

<div className="modal-field">
    <label className="modal-label">{t('lng_priority')}</label>
        <div className="dlg-priority-row">
        {
            PRIORITY_OPTIONS.map((opt,i) => (
                <button
                            key={i}
                            type="button"
                            className={`dlg-priority-btn${priority===opt.value? ' active':''}`}
                            aria-label={priorityAriaLabel(opt.value)}
                            aria-pressed={priority===opt.value}
                            title={priorityAriaLabel(opt.value)}
onClick={() => setPriority(opt.value)}
                        >
{
    opt.value===-1? (
        <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2">
        <circle cx="12" cy="12" r="10"></circle>
        <path d="M4.93 4.93l14.14 14.14"></path>
        </svg>
                            ) : opt.label? (
        <span style={{color: opt.color,fontWeight: 700}}>{opt.label}</span>
                            ) : (
    <span className="dlg-priority-dot" style={{backgroundColor: opt.color}} />
                            )}
</button>
                    ))}
</div>
    </div>

    <div className="modal-field-row">
        <label className="modal-checkbox">
            <input type="checkbox" checked={important} onChange={(e) => setImportant(e.target.checked)} />
{t('lng_important')}
    </label>
    </div>

    <div className="modal-field-row">
        <label className="modal-checkbox">
            <input type="checkbox" checked={hasDue} onChange={(e) => setHasDue(e.target.checked)} />
                    {t('lng_set_due_date')}
    </label>
    <div className="task-date-wrap">
        <input
className="modal-input task-date-input"
type="date"
aria-label={t('lng_task_due_date')}
value={dueDate}
onChange={(e) => setDueDate(e.target.value)}
disabled={!hasDue}
                        readOnly
                        onClick={openDatePicker}
                        onKeyDown={(e) => {
                            if(e.key==='Enter'||e.key===' ') {
                                e.preventDefault();
                                openDatePicker();
                            }
                        }}
                />
        <button
            type="button"
            className="task-date-picker-btn"
            title={t('lng_show_date_picker')}
            aria-label={t('lng_show_date_picker')}
            onClick={openDatePicker}
            disabled={!hasDue}
        >
            <svg width="15" height="15" viewBox="0 0 24 24" fill="none"
                stroke="currentColor" strokeWidth="1.9" strokeLinecap="round"
                strokeLinejoin="round" aria-hidden="true">
                <rect x="3" y="5" width="18" height="16" rx="2" />
                <path d="M8 3v4M16 3v4M3 10h18" />
            </svg>
        </button>
    </div>
    </div>

    <div className="modal-field">
        <label className="modal-label" htmlFor="taskas-task-labels">{t('lng_labels_space_separated')}</label>
            <input
ref={labelsInputRef}
id="taskas-task-labels"
className="modal-input"
type="text"
value={labels}
onChange={(e) => setLabels(e.target.value)}
placeholder={t('lng_example_label1_label2')}
    />
    </div>

{
    tags.labels.length>0&&(
        <div className="dlg-tag-section">
            <div className="dlg-tag-title">{t('lng_popular_labels')}</div>
                <div className="dlg-tag-list">
                {
                    tags.labels.map((l) => (
                        <button
                            key={l.tag}
                            type="button"
                            className="dlg-tag-chip label"
                            onClick={() => insertLabel(l.tag)}
                        >
                {l.tag}
                    </button>
                        ))
}
</div>
    </div>
            )}
        </Modal>
        {showDatePicker&&(
            <TaskDateDialog
                mode="pick"
                taskTitle={text}
                initialDate={pickerInitialDate}
                onClose={() => setShowDatePicker(false)}
                onConfirm={(date) => {
                    setDueDate(toInputDate(date.year,date.month,date.day));
                    setHasDue(true);
                    setError(null);
                    setShowDatePicker(false);
                }}
            />
        )}
        </>
    );
};

export default AddEditTaskDialog;
