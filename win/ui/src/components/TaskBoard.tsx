import React,{useEffect,useMemo,useState} from 'react';
import {Task} from '../ipc/types';
import {useTasks,taskMatchesQuery} from '../store/tasks';
import {todayYMD,type YMD} from '../lib/calendar';
import {t,useLanguageVersion} from '../i18n';
import TaskRow from './TaskRow';
import type {TaskFilterType} from './TaskFilterChips';
import {
    type BoardColumnKey,
    type BoardColumns,
    type BoardFixedWidth,
    type CustomBoardColumn,
} from '../lib/taskDisplay';
import './task-board.css';

type BoardTasks=Record<BoardColumnKey,Task[]>;

const DAY_MS=86400000;

function dueDayNumber(task: Task): number|null {
    if(!task.hasDue) return null;
    const y=task.due_year??0,m=task.due_month??0,d=task.due_day??0;
    if(y<=0||m<=0||d<=0) return null;
    return Date.UTC(y,m-1,d)/DAY_MS;
}

function nextDay(y: YMD): YMD {
    const d=new Date(y.year,y.month-1,y.day+1);
    return {year: d.getFullYear(),month: d.getMonth()+1,day: d.getDate()};
}

function sortBoardList(list: Task[],recent: boolean): void {
    list.sort((a,b) => {
        // Важные задачи всегда выше обычных, но без текстовых
        // разделителей внутри колонки.
        const ia=a.state===0? 0:1;
        const ib=b.state===0? 0:1;
        if(ia!==ib) return ia-ib;
        if(recent) return b.id.localeCompare(a.id);
        const da=dueDayNumber(a);
        const db=dueDayNumber(b);
        const va=da===null? Number.MAX_SAFE_INTEGER:da;
        const vb=db===null? Number.MAX_SAFE_INTEGER:db;
        return va-vb;
    });
}

interface Props {
    activeFilter: TaskFilterType;
    onEditTask?: (id: string) => void;
    onRescheduleTask?: (id: string) => void;
    onSelectTag?: (tag: string) => void;
    onAddTask?: (date: YMD|null) => void;
    boardColumns: BoardColumns;
    customColumns: CustomBoardColumn[];
    boardFixedWidth: BoardFixedWidth;
    disabled?: boolean;
}

const TaskBoard: React.FC<Props>=({activeFilter,onEditTask,onRescheduleTask,onSelectTag,onAddTask,boardColumns,customColumns,boardFixedWidth,disabled}) => {
    const {tasks,loading,error,searchQuery,toggleTask,updateTaskText,refresh}=useTasks();
    useLanguageVersion();
    const [,setDayTick]=useState(0);

    useEffect(() => {
        // Как и в списке: после полуночи задачи должны переехать в новые
        // колонки, не дожидаясь перезапуска окна.
        const id=window.setInterval(() => setDayTick(v => v+1),60000);
        return () => window.clearInterval(id);
    },[]);

    const today=todayYMD();
    const tomorrow=nextDay(today);
    const todayDay=Date.UTC(today.year,today.month-1,today.day)/DAY_MS;

    const {grouped,customGrouped}=useMemo(() => {
        const out: BoardTasks={
            overdue: [],
            today: [],
            tomorrow: [],
            later: [],
            none: [],
        };
        const customOut: Record<string,Task[]>={};
        for(const column of customColumns) customOut[column.id]=[];

        const filterColumn=activeFilter==='overdue'? 'overdue'
            : activeFilter==='today'? 'today'
            : activeFilter==='tomorrow'? 'tomorrow'
            : null;
        const recent=activeFilter==='recent';

        for(const task of tasks) {
            if(task.state===2) continue;
            if(!taskMatchesQuery(task,searchQuery)) continue;

            const day=dueDayNumber(task);
            let column: BoardColumnKey;
            if(day===null) {
                column='none';
            } else {
                const diff=day-todayDay;
                if(diff<0) column='overdue';
                else if(diff===0) column='today';
                else if(diff===1) column='tomorrow';
                else column='later';
            }
            if(filterColumn&&column!==filterColumn) continue;
            out[column].push(task);
            for(const custom of customColumns) {
                // Поиск по всем открытым задачам: '#' и текст ищутся в тексте
                // задачи, '@' — в метках (та же семантика, что у поиска).
                if(taskMatchesQuery(task,custom.query)) customOut[custom.id].push(task);
            }
        }

        for(const column of Object.keys(out) as BoardColumnKey[]) sortBoardList(out[column],recent);
        for(const column of customColumns) sortBoardList(customOut[column.id],recent);
        return {grouped: out,customGrouped: customOut};
    },[tasks,searchQuery,activeFilter,today.year,today.month,today.day,todayDay,customColumns]);

    if(loading) {
        return (
            <div className="task-board-wrap">
                <div className="task-board-state">{t('lng_loading')}</div>
            </div>
        );
    }

    if(error) {
        return (
            <div className="task-board-wrap">
                <div className="task-board-state error" role="alert">
                    {error}
                    <button className="task-list-retry" onClick={refresh} title={t('lng_reload_task_list')}>
                        {t('lng_retry')}
                    </button>
                </div>
            </div>
        );
    }

    const columns: {key: BoardColumnKey; title: string; addDate: YMD|null}[]=[
        {key: 'overdue',title: t('lng_board_overdue'),addDate: null},
        {key: 'today',title: t('lng_today'),addDate: today},
        {key: 'tomorrow',title: t('lng_tomorrow'),addDate: tomorrow},
        {key: 'later',title: t('lng_board_later'),addDate: null},
        {key: 'none',title: t('lng_board_none'),addDate: null},
    ];
    const visibleColumns=columns.filter((column) => boardColumns[column.key]);
    const totalColumns=visibleColumns.length+customColumns.length;
    if(totalColumns===0) return null;
    const gridStyle: React.CSSProperties=boardFixedWidth.enabled
        ? {gridTemplateColumns: `repeat(${totalColumns}, ${boardFixedWidth.width}px)`,justifyContent: 'start'}
        : {gridTemplateColumns: `repeat(${totalColumns}, minmax(190px, 1fr))`};

    return (
        <div className="task-board-wrap">
            <div
                className="task-board"
                role="list"
                aria-label={t('lng_tasks')}
                style={gridStyle}
                data-fixed-width={boardFixedWidth.enabled? 'true':'false'}
            >
                {visibleColumns.map((column) => {
                    const list=grouped[column.key];
                    const dueMode=column.key==='overdue'||column.key==='later'? 'footer':'none';
                    return (
                        <section
                            key={column.key}
                            className={`task-board-column tone-${column.key}`}
                            role="listitem"
                            aria-label={column.title}
                        >
                            <div className="task-board-col-head">
                                <span className="task-board-col-dot" aria-hidden="true" />
                                <span className="task-board-col-title">{column.title}</span>
                                <span className="task-board-col-count">{list.length}</span>
                                {onAddTask&&(
                                    <button
                                        type="button"
                                        className="task-board-col-add"
                                        disabled={disabled}
                                        title={`${t('lng_add_task')}: ${column.title}`}
                                        aria-label={`${t('lng_add_task')}: ${column.title}`}
                                        onClick={() => onAddTask(column.addDate)}
                                    >
                                        <svg width="14" height="14" viewBox="0 0 24 24" fill="none"
                                            stroke="currentColor" strokeWidth="2" strokeLinecap="round" aria-hidden="true">
                                            <path d="M12 5v14M5 12h14" />
                                        </svg>
                                    </button>
                                )}
                            </div>
                            <div className="task-board-cards">
                                {list.length===0&&(
                                    <div className="task-board-empty">{t('lng_no_tasks_2')}</div>
                                )}
                                {list.map((task) => (
                                    <TaskRow
                                        key={task.id}
                                        task={task}
                                        onToggle={toggleTask}
                                        onEdit={onEditTask}
                                        onReschedule={onRescheduleTask}
                                        onSelectTag={onSelectTag}
                                        onUpdateText={updateTaskText}
                                        disabled={disabled}
                                        dueMode={dueMode}
                                    />
                                ))}
                            </div>
                        </section>
                    );
                })}
                {customColumns.map((column) => {
                    const list=customGrouped[column.id]??[];
                    return (
                        <section
                            key={`custom-${column.id}`}
                            className="task-board-column task-board-column-custom"
                            role="listitem"
                            aria-label={column.query}
                            style={{'--board-accent': column.color} as React.CSSProperties}
                        >
                            <div className="task-board-col-head">
                                <span className="task-board-col-dot" aria-hidden="true" />
                                <span className="task-board-col-title" title={column.query}>{column.query}</span>
                                <span className="task-board-col-count">{list.length}</span>
                            </div>
                            <div className="task-board-cards">
                                {list.length===0&&(
                                    <div className="task-board-empty">{t('lng_no_tasks_2')}</div>
                                )}
                                {list.map((task) => (
                                    <TaskRow
                                        key={task.id}
                                        task={task}
                                        onToggle={toggleTask}
                                        onEdit={onEditTask}
                                        onReschedule={onRescheduleTask}
                                        onSelectTag={onSelectTag}
                                        onUpdateText={updateTaskText}
                                        disabled={disabled}
                                        dueMode="footer"
                                    />
                                ))}
                            </div>
                        </section>
                    );
                })}
            </div>
        </div>
    );
};

export default TaskBoard;
