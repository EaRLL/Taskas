// calendar.ts — утилиты календаря, порт CalendarViews.cpp / CalendarPanel.cpp.
// month: 1..12, day: 1..31, year: >= 1900.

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

// Порт DaysInMonth из CalendarViews.cpp.
export function daysInMonth(m: number,y: number): number {
    const days=[31,28,31,30,31,30,31,31,30,31,30,31];
    if(m===2&&isLeapYear(y)) return 29;
    return days[m-1]??31;
}

// Порт DayOfWeek: 0 = Пн, 6 = Вс (Зеллер).
export function dayOfWeek(d: number,m: number,y: number): number {
    const t=[0,3,2,5,0,3,5,1,4,6,2,4];
    if(m<3) y-=1;
    const h=(y+Math.floor(y/4)-Math.floor(y/100)+Math.floor(y/400)+
        t[m-1]+d)%7;
    return ((h+6)%7+7)%7;
}

export const MONTHS_RU=[
    'Январь','Февраль','Март','Апрель','Май','Июнь',
    'Июль','Август','Сентябрь','Октябрь','Ноябрь','Декабрь',
];

// Родительный падеж для заголовков повестки: «6 декабря».
export const MONTHS_RU_GEN=[
    'января','февраля','марта','апреля','мая','июня',
    'июля','августа','сентября','октября','ноября','декабря',
];

export const WEEKDAYS_RU=['Пн','Вт','Ср','Чт','Пт','Сб','Вс'];

export const WEEKDAYS_FULL_RU=[
    'понедельник','вторник','среда','четверг','пятница','суббота','воскресенье',
];