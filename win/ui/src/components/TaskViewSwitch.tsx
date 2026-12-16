import React from 'react';
import {t} from '../i18n';
import './task-view-switch.css';

export type TaskView='list'|'board';

interface Props {
    view: TaskView;
    onChange: (view: TaskView) => void;
    disabled?: boolean;
}

const ICONS: Record<TaskView,React.ReactNode> = {
    list: (
        <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" aria-hidden="true">
            <path d="M4 5.5h12M4 10h12M4 14.5h12" />
        </svg>
    ),
    board: (
        <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <rect x="3" y="3.5" width="4" height="13" rx="1.2" />
            <rect x="8" y="3.5" width="4" height="9" rx="1.2" />
            <rect x="13" y="3.5" width="4" height="11" rx="1.2" />
        </svg>
    ),
};

// Переключатель представления задач
const TaskViewSwitch: React.FC<Props>=({view,onChange,disabled}) => {
    const options: {value: TaskView; label: string; icon: React.ReactNode}[]=[
        {value: 'list',label: t('lng_task_view_list'),icon: ICONS.list},
        {value: 'board',label: t('lng_task_view_board'),icon: ICONS.board},
    ];

    return (
        <div
            className="task-view-switch"
            role="group"
            aria-label={t('lng_task_view')}
        >
            {options.map((option) => {
                const active=view===option.value;
                return (
                    <button
                        key={option.value}
                        type="button"
                        className={`task-view-btn${active? ' active':''}`}
                        aria-pressed={active}
                        disabled={disabled}
                        onClick={() => onChange(option.value)}
                    >
                        {option.icon}
                        <span>{option.label}</span>
                    </button>
                );
            })}
        </div>
    );
};

export default TaskViewSwitch;
