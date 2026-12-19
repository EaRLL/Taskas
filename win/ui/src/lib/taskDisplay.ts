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

export interface BoardFixedWidth {
    enabled: boolean;
    width: number;
}

export interface CustomBoardColumn {
    id: string;
    query: string;
    color: string;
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

export const BOARD_FIXED_WIDTH_MIN=400;
export const BOARD_FIXED_WIDTH_MAX=1500;
export const BOARD_FIXED_WIDTH_DEFAULT=400;
export const BOARD_FIXED_WIDTH_STEP=10;
export const DEFAULT_BOARD_FIXED_WIDTH: BoardFixedWidth={
    enabled: false,
    width: BOARD_FIXED_WIDTH_DEFAULT,
};

// Палитра для «своих колонок». Цвета локальные, хранятся в настройках как hex.
export const CUSTOM_COLUMN_COLORS=[
    '#6E9C7F',
    '#4F8FA8',
    '#6B7FD7',
    '#9A6BB5',
    '#D06C9A',
    '#C96A4B',
    '#E2A45E',
    '#7A8B99',
];
export const DEFAULT_CUSTOM_COLUMN_COLOR=CUSTOM_COLUMN_COLORS[0];

const HEX_COLOR_RE=/^#[0-9a-f]{6}$/i;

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

export function hasAnyBoardColumns(columns: BoardColumns,customColumns: CustomBoardColumn[]): boolean {
    return hasBoardColumns(columns)||customColumns.length>0;
}

export function normalizeBoardFixedWidth(raw: unknown): BoardFixedWidth {
    const o=(raw&&typeof raw==='object')? raw as Record<string,unknown>:{};
    const enabled=typeof o.enabled==='boolean'? o.enabled:DEFAULT_BOARD_FIXED_WIDTH.enabled;
    const rawWidth=typeof o.width==='number'? o.width:Number(o.width);
    const width=Number.isFinite(rawWidth)
        ? Math.min(BOARD_FIXED_WIDTH_MAX,Math.max(BOARD_FIXED_WIDTH_MIN,Math.round(rawWidth)))
        : BOARD_FIXED_WIDTH_DEFAULT;
    return {enabled,width};
}

export function normalizeCustomColumns(raw: unknown): CustomBoardColumn[] {
    if(!Array.isArray(raw)) return [];
    const out: CustomBoardColumn[]=[];
    const seen=new Set<string>();
    for(let i=0;i<raw.length;i++) {
        const item=raw[i];
        if(!item||typeof item!=='object') continue;
        const o=item as Record<string,unknown>;
        const query=typeof o.query==='string'? o.query.trim().slice(0,200):'';
        if(!query) continue;
        let id=typeof o.id==='string'? o.id.trim().slice(0,80):'';
        if(!id) id=`custom-${i+1}`;
        let candidate=id;
        let suffix=2;
        while(seen.has(candidate)) candidate=`${id}-${suffix++}`;
        seen.add(candidate);
        const color=typeof o.color==='string'&&HEX_COLOR_RE.test(o.color)
            ? o.color
            : DEFAULT_CUSTOM_COLUMN_COLOR;
        out.push({id: candidate,query,color});
    }
    return out;
}

export function createCustomColumnId(): string {
    try {
        if(typeof crypto!=='undefined'&&typeof crypto.randomUUID==='function') {
            return `custom-${crypto.randomUUID()}`;
        }
    } catch { /* ignore */ }
    return `custom-${Date.now().toString(36)}-${Math.random().toString(36).slice(2,8)}`;
}
