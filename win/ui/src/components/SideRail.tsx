import React,{useEffect,useState} from 'react';
import {t,useLanguageVersion} from '../i18n';
import {currentLocale} from '../lib/calendar';
import './side-rail.css';

export type AppTab='tasks'|'notes'|'canvas'|'calendar'|'tags'|'share';

const ICONS: Record<AppTab,React.ReactNode> = {
    tasks: (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <circle cx="12" cy="12" r="9" />
            <path d="M8.2 12.3l2.6 2.6 5-5.3" />
        </svg>
    ),
    notes: (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M7 3.5h7l4 4V20.5H7z" />
            <path d="M14 3.5v4h4" />
            <path d="M9.5 12h6M9.5 15.5h6" />
        </svg>
    ),
    canvas: (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <rect x="3.5" y="4" width="17" height="16" rx="2.5" />
            <path d="M6.5 16l3.5-3.5 2.5 2.5 4-4" />
            <circle cx="8.5" cy="8.2" r="1.1" />
        </svg>
    ),
    calendar: (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <rect x="3.5" y="5" width="17" height="15.5" rx="2.5" />
            <path d="M8 3v4M16 3v4M3.5 10h17" />
        </svg>
    ),
    tags: (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M9.5 4L7.8 20M16.2 4l-1.7 16M4.5 9h16M3.8 15h16" />
        </svg>
    ),
    share: (
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <circle cx="18" cy="5.5" r="2.5" />
            <circle cx="6" cy="12" r="2.5" />
            <circle cx="18" cy="18.5" r="2.5" />
            <path d="M8.2 10.8l7.6-4.1M8.2 13.2l7.6 4.1" />
        </svg>
    ),
};

interface Props {
    active: AppTab;
    onSelect: (tab: AppTab) => void;
}

const SideRail: React.FC<Props>=({active,onSelect}) => {
    // Дата в квадратике должна смениться после полуночи, а подписи —
    // после смены языка. useLanguageVersion подписывает на обновление словаря.
    useLanguageVersion();
    const [now,setNow]=useState(() => new Date());

    useEffect(() => {
        const id=window.setInterval(() => setNow(new Date()),60000);
        return () => window.clearInterval(id);
    },[]);

    const locale=currentLocale();
    const month=new Intl.DateTimeFormat(locale,{month: 'short'}).format(now).replace('.','').toLocaleUpperCase(locale);
    const weekday=new Intl.DateTimeFormat(locale,{weekday: 'short'}).format(now).replace('.','').toLocaleUpperCase(locale);
    const fullDate=new Intl.DateTimeFormat(locale,{weekday: 'long',day: 'numeric',month: 'long',year: 'numeric'}).format(now);

    const items: {tab: AppTab; label: string; icon: React.ReactNode}[]=[
        {tab: 'tasks',label: t('lng_tasks'),icon: ICONS.tasks},
        {tab: 'notes',label: t('lng_notes'),icon: ICONS.notes},
        {tab: 'canvas',label: t('lng_canvas'),icon: ICONS.canvas},
        {tab: 'calendar',label: t('lng_calendar'),icon: ICONS.calendar},
        {tab: 'tags',label: t('lng_nav_labels'),icon: ICONS.tags},
        {tab: 'share',label: t('lng_share'),icon: ICONS.share},
    ];

    const handleKeyDown=(e: React.KeyboardEvent<HTMLElement>) => {
        if(['ArrowDown','ArrowUp','ArrowLeft','ArrowRight','Home','End'].indexOf(e.key)<0) return;
        const tabs=Array.from(e.currentTarget.querySelectorAll<HTMLButtonElement>('[role="tab"]'));
        const idx=tabs.indexOf(document.activeElement as HTMLButtonElement);
        if(idx<0) return;
        let next=idx;
        if(e.key==='ArrowDown'||e.key==='ArrowRight') next=(idx+1)%tabs.length;
        else if(e.key==='ArrowUp'||e.key==='ArrowLeft') next=(idx-1+tabs.length)%tabs.length;
        else if(e.key==='Home') next=0;
        else next=tabs.length-1;
        e.preventDefault();
        tabs[next].focus();
        tabs[next].click();
    };

    return (
        <aside className="side-rail" aria-label={t('lng_application_sections')}>
            <div
                className="rail-date"
                role="img"
                aria-label={fullDate}
                title={fullDate}
            >
                <span className="rail-date-month">{month}</span>
                <span className="rail-date-day">{now.getDate()}</span>
                <span className="rail-date-dow">{weekday}</span>
            </div>

            <nav
                className="rail-nav"
                role="tablist"
                aria-label={t('lng_application_sections')}
                aria-orientation="vertical"
                onKeyDown={handleKeyDown}
            >
                {items.map((item) => {
                    const isActive=active===item.tab;
                    return (
                        <button
                            key={item.tab}
                            type="button"
                            className={`rail-tab${isActive? ' active':''}`}
                            role="tab"
                            aria-selected={isActive}
                            tabIndex={isActive? 0:-1}
                            title={item.label}
                            onClick={() => onSelect(item.tab)}
                        >
                            {item.icon}
                            <span className="rail-tab-label">{item.label}</span>
                        </button>
                    );
                })}
            </nav>
        </aside>
    );
};

export default SideRail;
