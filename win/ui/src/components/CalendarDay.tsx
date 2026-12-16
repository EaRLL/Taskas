import React from 'react';
import {useTasks} from '../store/tasks';
import TaskRow from './TaskRow';
import MiniCalendar from './MiniCalendar';
import {YMD} from '../lib/calendar';
import {t} from '../i18n';
import './task-row.css';
import './calendar.css';

interface Props {
    date: YMD;
    onDateChange: (d: YMD) => void;
    /** Синхронизация: правка и открытие задач запрещены. */
    disabled?: boolean;
    /** Открыть окно переноса срока по клику на дату в строке. */
    onRescheduleTask?: (id: string) => void;
    /** В двухпанельном календаре мини-календарь не нужен. */
    showMiniCalendar?: boolean;
}

const CalendarDay: React.FC<Props>=({date,onDateChange,disabled,showMiniCalendar,onRescheduleTask}) => {
    const {tasks,toggleTask,updateTaskText}=useTasks();

    const onEdit=(id: string) => {
        if(disabled) return;
        const w=window as unknown as {__taskas_openEditTask?: (id: string) => void};
        if(w.__taskas_openEditTask) w.__taskas_openEditTask(id);
    };

    const filtered=tasks.filter(
        (t) =>
            t.hasDue&&
            t.due_year===date.year&&
            t.due_month===date.month&&
            t.due_day===date.day
    );

    return (
        <div className="calendar-day-wrapper" style={{display: 'flex',flexDirection: 'column',height: '100%'}
}>
    {showMiniCalendar!==false&&<MiniCalendar selectedDate={date} onSelectDate={onDateChange}/>}
        <div className="calendar-day-list">
            {
                filtered.length===0? (
                    <div className="calendar-day-empty">{t('lng_no_tasks_day')}</div>
                ) : (
    filtered.map((t) => (
        <TaskRow
                            key={t.id}
                            task={t}
                            onToggle={toggleTask}
                            onEdit={onEdit}
                            onReschedule={onRescheduleTask}
                            onUpdateText={updateTaskText}
                            disabled={disabled}
        />
                    ))
                )}
</div>
    </div>
    );
};

export default CalendarDay;
