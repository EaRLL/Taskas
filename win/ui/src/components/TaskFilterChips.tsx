import React,{useMemo} from 'react';
import {useTasks} from '../store/tasks';
import {todayYMD} from '../lib/calendar';
import {t} from '../i18n';

export type TaskFilterType='all'|'overdue'|'today'|'tomorrow'|'recent';

interface Props {
    activeFilter: TaskFilterType;
    onFilterChange: (filter: TaskFilterType) => void;
}

const TaskFilterChips: React.FC<Props>=({activeFilter,onFilterChange}) => {
    const {tasks}=useTasks();
    const today=todayYMD();

    const counts=useMemo(() => {
        let all=0,overdue=0,todayCnt=0,tomorrow=0;
        for(const t of tasks) {
            if(t.state===2) continue;
            all++;
            if(t.hasDue) {
                const due=Date.UTC(t.due_year!,t.due_month!-1,t.due_day!);
                const tday=Date.UTC(today.year,today.month-1,today.day);
                const diff=(due-tday)/86400000;
                if(diff<0) overdue++;
                else if(diff===0) todayCnt++;
                else if(diff===1) tomorrow++;
            }
        }
        return {all,overdue,today: todayCnt,tomorrow};
        // eslint-disable-next-line react-hooks/exhaustive-deps
    },[tasks,today.year,today.month,today.day]);

    return (
        <div className="task-filter-chips">
            <button
                className={`filter-chip ${activeFilter==='all'? 'active':''}`}
                onClick={() => onFilterChange('all')}
            >
                {t('lng_all',{count:counts.all})}
            </button>
            <button
                className={`filter-chip ${activeFilter==='overdue'? 'active':''}`}
                onClick={() => onFilterChange('overdue')}
            >
                {t('lng_overdue',{count:counts.overdue})}
            </button>
            <button
                className={`filter-chip ${activeFilter==='today'? 'active':''}`}
                onClick={() => onFilterChange('today')}
            >
                {t('lng_today_2',{count:counts.today})}
            </button>
            <button
                className={`filter-chip ${activeFilter==='tomorrow'? 'active':''}`}
                onClick={() => onFilterChange('tomorrow')}
            >
                {t('lng_tomorrow_2',{count:counts.tomorrow})}
            </button>
            <button
                className={`filter-chip ${activeFilter==='recent'? 'active':''}`}
                onClick={() => onFilterChange('recent')}
            >
                {t('lng_recent')}
            </button>
        </div>
    );
};

export default TaskFilterChips;
