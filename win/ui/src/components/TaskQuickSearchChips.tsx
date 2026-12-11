import React from 'react';
import {useTasks} from '../store/tasks';
import {t} from '../i18n';
import './task-search.css';

// Чипсы из настроек «Задачи → Быстрый поиск ключевых задач».
// Клик не создаёт отдельный фильтр, а подставляет токен в обычный поиск.
const TaskQuickSearchChips: React.FC=() => {
    const {quickSearch,setSearchQuery}=useTasks();
    const tokens=quickSearch.trim()
        ? [...new Set(quickSearch.trim().split(/\s+/).filter(Boolean))]
        : [];

    if(tokens.length===0) return null;

    return (
        <div className="task-quick-search" aria-label={t('lng_quick_search_key_tasks')}>
            {tokens.map((token) => {
                const kind=token.startsWith('#')? 'hashtag'
                    : token.startsWith('@')? 'label'
                    : '';
                return (
                    <button
                        key={token}
                        type="button"
                        className={`task-quick-search-chip${kind? ` ${kind}`:''}`}
                        onClick={() => setSearchQuery(token)}
                        title={`${t('lng_search_tasks')}: ${token}`}
                    >
                        {token}
                    </button>
                );
            })}
        </div>
    );
};

export default TaskQuickSearchChips;
