import React,{useMemo,useState} from 'react';
import {useTasks} from '../store/tasks';
import {todayYMD,weekdayShortNames} from '../lib/calendar';
import {t} from '../i18n';
import TaskFilterChips,{TaskFilterType} from './TaskFilterChips';
import './task-filters.css';

export type {TaskFilterType} from './TaskFilterChips';

interface Props {
    activeFilter: TaskFilterType;
    onFilterChange: (filter: TaskFilterType) => void;
    /** Чипы живут рядом с поиском, а не над неделей. */
    showChips?: boolean;
}

const TaskFilters: React.FC<Props>=({activeFilter,onFilterChange,showChips=true}) => {
    const {tasks}=useTasks();
    const today=todayYMD();
    const [expanded,setExpanded]=useState(false);

    const calendarInfo=useMemo(() => {
        const map=new Map<string,{hasRed: boolean; hasGreen: boolean}>();
        for(const t of tasks) {
            if(!t.hasDue) continue;
            const y=t.due_year,m=t.due_month,d=t.due_day;
            if(!y||!m||!d) continue;
            const key=`${y}-${m}-${d}`;
            const cur=map.get(key)||{hasRed: false,hasGreen: false};
            if(t.state===2) cur.hasGreen=true;
            else cur.hasRed=true;
            map.set(key,cur);
        }
        return map;
    },[tasks]);

    const weeks=useMemo(() => {
        const todayDate=new Date(today.year,today.month-1,today.day);
        const dow=(todayDate.getDay()+6)%7;
        const monday=new Date(todayDate);
        monday.setDate(todayDate.getDate()-dow);

        const res: {
            isCurrentWeek: boolean;
            days: {date: Date; isToday: boolean; info?: {hasRed: boolean; hasGreen: boolean}}[];
        }[]=[];

        const numWeeks=expanded? 3:1;
        const startW=expanded? -1:0;

        for(let w=startW;w<startW+numWeeks;w++) {
            const days: typeof res[0]['days']=[];
            for(let d=0;d<7;d++) {
                const cellDate=new Date(monday);
                cellDate.setDate(monday.getDate()+w*7+d);
                const y=cellDate.getFullYear();
                const m=cellDate.getMonth()+1;
                const day=cellDate.getDate();
                days.push({
                    date: cellDate,
                    isToday: y===today.year&&m===today.month&&day===today.day,
                    info: calendarInfo.get(`${y}-${m}-${day}`),
                });
            }
            res.push({isCurrentWeek: w===0,days});
        }
        return res;
    },[today,calendarInfo,expanded]);

    return (
        <div className="task-filters-container">
        {showChips&&(
            <TaskFilterChips activeFilter={activeFilter} onFilterChange={onFilterChange} />
        )}

    <div className={`calendar-wrap ${expanded? 'expanded':''}`}>
        <div className="calendar-body">
            <div className="calendar-week-header">
            {weekdayShortNames().map((w) => <div key={w}>{w}</div>)}
                </div>
{
    weeks.map((week,wIdx) => (
        <div
                            key={wIdx}
                            className={`calendar-week-row ${!week.isCurrentWeek? 'out-week':''}`}
                        >
{
    week.days.map((day,dIdx) => (
        <div
                                    key={dIdx}
                                    className={`calendar-day-cell ${day.isToday? 'today':''}`}
    >
    <span className="day-num">{day.date.getDate()}</span>
{
    day.info&&(
        <div className="day-dots">
        {day.info.hasRed&&<span className="dot red" />}
    {day.info.hasGreen&&<span className="dot green"/>}
    </div>
                                    )
}
</div>
                            ))}
</div>
                    ))}
</div>
    <button
className={`calendar-toggle ${expanded? 'expanded':''}`}
onClick={() => setExpanded(!expanded)}
title={expanded? t('lng_collapse_calendar'): t('lng_expand_calendar')}
    >
    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
        <rect x="3" y="4" width="18" height="18" rx="2" ry="2"></rect>
            <line x1="16" y1="2" x2="16" y2="6"></line>
                <line x1="8" y1="2" x2="8" y2="6"></line>
                    <line x1="3" y1="10" x2="21" y2="10"></line>
                        </svg>
                        </button>
                        </div>
                        </div>
    );
};

export default TaskFilters;