import React,{useEffect,useMemo,useState} from 'react';
import {useTasks} from '../store/tasks';
import {YMD,todayYMD,weekdayShortNames} from '../lib/calendar';
import './mini-calendar.css';

interface Props {
    selectedDate: YMD;
    onSelectDate: (d: YMD) => void;
}

const MiniCalendar: React.FC<Props>=({selectedDate,onSelectDate}) => {
    const {tasks}=useTasks();
    const today=todayYMD();

    // После полуночи подсветка «сегодня» должна сдвигаться сама.
    const [,setDayTick]=useState(0);
    useEffect(() => {
        const t=setInterval(() => setDayTick(v => v+1),60000);
        return () => clearInterval(t);
    },[]);

    // Информация о задачах на день (для точек)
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

    // Генерируем 3 недели: вокруг даты selectedDate
    const weeks=useMemo(() => {
        const selDate=new Date(selectedDate.year,selectedDate.month-1,selectedDate.day);
        const dow=(selDate.getDay()+6)%7;
        const monday=new Date(selDate);
        monday.setDate(selDate.getDate()-dow);

        const res: {isCurrentWeek: boolean; days: {date: Date; isSelected: boolean; isToday: boolean; info?: {hasRed: boolean; hasGreen: boolean}}[]}[]=[];

        for(let w=-1;w<=1;w++) {
            const days: typeof res[0]['days']=[];
            for(let d=0;d<7;d++) {
                const cellDate=new Date(monday);
                cellDate.setDate(monday.getDate()+w*7+d);
                const y=cellDate.getFullYear();
                const m=cellDate.getMonth()+1;
                const day=cellDate.getDate();
                days.push({
                    date: cellDate,
                    isSelected: y===selectedDate.year&&m===selectedDate.month&&day===selectedDate.day,
                    isToday: y===today.year&&m===today.month&&day===today.day,
                    info: calendarInfo.get(`${y}-${m}-${day}`),
                });
            }
            res.push({isCurrentWeek: w===0,days});
        }
        return res;
    },[selectedDate,today,calendarInfo]);

    return (
        <div className="mini-calendar">
        <div className="mini-calendar-week-header">
        {weekdayShortNames().map((w) => <div key={w}>{w}</div>)}
            </div>
    {
        weeks.map((week,wIdx) => (
            <div
                    key={wIdx}
                    className={`mini-calendar-week ${!week.isCurrentWeek? 'out-week':''}`}
                >
    {
        week.days.map((day,dIdx) => {
            const cls=['mini-calendar-day'];
            if(day.isToday) cls.push('today');
            if(day.isSelected) cls.push('selected');
            return (
                <div
                                key={dIdx}
            className={cls.join(' ')}
            onClick={() => onSelectDate({
                year: day.date.getFullYear(),
                month: day.date.getMonth()+1,
                day: day.date.getDate(),
            })}
                            >
    <span className="mini-day-num">{day.date.getDate()}</span>
{
    day.info&&(
        <div className="mini-day-dots">
        {day.info.hasRed&&<span className="dot red" />}
    {day.info.hasGreen&&<span className="dot green"/>}
    </div>
                                )
}
</div>
                        );
                    })}
</div>
            ))}
</div>
    );
};

export default MiniCalendar;