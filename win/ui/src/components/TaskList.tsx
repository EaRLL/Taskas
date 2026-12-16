import React,{useEffect,useMemo,useRef,useState} from 'react';
import {useTasks,taskMatchesQuery} from '../store/tasks';
import TaskRow from './TaskRow';
import TaskFilters,{TaskFilterType} from './TaskFilters';
import {t} from '../i18n';
import './task-row.css';

interface Props {
    onEditTask?: (id: string) => void;
    onRescheduleTask?: (id: string) => void;
    onSelectTag?: (tag: string) => void;
    disabled?: boolean;
    activeFilter: TaskFilterType;
    onFilterChange: (filter: TaskFilterType) => void;
}

const TaskList: React.FC<Props>=({onEditTask,onRescheduleTask,onSelectTag,disabled,activeFilter,onFilterChange}) => {
    const {tasks,loading,error,searchQuery,hideCompleted,toggleTask,updateTaskText,refresh}=useTasks();
    const parentRef=useRef<HTMLDivElement|null>(null);
    const [expandedCompleted,setExpandedCompleted]=useState(false);

    // После смены фильтра/поиска раскрытый список выполненных снова
    // сворачивается — иначе состояние «залипает» между фильтрами.
    useEffect(() => {
        setExpandedCompleted(false);
    },[searchQuery,activeFilter]);

    // «Сегодня/Завтра/Просрочено» должны пересчитываться после полуночи —
    // раз в минуту форсируем рендер (на длинной сессии иначе дата застывает).
    const [,setDayTick]=useState(0);
    useEffect(() => {
        const t=setInterval(() => setDayTick(v => v+1),60000);
        return () => clearInterval(t);
    },[]);

    const today=new Date();
    const todayY=today.getFullYear();
    const todayM=today.getMonth()+1;
    const todayD=today.getDate();

    const filteredAll=useMemo(() => {
        let filtered=tasks.filter((t) => taskMatchesQuery(t,searchQuery));

        if(activeFilter==='overdue') {
            filtered=filtered.filter(t => t.hasDue&&t.state!==2&&(
                (t.due_year!<todayY)||
                (t.due_year===todayY&&t.due_month!<todayM)||
                (t.due_year===todayY&&t.due_month===todayM&&t.due_day!<todayD)
            ));
        } else if(activeFilter==='today') {
            filtered=filtered.filter(t => t.hasDue&&t.state!==2&&
                t.due_year===todayY&&t.due_month===todayM&&t.due_day===todayD);
        } else if(activeFilter==='tomorrow') {
            const tomorrow=new Date(today);
            tomorrow.setDate(tomorrow.getDate()+1);
            filtered=filtered.filter(t => t.hasDue&&t.state!==2&&
                t.due_year===tomorrow.getFullYear()&&
                t.due_month===tomorrow.getMonth()+1&&
                t.due_day===tomorrow.getDate());
        }

        return filtered;
    },[tasks,searchQuery,activeFilter,todayY,todayM,todayD]);

    const visible=useMemo(() => {
        let result=filteredAll;
        if(activeFilter==='recent') {
            result=[...result].sort((a,b) => b.id.localeCompare(a.id));
        }

        if(!hideCompleted||expandedCompleted||searchQuery) {
            return {tasks: result,hiddenCompleted: 0};
        }
        const active=result.filter((t) => t.state!==2);
        const hidden=result.length-active.length;
        return {tasks: active,hiddenCompleted: hidden};
    },[filteredAll,hideCompleted,expandedCompleted,searchQuery,activeFilter]);

    const showHiddenMarker=visible.hiddenCompleted>0;

    return (
        <div className="task-list-wrapper" style={{display: 'flex',flexDirection: 'column',height: '100%'}
}>
    <TaskFilters
                activeFilter={activeFilter}
onFilterChange={onFilterChange}
showChips={false}
    />
    <div className="task-list" ref={parentRef} style={{flex: 1,minHeight: 0}}>
    {loading &&<div className="task-list-loading">{t('lng_loading')}</div>}
{error&&(
    <div className="task-list-error" role="alert">
        {error}
        <button className="task-list-retry" onClick={refresh} title={t('lng_reload_task_list')}>
            {t('lng_retry')}
        </button>
    </div>
)}
{
    !loading&&visible.tasks.length===0&&!showHiddenMarker&&!error&&(
        <div className="task-list-loading">
        {searchQuery ||activeFilter!=='all'? t('lng_nothing_found'):t('lng_no_tasks')
}
</div>
                )}

<div className="task-list-inner">
{
    visible.tasks.map((t) => (
        <TaskRow
                            key={t.id}
                            task={t}
                            onToggle={toggleTask}
                            onEdit={onEditTask}
                            onReschedule={onRescheduleTask}
                            onSelectTag={onSelectTag}
                            onUpdateText={updateTaskText}
                            disabled={disabled}
        />
                    ))
}
    </div>

{
    showHiddenMarker&&(
        <button
            type="button"
            className="task-hidden-row"
            onClick={() => setExpandedCompleted(true)}
            title={t('lng_show_completed')}
            aria-expanded={false}
        >
            {t('lng_completed_hidden',{count:visible.hiddenCompleted})}
        </button>
                )}
</div>
    </div>
    );
};

export default TaskList;
