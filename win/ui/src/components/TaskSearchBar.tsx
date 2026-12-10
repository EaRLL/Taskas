// TaskSearchBar.tsx — поиск и кнопка добавления.
import React from 'react';
import {useTasks} from '../store/tasks';
import {t} from '../i18n';
import './task-search.css';

interface Props {
    onAdd: () => void;
    disabled?: boolean;
}

const TaskSearchBar: React.FC<Props>=({onAdd,disabled}) => {
    const {searchQuery,setSearchQuery}=useTasks();

    return (
        <div className="task-search">
            <button
                className="task-search-add"
                onClick={onAdd} disabled={disabled}
                title={t('lng_add_task')}
            >
                {t('lng_add_2')}
            </button>
            <input
                className="task-search-input"
                type="search"
                placeholder={t('lng_search')}
                aria-label={t('lng_search_tasks')}
                autoComplete="off"
                spellCheck={false}
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
            />
            {searchQuery&&(
                <button
                    className="task-search-clear"
                    onClick={() => setSearchQuery('')}
                    title={t('lng_clear_search')}
                    aria-label={t('lng_clear_search')}
                >
                    ×
                </button>
            )}
        </div>
    );
};

export default TaskSearchBar;
