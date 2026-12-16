import React,{useMemo,useState} from 'react';
import Modal from './Modal';
import {
    addDaysYMD,
    compareYMD,
    formatDayMonthYear,
    formatDayShortMonth,
    monthCalendarCells,
    monthNames,
    sameYMD,
    todayYMD,
    weekdayShortNames,
    type YMD,
} from '../../lib/calendar';
import {t,useLanguageVersion} from '../../i18n';
import './task-date-dialog.css';

export type TaskDateDialogMode='move'|'pick';

interface Props {
    mode: TaskDateDialogMode;
    /** Текст задачи для карточки-сводки; пустой — «Новая задача». */
    taskTitle?: string;
    /** Текущая дата (для переноса — срок задачи, для выбора — уже выбранный срок). */
    initialDate?: YMD|null;
    onClose: () => void;
    onConfirm: (date: YMD) => void;
}

const QUICK_OFFSETS=[0,1,7,14];

function targetColumnFor(date: YMD): string {
    const today=todayYMD();
    const tomorrow=addDaysYMD(today,1);
    if(compareYMD(date,today)<0) return t('lng_board_overdue');
    if(compareYMD(date,today)===0) return t('lng_today');
    if(compareYMD(date,tomorrow)===0) return t('lng_tomorrow');
    return t('lng_board_later');
}

function CalendarGlyph() {
    return (
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.4"
            strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <rect x="2.4" y="3.4" width="11.2" height="10.2" rx="1.8" />
            <path d="M5.5 2v2.6M10.5 2v2.6M2.4 6.6h11.2" />
        </svg>
    );
}

function Arrow({dir}: {dir: 'prev'|'next'}) {
    return (
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.6"
            strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            {dir==='prev'
                ? <path d="M10 3.5 5.5 8l4.5 4.5" />
                : <path d="m6 3.5 4.5 4.5L6 12.5" />}
        </svg>
    );
}

const TaskDateDialog: React.FC<Props>=({mode,taskTitle,initialDate,onClose,onConfirm}) => {
    useLanguageVersion();
    const today=todayYMD();
    const [selected,setSelected]=useState<YMD>(initialDate ?? today);
    const [view,setView]=useState<{year: number; month: number}>(() => {
        const start=initialDate ?? today;
        return {year: start.year,month: start.month};
    });

    const cells=useMemo(
        () => monthCalendarCells(view.year,view.month),
        [view.year,view.month]
    );
    const quickDates=useMemo(
        () => QUICK_OFFSETS.map((offset) => addDaysYMD(today,offset)),
        [today.year,today.month,today.day]
    );
    const weekdays=weekdayShortNames();
    const monthTitle=`${monthNames()[view.month-1]} ${view.year}`;
    const targetColumn=targetColumnFor(selected);
    const summaryTitle=taskTitle?.trim()? taskTitle.trim():t('lng_new_task');

    const isMove=mode==='move';
    const kicker=isMove? t('lng_move_task'):t('lng_task_due_date');
    const question=isMove? t('lng_move_task_question'):t('lng_due_date_question');
    const actionLabel=isMove? t('lng_move_task_action'):t('lng_select_date');
    const hint=isMove? t('lng_move_task_hint'):t('lng_due_date_pick_hint');

    const pickDate=(date: YMD) => {
        setSelected(date);
        if(date.year!==view.year||date.month!==view.month) {
            setView({year: date.year,month: date.month});
        }
    };

    const shiftMonth=(delta: number) => {
        let year=view.year;
        let month=view.month+delta;
        if(month<1) { month=12; year--; }
        else if(month>12) { month=1; year++; }
        if(year<1900||year>9999) return;
        setView({year,month});
    };

    return (
        <Modal
            title={kicker}
            className="task-date-modal"
            onClose={onClose}
            footer={
                <div className="task-date-footer">
                    <div className="task-date-hint">{hint}</div>
                    <div className="task-date-actions">
                        <button type="button" className="modal-btn" onClick={onClose}>
                            {t('lng_cancel')}
                        </button>
                        <button
                            type="button"
                            className="modal-btn primary"
                            onClick={() => onConfirm(selected)}
                        >
                            {actionLabel}
                        </button>
                    </div>
                </div>
            }
        >
            <div className="task-date-question">{question}</div>

            <div className="task-date-task">
                <span className="task-date-task-icon"><CalendarGlyph /></span>
                <span className="task-date-task-text">
                    <b title={summaryTitle}>{summaryTitle}</b>
                    <span className="task-date-task-target">
                        {' · '}{t('lng_to_column',{column: targetColumn})}
                    </span>
                </span>
            </div>

            <div className="task-date-cal-head">
                <span className="task-date-cal-title">{monthTitle}</span>
                <div className="task-date-cal-nav">
                    <button
                        type="button"
                        title={t('lng_previous_month')}
                        aria-label={t('lng_previous_month')}
                        onClick={() => shiftMonth(-1)}
                    >
                        <Arrow dir="prev" />
                    </button>
                    <button
                        type="button"
                        title={t('lng_next_month')}
                        aria-label={t('lng_next_month')}
                        onClick={() => shiftMonth(1)}
                    >
                        <Arrow dir="next" />
                    </button>
                </div>
            </div>

            <div className="task-date-dow" aria-hidden="true">
                {weekdays.map((name,idx) => <span key={idx}>{name}</span>)}
            </div>

            <div className="task-date-grid" role="group" aria-label={monthTitle}>
                {cells.map(({date,outside}) => {
                    const selectedDay=sameYMD(date,selected);
                    const todayDay=sameYMD(date,today);
                    const cls=['task-date-day'];
                    if(outside) cls.push('other');
                    if(todayDay) cls.push('today');
                    if(selectedDay) cls.push('selected');
                    return (
                        <button
                            key={`${date.year}-${date.month}-${date.day}`}
                            type="button"
                            className={cls.join(' ')}
                            aria-label={formatDayMonthYear(date.year,date.month,date.day)}
                            aria-pressed={selectedDay}
                            onClick={() => pickDate(date)}
                        >
                            {date.day}
                        </button>
                    );
                })}
            </div>

            <div className="task-date-quick">
                {quickDates.map((date,idx) => {
                    const active=sameYMD(date,selected);
                    const full=formatDayMonthYear(date.year,date.month,date.day);
                    const relative=idx===0? t('lng_today'):idx===1? t('lng_tomorrow'):'';
                    const title=relative? `${relative} — ${full}`:full;
                    return (
                        <button
                            key={`${date.year}-${date.month}-${date.day}`}
                            type="button"
                            className={`task-date-quick-chip${active? ' active':''}`}
                            aria-pressed={active}
                            title={title}
                            onClick={() => pickDate(date)}
                        >
                            {formatDayShortMonth(date.year,date.month,date.day)}
                        </button>
                    );
                })}
            </div>
        </Modal>
    );
};

export default TaskDateDialog;
