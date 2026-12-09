import React,{useEffect,useMemo,useRef,useState} from 'react';
import Modal from './Modal';
import {Task,TaskPriority,TagCountPayload,isTAGS_FOR_DIALOG} from '../../ipc/types';
import {sendMessage,onMessage} from '../../ipc';
import {useTasks} from '../../store/tasks';
import {makeTaskId} from '../../lib/makeTaskId';
import {daysInMonth} from '../../lib/calendar';
import './dialogs.css';

interface Props {
    initial: Task|null;
    /** Для создания из календаря: сразу выставить этот срок. */
    initialDueDate?: {year: number; month: number; day: number}|null;
    onClose: () => void;
    /** SAFE-01: данные задач не загружены — только чтение. */
    readOnly?: boolean;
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
    [-1]: 'без приоритета',
    0: 'информационный',
    1: 'важный',
    2: 'срочный',
    3: 'средний',
    4: 'низкий',
};

function priorityAriaLabel(v: TaskPriority): string {
    return `Приоритет: ${PRIORITY_LABELS[v]??v}`;
}

const AddEditTaskDialog: React.FC<Props>=({initial,initialDueDate,onClose,readOnly=false}) => {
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

    const textareaRef=useRef<HTMLTextAreaElement|null>(null);
    const labelsInputRef=useRef<HTMLInputElement|null>(null);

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
        // SAFE-01: запись заблокирована, пока локальные данные не загружены.
        if(readOnly) {
            setError('Данные задач не загружены — запись заблокирована.');
            return;
        }
        const trimmed=text.trim();
        if(!trimmed) {
            setError('Текст задачи пуст.');
            return;
        }
        let parsedDate: {y: number; m: number; d: number}|null=null;
        if(hasDue) {
            parsedDate=parseInputDate(dueDate);
            if(!parsedDate) {
                setError(dueDate
                    ? 'Некорректная дата. Укажите существующую дату в формате ГГГГ-ММ-ДД.'
                    : 'Укажите срок (или снимите галочку).');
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

        const t: Task={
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
            t.due_year=parsedDate.y;
            t.due_month=parsedDate.m;
            t.due_day=parsedDate.d;
        }

        saveTask(t);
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
        if(!initial||readOnly) return;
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

    return (
        <Modal
            title={isEdit? 'Редактирование задачи': 'Новая задача'}
    onClose={onClose}
    footer={
                <>
    {
        isEdit&&(
            <button className={`modal-btn danger${confirmDelete? ' confirm':''}`}
                onClick={handleDelete}
                disabled={readOnly}
                title={readOnly? 'Данные задач не загружены — запись заблокирована':undefined}>
                {confirmDelete? 'Точно удалить?':'Удалить'}
                </button>
                    )}
<button className="modal-btn" onClick={onClose}>Отмена</button>
    <button className="modal-btn primary" onClick={handleSave}
        disabled={readOnly}
        title={readOnly? 'Данные задач не загружены — запись заблокирована':undefined}>
    {isEdit? 'Сохранить': 'Добавить'}
        </button>
        </>
            }
        >
            <fieldset className="dlg-readonly" disabled={readOnly}>
            {readOnly&&(
                <div className="modal-error" role="alert">
                    Данные задач не загружены — добавление и изменение заблокированы.
                    Устраните причину и перезапустите приложение.
                </div>
            )}
    <div className="modal-field">
        <textarea
                    ref={textareaRef}
className="modal-textarea"
value={text}
onChange={(e) => {setText(e.target.value); setError(null);}}
placeholder="Текст задачи..."
aria-label="Текст задачи"
rows={4}
    />
{error &&<div className="modal-error" role="alert">{error}</div>}
</div>

{
    tags.hashtags.length>0&&(
        <div className="dlg-tag-section">
            <div className="dlg-tag-title">Популярные хештеги: </div>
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
    <label className="modal-label">Приоритет: </label>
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
Важно
    </label>
    </div>

    <div className="modal-field-row">
        <label className="modal-checkbox">
            <input type="checkbox" checked={hasDue} onChange={(e) => setHasDue(e.target.checked)} />
                    Указать срок
    </label>
    <input
className="modal-input"
type="date"
aria-label="Срок задачи"
value={dueDate}
onChange={(e) => setDueDate(e.target.value)}
disabled={!hasDue}
style={{width: 150,marginLeft: 10,padding: '3px 8px',height: 30}}
                />
    </div>

    <div className="modal-field">
        <label className="modal-label" htmlFor="taskas-task-labels">Метки (через пробел): </label>
            <input
ref={labelsInputRef}
id="taskas-task-labels"
className="modal-input"
type="text"
value={labels}
onChange={(e) => setLabels(e.target.value)}
placeholder="Например: метка1 метка2"
    />
    </div>

{
    tags.labels.length>0&&(
        <div className="dlg-tag-section">
            <div className="dlg-tag-title">Популярные метки: </div>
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
            </fieldset>
</Modal>
    );
};

export default AddEditTaskDialog;