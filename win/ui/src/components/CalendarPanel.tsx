import React,{useMemo,useState} from 'react';
import {
    YMD,
    todayYMD,
    MONTHS_RU,
    MONTHS_RU_GEN,
    WEEKDAYS_FULL_RU,
    dayOfWeek,
    daysInMonth,
} from '../lib/calendar';
import {useTasks} from '../store/tasks';
import CalendarDay from './CalendarDay';
import CalendarMonth from './CalendarMonth';
import CalendarYear from './CalendarYear';
import './calendar.css';

type Mode='month'|'day'|'year';

function pluralTasks(n: number): string {
    if(n%10===1&&n%100!==11) return `${n} задача`;
    if(n%10>=2&&n%10<=4&&(n%100<10||n%100>=20)) return `${n} задачи`;
    return `${n} задач`;
}

const CalendarPanel: React.FC<{
    disabled?: boolean;
    onAddTask?: (date: YMD) => void;
}>=({disabled,onAddTask}) => {
    const [mode,setMode]=useState<Mode>('month');
    const [date,setDate]=useState<YMD>(() => todayYMD());
    const {tasks}=useTasks();

    const dayCount=useMemo(() => tasks.filter((t) =>
        t.hasDue&&
        t.due_year===date.year&&
        t.due_month===date.month&&
        t.due_day===date.day
    ).length,[tasks,date.year,date.month,date.day]);

    const title=useMemo(() => {
        if(mode==='year') return String(date.year);
        if(mode==='month') return `${MONTHS_RU[date.month-1]} ${date.year}`;
        return `${date.day} ${MONTHS_RU_GEN[date.month-1]} ${date.year}`;
    },[mode,date]);

    const agendaTitle=`${date.day} ${MONTHS_RU_GEN[date.month-1]}, ${WEEKDAYS_FULL_RU[dayOfWeek(date.day,date.month,date.year)]}`;

    const shiftMonth=(delta: number) => {
        let m=date.month+delta;
        let y=date.year;
        while(m<1) {m+=12; y-=1;}
        while(m>12) {m-=12; y+=1;}
        const maxDay=daysInMonth(m,y);
        setDate({year: y,month: m,day: Math.min(date.day,maxDay)});
    };

    const shiftYear=(delta: number) => {
        const y=date.year+delta;
        const maxDay=daysInMonth(date.month,y);
        setDate({year: y,month: date.month,day: Math.min(date.day,maxDay)});
    };

    const shiftDay=(delta: number) => {
        const d=new Date(date.year,date.month-1,date.day+delta);
        setDate({year: d.getFullYear(),month: d.getMonth()+1,day: d.getDate()});
    };

    const shift=(delta: number) => {
        if(mode==='month') shiftMonth(delta);
        else if(mode==='day') shiftDay(delta);
        else shiftYear(delta);
    };

    const goToday=() => {
        setDate(todayYMD());
        if(mode==='year') setMode('month');
    };

    const toggleYear=() => {
        setMode(mode==='year'? 'month':'year');
    };

    const onWheel=(e: React.WheelEvent<HTMLDivElement>) => {
        if(e.deltaY===0) return;
        e.preventDefault();
        shift(e.deltaY>0? 1:-1);
    };

    return (
        <div className="calendar-panel">
            <div className="calendar-header">
                <div className="calendar-nav">
                    <button className="calendar-header-btn" onClick={() => shift(-1)}
                        title="Назад" aria-label="Назад">
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none"
                            stroke="currentColor" strokeWidth="2"
                            strokeLinecap="round" strokeLinejoin="round">
                            <polyline points="15 18 9 12 15 6"></polyline>
                        </svg>
                    </button>
                    <button className="calendar-title" onClick={toggleYear}
                        title={mode==='year'? 'К месяцу':'К выбору года'}>
                        {title}
                    </button>
                    <button className="calendar-header-btn" onClick={() => shift(1)}
                        title="Вперёд" aria-label="Вперёд">
                        <svg width="18" height="18" viewBox="0 0 24 24" fill="none"
                            stroke="currentColor" strokeWidth="2"
                            strokeLinecap="round" strokeLinejoin="round">
                            <polyline points="9 18 15 12 9 6"></polyline>
                        </svg>
                    </button>
                </div>

                <div className="calendar-actions">
                    <div className="calendar-mode-toggle" role="tablist" aria-label="Вид календаря">
                        <button role="tab" aria-selected={mode==='month'}
                            className={`calendar-mode-btn${mode==='month'? ' active':''}`}
                            onClick={() => setMode('month')}>Месяц</button>
                        <button role="tab" aria-selected={mode==='day'}
                            className={`calendar-mode-btn${mode==='day'? ' active':''}`}
                            onClick={() => setMode('day')}>День</button>
                    </div>
                    <button className="calendar-today-btn" onClick={goToday}>Сегодня</button>
                </div>
            </div>

            <div className={`calendar-content calendar-mode-${mode}`}>
                {mode==='month'&&(
                    <div className="calendar-month-layout">
                        <section className="calendar-surface calendar-month-card" onWheel={onWheel}>
                            <CalendarMonth
                                year={date.year}
                                month={date.month}
                                selectedDate={date}
                                onSelectDay={(d) => setDate(d)}
                            />
                        </section>
                        <aside className="calendar-surface calendar-agenda-card">
                            <header className="calendar-agenda-head">
                                <div className="calendar-agenda-heading">
                                    <div className="calendar-agenda-date">{agendaTitle}</div>
                                    <div className="calendar-agenda-sub">{MONTHS_RU[date.month-1]} {date.year}</div>
                                </div>
                                <div className="calendar-agenda-meta">
                                    <span className="calendar-agenda-count">
                                        {dayCount>0? pluralTasks(dayCount):'Нет задач'}
                                    </span>
                                    <button
                                        type="button"
                                        className="calendar-agenda-add"
                                        title="Добавить задачу на этот день"
                                        aria-label="Добавить задачу на этот день"
                                        onClick={() => onAddTask?.(date)}
                                        disabled={!onAddTask||disabled}
                                    >
                                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none"
                                            stroke="currentColor" strokeWidth="2.4"
                                            strokeLinecap="round">
                                            <line x1="12" y1="5" x2="12" y2="19"></line>
                                            <line x1="5" y1="12" x2="19" y2="12"></line>
                                        </svg>
                                    </button>
                                </div>
                            </header>
                            <div className="calendar-agenda-body">
                                <CalendarDay
                                    date={date}
                                    onDateChange={setDate}
                                    disabled={disabled}
                                    showMiniCalendar={false}
                                />
                            </div>
                        </aside>
                    </div>
                )}

                {mode==='day'&&(
                    <div className="calendar-day-layout">
                        <section className="calendar-surface calendar-day-card">
                            <header className="calendar-agenda-head">
                                <div className="calendar-agenda-heading">
                                    <div className="calendar-agenda-date">{agendaTitle}</div>
                                    <div className="calendar-agenda-sub">{MONTHS_RU[date.month-1]} {date.year}</div>
                                </div>
                                <div className="calendar-agenda-meta">
                                    <span className="calendar-agenda-count">
                                        {dayCount>0? pluralTasks(dayCount):'Нет задач'}
                                    </span>
                                    <button
                                        type="button"
                                        className="calendar-agenda-add"
                                        title="Добавить задачу на этот день"
                                        aria-label="Добавить задачу на этот день"
                                        onClick={() => onAddTask?.(date)}
                                        disabled={!onAddTask||disabled}
                                    >
                                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none"
                                            stroke="currentColor" strokeWidth="2.4"
                                            strokeLinecap="round">
                                            <line x1="12" y1="5" x2="12" y2="19"></line>
                                            <line x1="5" y1="12" x2="19" y2="12"></line>
                                        </svg>
                                    </button>
                                </div>
                            </header>
                            <div className="calendar-agenda-body">
                                <CalendarDay
                                    date={date}
                                    onDateChange={setDate}
                                    disabled={disabled}
                                    showMiniCalendar={false}
                                />
                            </div>
                        </section>
                    </div>
                )}

                {mode==='year'&&(
                    <CalendarYear
                        year={date.year}
                        onSelectMonth={(y,m) => {
                            setDate({year: y,month: m,day: 1});
                            setMode('month');
                        }}
                    />
                )}
            </div>
        </div>
    );
};

export default CalendarPanel;
