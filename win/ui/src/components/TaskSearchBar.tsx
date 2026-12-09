// TaskSearchBar.tsx — поиск и кнопка добавления.
import React from 'react';
import {useTasks} from '../store/tasks';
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
                title="Добавить задачу"
            >
                + Добавить
            </button>
            <input
                className="task-search-input"
                type="search"
                placeholder="Поиск ..."
                aria-label="Поиск задач"
                autoComplete="off"
                spellCheck={false}
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
            />
            {searchQuery&&(
                <button
                    className="task-search-clear"
                    onClick={() => setSearchQuery('')}
                    title="Сбросить поиск"
                    aria-label="Сбросить поиск"
                >
                    ×
                </button>
            )}
        </div>
    );
};

export default TaskSearchBar;
