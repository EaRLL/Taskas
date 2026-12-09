import React from 'react';

interface Props {
    label: string;
    isActive: boolean;
    onClick: () => void;
}

// Вкладка — настоящая role="tab": скринридер озвучивает выбор, а стрелки
// ←/→/Home/End переключают вкладки (общепринятое поведение табов).
export const TabItem: React.FC<Props>=({label,isActive,onClick}) => {
    const handleKeyDown=(e: React.KeyboardEvent<HTMLButtonElement>) => {
        const keys=['ArrowRight','ArrowLeft','Home','End'];
        if(keys.indexOf(e.key)<0) return;
        const root=e.currentTarget.closest('[role="tablist"]');
        if(!root) return;
        const tabs=Array.from(root.querySelectorAll<HTMLButtonElement>('[role="tab"]'));
        const idx=tabs.indexOf(e.currentTarget);
        if(idx<0) return;
        let next=idx;
        if(e.key==='ArrowRight') next=(idx+1)%tabs.length;
        else if(e.key==='ArrowLeft') next=(idx-1+tabs.length)%tabs.length;
        else if(e.key==='Home') next=0;
        else next=tabs.length-1;
        e.preventDefault();
        tabs[next].focus();
        tabs[next].click();
    };

    return (
        <button
            className={`top-tab${isActive? ' active':''}`}
            role="tab"
            aria-selected={isActive}
            tabIndex={isActive? 0:-1}
            onClick={onClick}
            onKeyDown={handleKeyDown}
        >
            {label}
        </button>
    );
};
