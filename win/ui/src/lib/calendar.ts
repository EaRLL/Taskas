// calendar.ts — утилиты календаря: дни в месяце и день недели.
// month: 1..12, day: 1..31, year: >= 1900.
//
// Названия месяцев/дней и форматы дат строятся через Intl по текущему
// языку UI (i18n); сами расчёты от языка не зависят.

import {getLanguagePayload,t} from '../i18n';

export interface YMD {
    year: number;
    month: number; // 1..12
    day: number;
}

export function todayYMD(): YMD {
    const d=new Date();
    return {year: d.getFullYear(),month: d.getMonth()+1,day: d.getDate()};
}

export function isLeapYear(y: number): boolean {
    return (y%4===0&&y%100!==0)||y%400===0;
}

// Дни в месяце с учётом високосного года.
export function daysInMonth(m: number,y: number): number {
    const days=[31,28,31,30,31,30,31,31,30,31,30,31];
    if(m===2&&isLeapYear(y)) return 29;
    return days[m-1]??31;
}

// День недели: 0 = Пн, 6 = Вс (формула Зеллера).
export function dayOfWeek(d: number,m: number,y: number): number {
    const t=[0,3,2,5,0,3,5,1,4,6,2,4];
    if(m<3) y-=1;
    const h=(y+Math.floor(y/4)-Math.floor(y/100)+Math.floor(y/400)+
        t[m-1]+d)%7;
    return ((h+6)%7+7)%7;
}

/** BCP-47 локаль текущего языка UI; неизвестные языки — ru-RU. */
export function currentLocale(): string {
    const code=getLanguagePayload().code.toLowerCase();
    if(code==='debug'||code==='en') return 'en-US';
    return 'ru-RU';
}

function capitalize(value: string): string {
    return value.length>0? value.charAt(0).toLocaleUpperCase(currentLocale())+value.slice(1):value;
}

function isDebugLanguage(): boolean {
    return getLanguagePayload().code==='debug';
}

// Названия месяцев — из JSON по ключам; сам код русских названий не хранит.
const MONTH_KEYS=[
    'lng_month_january','lng_month_february','lng_month_march',
    'lng_month_april','lng_month_may','lng_month_june',
    'lng_month_july','lng_month_august','lng_month_september',
    'lng_month_october','lng_month_november','lng_month_december',
];

// Кэш Intl-форматтеров/массивов по локали: язык меняется только через
// перемонтирование дерева, но кэш всё равно ключуется локалью.
const weekdayShortCache=new Map<string,string[]>();
const weekdayFullCache=new Map<string,string[]>();

/** Названия месяцев в именительном падеже (для заголовков/сетки года). */
export function monthNames(): string[] {
    if(getLanguagePayload().code==='debug') return MONTH_KEYS.slice();
    return MONTH_KEYS.map((key) => t(key));
}

/** Короткие названия дней недели, 0 = Пн ... 6 = Вс. */
export function weekdayShortNames(): string[] {
    const locale=currentLocale();
    const cached=weekdayShortCache.get(locale);
    if(cached) return cached;
    const fmt=new Intl.DateTimeFormat(locale,{weekday: 'short'});
    // 2026-01-05 — понедельник.
    const names=Array.from({length: 7},(_,i) =>
        capitalize(fmt.format(new Date(2026,0,5+i))));
    weekdayShortCache.set(locale,names);
    return names;
}

/** Полное название дня недели, 0 = Пн ... 6 = Вс. */
export function weekdayFullName(index: number): string {
    const locale=currentLocale();
    let names=weekdayFullCache.get(locale);
    if(!names) {
        const fmt=new Intl.DateTimeFormat(locale,{weekday: 'long'});
        names=Array.from({length: 7},(_,i) => fmt.format(new Date(2026,0,5+i)));
        weekdayFullCache.set(locale,names);
    }
    return names[index]??'';
}

function dateFor(y: number,m: number,d: number): Date {
    return new Date(y,m-1,d);
}

/** Короткая дата (ru: 10.12.2026, en: 12/10/2026). */
export function formatDateShort(y: number,m: number,d: number): string {
    return new Intl.DateTimeFormat(currentLocale(),{
        year: 'numeric',month: '2-digit',day: '2-digit',
    }).format(dateFor(y,m,d));
}

/** Месяц + год для заголовка (ru: Декабрь 2026 г., en: December 2026). */
export function formatMonthYear(y: number,m: number): string {
    if(isDebugLanguage()) return t('lng_format_month_year');
    return capitalize(new Intl.DateTimeFormat(currentLocale(),{
        month: 'long',year: 'numeric',
    }).format(dateFor(y,m,1)));
}

/** День + месяц + год без дня недели (с учётом порядка слов в локали). */
export function formatDayMonthYear(y: number,m: number,d: number): string {
    if(isDebugLanguage()) return t('lng_format_date_long');
    return new Intl.DateTimeFormat(currentLocale(),{
        day: 'numeric',month: 'long',year: 'numeric',
    }).format(dateFor(y,m,d));
}

/** Короткая дата без года: ru «18 дек», en «Dec 18». */
export function formatDayShortMonth(y: number,m: number,d: number): string {
    return new Intl.DateTimeFormat(currentLocale(),{
        day: 'numeric',month: 'short',
    }).format(dateFor(y,m,d)).replace(/\.$/,'');
}

/** Прибавить дни к дате (локальный календарь, без времени). */
export function addDaysYMD(date: YMD,days: number): YMD {
    const d=new Date(date.year,date.month-1,date.day+days);
    return {year: d.getFullYear(),month: d.getMonth()+1,day: d.getDate()};
}

/** Сравнение дат: <0, 0 или >0. */
export function compareYMD(a: YMD,b: YMD): number {
    return (a.year-b.year)||(a.month-b.month)||(a.day-b.day);
}

export function sameYMD(a: YMD,b: YMD): boolean {
    return compareYMD(a,b)===0;
}

/**
 * Ячейки месячной сетки с понедельника по воскресенье. Включает соседние
 * дни в начале/конце месяца, чтобы недели были полными (как в календаре).
 */
export function monthCalendarCells(year: number,month: number): {date: YMD; outside: boolean}[] {
    const firstDow=dayOfWeek(1,month,year);
    const total=Math.ceil((firstDow+daysInMonth(month,year))/7)*7;
    const cells: {date: YMD; outside: boolean}[]=[];
    for(let i=0;i<total;i++) {
        const d=new Date(year,month-1,1-firstDow+i);
        const date: YMD={year: d.getFullYear(),month: d.getMonth()+1,day: d.getDate()};
        cells.push({
            date,
            outside: date.year!==year||date.month!==month,
        });
    }
    return cells;
}

/** Дата повестки без года: «понедельник, 6 декабря» / «Monday, December 6». */
export function formatDayMonthWeekday(y: number,m: number,d: number): string {
    if(isDebugLanguage()) return t('lng_format_date_long_weekday');
    return capitalize(new Intl.DateTimeFormat(currentLocale(),{
        weekday: 'long',day: 'numeric',month: 'long',
    }).format(dateFor(y,m,d)));
}
