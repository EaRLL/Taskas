import React,{useMemo} from 'react';
import {useTasks} from '../store/tasks';
import {monthNames} from '../lib/calendar';
import './calendar.css';

interface Props {
    year: number;
    onSelectMonth: (year: number,month: number) => void;
}

const CalendarYear: React.FC<Props>=({year,onSelectMonth}) => {
    const {tasks}=useTasks();

    const monthInfo=useMemo(() => {
        const arr=new Array<{total: number; hasRed: boolean; hasGreen: boolean}>(12);
        for(let i=0;i<12;i++) arr[i]={total: 0,hasRed: false,hasGreen: false};
        for(const t of tasks) {
            if(!t.hasDue||(t.due_year??0)!==year) continue;
            const m=t.due_month??0;
            if(m>=1&&m<=12) {
                arr[m-1].total++;
                if(t.state===2) arr[m-1].hasGreen=true;
                else arr[m-1].hasRed=true;
            }
        }
        return arr;
    },[tasks,year]);

    return (
        <div className="calendar-year">
        {
            monthNames().map((name,i) => {
                const info=monthInfo[i];
                return (
                    <div key={name} className="calendar-year-cell" onClick={() => onSelectMonth(year,i+1)}>
                        <div className="calendar-year-count">{info.total>0? info.total:''}</div>
                            <div className="calendar-year-name">{name}</div>
                                <div className="calendar-year-dots">
                                {info.hasRed&&<span className="dot red" />}
{info.hasGreen&&<span className="dot green"/>}
</div>
    </div>
                );
            })}
</div>
    );
};

export default CalendarYear;