// canvas.ts — типы и чистые helpers для режима «Холст».
//
// Документ хранится целиком как JSON в SQLite/сервере. Здесь же — безопасная
// нормализация данных с сервера (без падений на мусоре/старых версиях) и
// геометрические операции, которые не зависят от React.

export type CanvasTool =
    | 'select' | 'pan' | 'pen' | 'line' | 'arrow'
    | 'rect' | 'ellipse' | 'diamond' | 'text' | 'note' | 'eraser';

export type CanvasBoxType = 'rect' | 'ellipse' | 'diamond' | 'note' | 'text';
export type CanvasElementType = CanvasBoxType | 'line' | 'arrow' | 'pen';

export interface CanvasBoxElement {
    id: string;
    type: CanvasBoxType;
    x: number;
    y: number;
    w: number;
    h: number;
    text: string;
    fontSize: number;
    textColor: string;
    fill: string;
    stroke: string;
    strokeWidth: number;
    hidden: boolean;
}

export interface CanvasLineElement {
    id: string;
    type: 'line' | 'arrow';
    x1: number;
    y1: number;
    x2: number;
    y2: number;
    stroke: string;
    strokeWidth: number;
    hidden: boolean;
}

export interface CanvasPenElement {
    id: string;
    type: 'pen';
    points: number[];
    stroke: string;
    strokeWidth: number;
    hidden: boolean;
}

export type CanvasElement = CanvasBoxElement | CanvasLineElement | CanvasPenElement;

export interface CanvasDoc {
    version: 1;
    grid: {size: number; snap: boolean};
    elements: CanvasElement[];
}

export const CANVAS_GRID_SIZE = 20;
export const CANVAS_GRID_MIN = 10;
export const CANVAS_GRID_MAX = 80;

export const CANVAS_COLORS = [
    {fill: '#2E4A40', stroke: '#8FC8AE', text: '#E8F5EE'},
    {fill: '#273E52', stroke: '#9DB8DA', text: '#E8F2FC'},
    {fill: '#3D334B', stroke: '#C7B2E8', text: '#F2ECFB'},
    {fill: '#4B3D2B', stroke: '#E8C07E', text: '#FBEFD9'},
    {fill: '#343B43', stroke: '#A6A8A6', text: '#F1F1ED'},
    {fill: '#4B2C38', stroke: '#E5A8C0', text: '#FFEBF1'},
    {fill: '#25454C', stroke: '#8FC6D0', text: '#E7F6F7'},
    {fill: '#3C452C', stroke: '#BDD38C', text: '#F1F6E4'},
] as const;

export const CANVAS_DEFAULT_COLOR = 0;
export const CANVAS_DEFAULT_TEXT = '#ECE9E2';

export function emptyCanvasDoc(): CanvasDoc {
    return {
        version: 1,
        grid: {size: CANVAS_GRID_SIZE, snap: true},
        elements: [],
    };
}

function randomHex(bytes: number): string {
    const buf=new Uint8Array(bytes);
    crypto.getRandomValues(buf);
    let out='';
    for(const b of buf) out+=b.toString(16).padStart(2,'0');
    return out;
}

export function createCanvasId(): string {
    const d=new Date();
    const pad=(n: number) => String(n).padStart(2,'0');
    const base=
        `${d.getUTCFullYear()}_${pad(d.getUTCMonth()+1)}_${pad(d.getUTCDate())}`+
        `_${pad(d.getUTCHours())}_${pad(d.getUTCMinutes())}_${pad(d.getUTCSeconds())}`;
    return `${base}_${randomHex(8)}`;
}

export function createElementId(): string {
    return `e_${Date.now().toString(36)}_${randomHex(4)}`;
}

export function asCanvasTool(value: unknown): CanvasTool | null {
    switch(value) {
        case 'select': case 'pan': case 'pen': case 'line': case 'arrow':
        case 'rect': case 'ellipse': case 'diamond': case 'text': case 'note':
        case 'eraser':
            return value;
        default:
            return null;
    }
}

function finite(v: unknown, d: number): number {
    const n = typeof v === 'number' ? v : Number(v);
    return Number.isFinite(n) ? n : d;
}

function clampNum(v: unknown, d: number, min: number, max: number): number {
    return Math.min(max, Math.max(min, finite(v, d)));
}

function asStr(v: unknown, d = ''): string {
    return typeof v === 'string' ? v : d;
}

function asColor(v: unknown): string {
    if(typeof v === 'string' && /^#[0-9a-fA-F]{6}$/.test(v)) return v;
    return '';
}

export function isBoxElement(el: CanvasElement): el is CanvasBoxElement {
    return el.type === 'rect' || el.type === 'ellipse' || el.type === 'diamond' ||
        el.type === 'note' || el.type === 'text';
}

export function isLineElement(el: CanvasElement): el is CanvasLineElement {
    return el.type === 'line' || el.type === 'arrow';
}

export function snapTo(value: number, size: number): number {
    const g = Number.isFinite(size) && size > 0 ? size : CANVAS_GRID_SIZE;
    return Math.round(value / g) * g;
}

export function elementBounds(el: CanvasElement): {x: number; y: number; w: number; h: number} {
    if(isBoxElement(el)) {
        return {x: el.x, y: el.y, w: el.w, h: el.h};
    }
    if(isLineElement(el)) {
        return {
            x: Math.min(el.x1, el.x2),
            y: Math.min(el.y1, el.y2),
            w: Math.abs(el.x2 - el.x1),
            h: Math.abs(el.y2 - el.y1),
        };
    }
    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    for(let i = 0; i + 1 < el.points.length; i += 2) {
        minX = Math.min(minX, el.points[i]);
        minY = Math.min(minY, el.points[i + 1]);
        maxX = Math.max(maxX, el.points[i]);
        maxY = Math.max(maxY, el.points[i + 1]);
    }
    if(!Number.isFinite(minX)) return {x: 0, y: 0, w: 0, h: 0};
    return {x: minX, y: minY, w: Math.max(0, maxX - minX), h: Math.max(0, maxY - minY)};
}

export function elementTypeLabel(el: CanvasElement): string {
    switch(el.type) {
        case 'rect': return 'rect';
        case 'ellipse': return 'ellipse';
        case 'diamond': return 'diamond';
        case 'note': return 'note';
        case 'text': return 'text';
        case 'line': return 'line';
        case 'arrow': return 'arrow';
        case 'pen': return 'pen';
    }
}

export function makeBoxElement(type: CanvasBoxType, x: number, y: number,
    w: number, h: number, text = '', colorIndex = CANVAS_DEFAULT_COLOR): CanvasBoxElement
{
    const p = CANVAS_COLORS[colorIndex % CANVAS_COLORS.length];
    const isText = type === 'text';
    const isNote = type === 'note';
    return {
        id: createElementId(),
        type,
        x, y, w, h,
        text,
        fontSize: isText ? 18 : (isNote ? 13 : 14),
        textColor: isText ? CANVAS_DEFAULT_TEXT : p.text,
        fill: isText ? 'transparent' : p.fill,
        stroke: isText ? 'transparent' : p.stroke,
        strokeWidth: isText ? 0 : 1.5,
        hidden: false,
    };
}

export function makeLineElement(type: 'line' | 'arrow', x1: number, y1: number,
    x2: number, y2: number, colorIndex = CANVAS_DEFAULT_COLOR): CanvasLineElement
{
    const p = CANVAS_COLORS[colorIndex % CANVAS_COLORS.length];
    return {
        id: createElementId(),
        type, x1, y1, x2, y2,
        stroke: p.stroke,
        strokeWidth: 2,
        hidden: false,
    };
}

export function makePenElement(points: number[], colorIndex = CANVAS_DEFAULT_COLOR): CanvasPenElement {
    const p = CANVAS_COLORS[colorIndex % CANVAS_COLORS.length];
    return {
        id: createElementId(),
        type: 'pen',
        points: [...points],
        stroke: p.stroke,
        strokeWidth: 2.5,
        hidden: false,
    };
}

/**
 * Нормализовать JSON-документ холста. Данные приходят из локальной БД или
 * с сервера (и могли быть записаны будущей версией), поэтому рендер не должен
 * падать на неожиданных типах/NaN. Неизвестные элементы просто отбрасываются.
 */
export function normalizeCanvasDoc(raw: unknown): CanvasDoc {
    let src: unknown = raw;
    if(typeof src === 'string') {
        try {
            src = JSON.parse(src);
        }
        catch {
            return emptyCanvasDoc();
        }
    }
    if(!src || typeof src !== 'object') return emptyCanvasDoc();
    const r = src as Record<string, unknown>;
    const rawGrid = (r.grid && typeof r.grid === 'object') ? (r.grid as Record<string, unknown>) : {};
    const size = clampNum(rawGrid.size, CANVAS_GRID_SIZE, CANVAS_GRID_MIN, CANVAS_GRID_MAX);
    const snap = rawGrid.snap !== false;
    const arr = Array.isArray(r.elements) ? r.elements : [];
    const out: CanvasElement[] = [];
    const ids = new Set<string>();
    for(const item of arr) {
        if(out.length >= 5000) break;
        if(!item || typeof item !== 'object') continue;
        const e = item as Record<string, unknown>;
        const type = e.type;
        if(type !== 'rect' && type !== 'ellipse' && type !== 'diamond' &&
            type !== 'note' && type !== 'text' && type !== 'line' &&
            type !== 'arrow' && type !== 'pen') continue;
        let id = asStr(e.id);
        if(!id || ids.has(id)) id = createElementId();
        if(ids.has(id)) continue;
        ids.add(id);

        if(type === 'line' || type === 'arrow') {
            const colors = CANVAS_COLORS[CANVAS_DEFAULT_COLOR];
            out.push({
                id, type,
                x1: clampNum(e.x1, 0, -100000, 100000),
                y1: clampNum(e.y1, 0, -100000, 100000),
                x2: clampNum(e.x2, 0, -100000, 100000),
                y2: clampNum(e.y2, 0, -100000, 100000),
                stroke: asColor(e.stroke) || colors.stroke,
                strokeWidth: clampNum(e.strokeWidth, 2, 0.5, 32),
                hidden: e.hidden === true,
            });
            continue;
        }
        if(type === 'pen') {
            const colors = CANVAS_COLORS[CANVAS_DEFAULT_COLOR];
            const points: number[] = [];
            if(Array.isArray(e.points)) {
                for(const n of e.points) {
                    if(points.length >= 20000) break;
                    const v = finite(n, NaN);
                    if(Number.isFinite(v)) points.push(clampNum(v, 0, -100000, 100000));
                }
            }
            if(points.length < 4) continue;
            if(points.length % 2 !== 0) points.pop();
            out.push({
                id, type,
                points,
                stroke: asColor(e.stroke) || colors.stroke,
                strokeWidth: clampNum(e.strokeWidth, 2, 0.5, 32),
                hidden: e.hidden === true,
            });
            continue;
        }
        const isText = type === 'text';
        const isNote = type === 'note';
        const colors = CANVAS_COLORS[CANVAS_DEFAULT_COLOR];
        const w = clampNum(e.w, isNote ? 220 : (isText ? 220 : 180), 16, 100000);
        const h = clampNum(e.h, isNote ? 120 : (isText ? 56 : 80), 16, 100000);
        out.push({
            id, type: type as CanvasBoxType,
            x: clampNum(e.x, 0, -100000, 100000),
            y: clampNum(e.y, 0, -100000, 100000),
            w, h,
            text: asStr(e.text),
            fontSize: clampNum(e.fontSize, isNote ? 13 : 14, 8, 96),
            textColor: isText
                ? (asColor(e.textColor) || CANVAS_DEFAULT_TEXT)
                : (asColor(e.textColor) || colors.text),
            fill: isText ? 'transparent' : (asColor(e.fill) || colors.fill),
            stroke: isText ? 'transparent' : (asColor(e.stroke) || colors.stroke),
            strokeWidth: isText ? 0 : clampNum(e.strokeWidth, 1.5, 0, 24),
            hidden: e.hidden === true,
        });
    }
    return {version: 1, grid: {size, snap}, elements: out};
}

export function canvasDocSignature(doc: CanvasDoc): string {
    return JSON.stringify(doc);
}

export function paletteIndexFor(el: CanvasElement): number {
    const target = isBoxElement(el)
        ? (el.fill !== 'transparent' ? el.fill : el.textColor)
        : el.stroke;
    return Math.max(0, CANVAS_COLORS.findIndex((c) =>
        c.fill === target || c.stroke === target || c.text === target));
}

/** Палитра меняет оформление выбранного элемента, не меняя его геометрию. */
export function applyPaletteToElement(el: CanvasElement, index: number): CanvasElement {
    const p = CANVAS_COLORS[((index % CANVAS_COLORS.length) + CANVAS_COLORS.length) % CANVAS_COLORS.length];
    if(isBoxElement(el)) {
        if(el.type === 'text') return {...el, textColor: p.text};
        return {...el, fill: p.fill, stroke: p.stroke, textColor: p.text};
    }
    return {...el, stroke: p.stroke};
}

/** Сдвиг элемента с привязкой к сетке (если включена). */
export function moveElement(el: CanvasElement, dx: number, dy: number,
    snap: boolean, gridSize: number): CanvasElement
{
    const sx = snap ? gridSize : 0;
    const sy = snap ? gridSize : 0;
    if(isBoxElement(el)) {
        const x = el.x + dx;
        const y = el.y + dy;
        return {...el, x: snap ? snapTo(x, sx) : x, y: snap ? snapTo(y, sy) : y};
    }
    if(isLineElement(el)) {
        const x1 = el.x1 + dx;
        const y1 = el.y1 + dy;
        const x2 = el.x2 + dx;
        const y2 = el.y2 + dy;
        return {...el,
            x1: snap ? snapTo(x1, sx) : x1,
            y1: snap ? snapTo(y1, sy) : y1,
            x2: snap ? snapTo(x2, sx) : x2,
            y2: snap ? snapTo(y2, sy) : y2,
        };
    }
    if(!snap) return {...el, points: el.points.map((v, i) => v + (i % 2 ? dy : dx))};
    const b = elementBounds(el);
    const targetX = snapTo(b.x + dx, sx);
    const targetY = snapTo(b.y + dy, sy);
    const ox = targetX - b.x;
    const oy = targetY - b.y;
    return {...el, points: el.points.map((v, i) => v + (i % 2 ? oy : ox))};
}
