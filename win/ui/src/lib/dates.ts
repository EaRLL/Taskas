// dates.ts — текст срока задачи: «Просрочено», «Сегодня», «Завтра» или дата.
// Разницу считаем по UTC-датам, чтобы не ловить DST.
import {Task} from '../ipc/types';
import {t} from '../i18n';
import {formatDateShort} from './calendar';

export interface DueText {
    text: string;
    isRed: boolean;
}

function todayUtcDayNumber(): number {
    const now=new Date();
    // Local year/month/day, но считаем «номер дня» в UTC — это
    // устойчиво к DST и часовым поясам, если сравнивать только даты.
    return Date.UTC(now.getFullYear(),now.getMonth(),now.getDate())/86400000;
}

function dueUtcDayNumber(y: number,m: number,d: number): number {
    // m 1..12 -> monthIndex = m - 1
    return Date.UTC(y,m-1,d)/86400000;
}

export function formatDue(task: Task): DueText|null {
    if(!task.hasDue) return null;
    const y=task.due_year??0;
    const m=task.due_month??0;
    const d=task.due_day??0;
    if(y<=0||m<=0||d<=0) return null;

    const dateText=formatDateShort(y,m,d);

    // Done: без "Просрочено", просто дата.
    if(task.state===2) {
        return {text: dateText,isRed: false};
    }

    const today=todayUtcDayNumber();
    const due=dueUtcDayNumber(y,m,d);
    const diff=due-today;

    if(diff<0) {
        return {
            text: t('lng_overdue_days',{count: -diff,date: dateText}),
            isRed: true,
        };
    }
    if(diff===0) return {text: t('lng_today'),isRed: true};
    if(diff===1) return {text: t('lng_tomorrow'),isRed: true};
    return {text: dateText,isRed: false};
}
