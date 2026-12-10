import React,{useMemo} from 'react';
import {useTasks} from '../store/tasks';
import {YMD,dayOfWeek,daysInMonth,todayYMD,weekdayShortNames} from '../lib/calendar';
import './calendar.css';

interface Props {
    year: number;
    month: number;
    onSelectDay: (d: YMD) => void;
    selectedDate?: YMD;
}

const CalendarMonth: React.FC<Props>=({year,month,onSelectDay,selectedDate}) => {
    const {tasks}=useTasks();
    const today=todayYMD();

    const infoMap=useMemo(() => {
        const m=new Map<string,{total: number; hasRed: boolean; hasGreen: boolean}>();
        for(const t of tasks) {
            if(!t.hasDue) continue;
            const y=t.due_year??0,mo=t.due_month??0,d=t.due_day??0;
            if(y<=0||mo<=0||d<=0) continue;
            const key=`${y}-${mo}-${d}`;
            const cur=m.get(key)||{total: 0,hasRed: false,hasGreen: false};
            cur.total++;
            if(t.state===2) cur.hasGreen=true;
            else cur.hasRed=true;
            m.set(key,cur);
        }
        return m;
    },[tasks]);

    const getInfo=(y: number,m: number,d: number) => infoMap.get(`${y}-${m}-${d}`);

    const firstDayW=dayOfWeek(1,month,year);
    let prevM=month-1,prevY=year;
    if(prevM<1) {prevM=12; prevY--;}
    const prevMdays=daysInMonth(prevM,prevY);
    const currMdays=daysInMonth(month,year);
    let nextM=month+1,nextY=year;
    if(nextM>12) {nextM=1; nextY++;}

    const cells: React.ReactNode[]=[];
    for(let r=0;r<6;r++) {
        for(let c=0;c<7;c++) {
            const cellIdx=r*7+c;
            const dayNum=cellIdx-firstDayW+1;
            const isCurrent=dayNum>=1&&dayNum<=currMdays;
            const isToday=isCurrent&&dayNum===today.day&&month===today.month&&year===today.year;

            let drawDay=dayNum;
            let targetY=year,targetM=month,targetD=dayNum;
            if(!isCurrent) {
                if(dayNum<1) {drawDay=prevMdays+dayNum; targetY=prevY; targetM=prevM; targetD=drawDay;}
                else {drawDay=dayNum-currMdays; targetY=nextY; targetM=nextM; targetD=drawDay;}
            }
            const info=getInfo(targetY,targetM,targetD);

            const cls=['calendar-month-cell'];
            if(!isCurrent) cls.push('out');
            if(isToday) cls.push('today');
            if(selectedDate&&
                selectedDate.year===targetY&&
                selectedDate.month===targetM&&
                selectedDate.day===targetD) {
                cls.push('selected');
            }

            cells.push(
                <div key={cellIdx} className={cls.join(' ')} onClick={() => onSelectDay({year: targetY,month: targetM,day: targetD})}>
                {info &&info.total>0&&(
                        <div className="calendar-month-count">{info.total}</div>
                    )}
<div className="calendar-month-num">{drawDay}</div>
{
    info&&(info.hasRed||info.hasGreen)&&(
        <div className="calendar-month-dots">
        {info.hasRed&&<span className="dot red" />}
    {info.hasGreen&&<span className="dot green"/>}
    </div>
                    )
}
</div>
            );
        }
    }

return (
    <div className="calendar-month">
    <div className="calendar-month-head">
    {weekdayShortNames().map((w) => (<div key={w}>{w}</div>))}
        </div>
        <div className="calendar-month-grid">{cells}</div>
            </div>
    );
};

export default CalendarMonth;