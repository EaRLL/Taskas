// taskDisplay.ts — локальные настройки представления задач:
// видимые колонки доски и масштаб блока задач.

export type BoardColumnKey='overdue'|'today'|'tomorrow'|'later'|'none';

export interface BoardColumns {
    overdue: boolean;
    today: boolean;
    tomorrow: boolean;
    later: boolean;
    none: boolean;
}

export const BOARD_COLUMN_KEYS: BoardColumnKey[]=[
    'overdue','today','tomorrow','later','none',
];

export const DEFAULT_BOARD_COLUMNS: BoardColumns={
    overdue: true,
    today: true,
    tomorrow: true,
    later: true,
    none: true,
};

export const TASK_SCALE_MIN=50;
export const TASK_SCALE_MAX=150;
export const DEFAULT_TASK_SCALE=100;

function asBool(v: unknown,def: boolean): boolean {
    return typeof v==='boolean'? v:def;
}

export function normalizeBoardColumns(raw: unknown): BoardColumns {
    const o=(raw&&typeof raw==='object')? raw as Record<string,unknown>:{};
    return {
        overdue: asBool(o.overdue,DEFAULT_BOARD_COLUMNS.overdue),
        today: asBool(o.today,DEFAULT_BOARD_COLUMNS.today),
        tomorrow: asBool(o.tomorrow,DEFAULT_BOARD_COLUMNS.tomorrow),
        later: asBool(o.later,DEFAULT_BOARD_COLUMNS.later),
        none: asBool(o.none,DEFAULT_BOARD_COLUMNS.none),
    };
}

export function normalizeTaskScale(raw: unknown): number {
    const n=typeof raw==='number'? raw:Number(raw);
    if(!Number.isFinite(n)) return DEFAULT_TASK_SCALE;
    return Math.min(TASK_SCALE_MAX,Math.max(TASK_SCALE_MIN,Math.round(n)));
}

export function hasBoardColumns(columns: BoardColumns): boolean {
    return BOARD_COLUMN_KEYS.some((key) => columns[key]);
}
