// CanvasPanel.tsx — режим «Холст».
//
// Тёмный инженерный холст с библиотекой фигур, слоями и свойствами. Документ
// хранится в CanvasDoc (JSON) и автосохраняется через SAVE_CANVAS; C++ пишет
// его в SQLite и отправляет на сервер Taskas. CANVASES_UPDATED приносит как
// эхо нашей записи, так и изменения, пришедшие с других устройств.
import React,{useEffect,useRef,useState} from 'react';
import {t} from '../i18n';
import type {Canvas as CanvasRecord} from '../ipc/types';
import {useCanvases} from '../store/canvases';
import {useSyncStatus} from '../store/syncStatus';
import Modal from './dialogs/Modal';
import CanvasNameDialog from './dialogs/CanvasNameDialog';
import {
    CANVAS_COLORS,
    CANVAS_DEFAULT_TEXT,
    applyPaletteToElement,
    createCanvasId,
    emptyCanvasDoc,
    elementBounds,
    isBoxElement,
    isLineElement,
    makeBoxElement,
    makeLineElement,
    makePenElement,
    moveElement,
    normalizeCanvasDoc,
    paletteIndexFor,
    snapTo,
    type CanvasBoxElement,
    type CanvasBoxType,
    type CanvasElement,
    type CanvasDoc,
    type CanvasPenElement,
    type CanvasTool,
} from '../lib/canvas';
import './canvas.css';

interface Props {
    disabled?: boolean;
    onActiveTitleChange?: (title: string|null) => void;
}

const SAVE_DEBOUNCE_MS=650;
const MIN_BOX=24;

// =============================================================
// Иконки (единый набор для панели и тулбара)
// =============================================================

const ICON_PATHS: Record<string,React.ReactNode> = {
    canvas: (<><rect x="3.5" y="4" width="17" height="16" rx="2.5" /><path d="M6.5 16l3.5-3.5 2.5 2.5 4-4" /><circle cx="8.5" cy="8.2" r="1.1" /></>),
    pointer: <path d="M5 3.5 19 11l-5.7 1.6L11 18.5z" />,
    hand: <><path d="M12 3v18M3 12h18M9 6l3-3 3 3M9 18l3 3 3-3M6 9l-3 3 3 3M18 9l3 3-3 3" /></>,
    pen: <><path d="M4 20l4-1 11.5-11.5a2.1 2.1 0 0 0-3-3L5 16z" /><path d="m14.5 6.5 3 3" /></>,
    line: <><path d="M5 19 19 5" /><circle cx="5" cy="19" r="1.4" /><circle cx="19" cy="5" r="1.4" /></>,
    rect: <rect x="4" y="5" width="16" height="14" rx="2" />,
    circle: <circle cx="12" cy="12" r="8" />,
    diamond: <path d="m12 3.5 8.5 8.5-8.5 8.5L3.5 12z" />,
    text: <><path d="M5 6h14M12 6v13M8 19h8" /></>,
    note: <><path d="M5 4.5h14v10l-5 5H5z" /><path d="M14 19.5v-5h5" /></>,
    connector: <><circle cx="5" cy="17.5" r="2" /><circle cx="19" cy="6.5" r="2" /><path d="M7 17.5c4.5 0 4.5-11 10-11" /><path d="m15 4.5 2 2 2-2" /></>,
    eraser: <><path d="m4 15 9.5-10a2 2 0 0 1 2.8 0l3.7 3.6a2 2 0 0 1 0 2.8L11 20H7z" /><path d="m9 9 7 7M11 20h9" /></>,
    undo: <><path d="M9 7 4 12l5 5" /><path d="M4 12h9a6 6 0 0 1 6 6" /></>,
    redo: <><path d="m15 7 5 5-5 5" /><path d="M20 12h-9a6 6 0 0 0-6 6" /></>,
    magnet: <><path d="M6 4v8a6 6 0 0 0 12 0V4h-4v8a2 2 0 0 1-4 0V4z" /><path d="M6 7.5h4M14 7.5h4" /></>,
    grid: <><path d="M4 4h16v16H4zM4 9.3h16M4 14.7h16M9.3 4v16M14.7 4v16" /></>,
    'zoom-out': <><circle cx="10.5" cy="10.5" r="6.5" /><path d="m15.5 15.5 4.5 4.5M8 10.5h5" /></>,
    'zoom-in': <><circle cx="10.5" cy="10.5" r="6.5" /><path d="m15.5 15.5 4.5 4.5M8 10.5h5M10.5 8v5" /></>,
    plus: <path d="M12 5v14M5 12h14" />,
    page: <><path d="M6 3.5h8l4 4v13H6z" /><path d="M14 3.5v4h4" /></>,
    trash: <><path d="M4 7h16M9 7V4h6v3M7 7l1 13h8l1-13M10 11v5M14 11v5" /></>,
    'cloud-check': <><path d="M7 18.5h10a4 4 0 0 0 .8-7.9A6 6 0 0 0 6.2 9.7 4.5 4.5 0 0 0 7 18.5z" /><path d="m9.5 14 1.8 1.8 3.4-3.5" /></>,
    search: <><circle cx="10.5" cy="10.5" r="6.5" /><path d="m15.5 15.5 4.5 4.5" /></>,
    eye: <><path d="M2.5 12s3.5-6 9.5-6 9.5 6 9.5 6-3.5 6-9.5 6-9.5-6-9.5-6z" /><circle cx="12" cy="12" r="2.6" /></>,
    'eye-off': <><path d="M3 3l18 18M10.6 6.2A10 10 0 0 1 12 6c6 0 9.5 6 9.5 6a17 17 0 0 1-3 3.8M6.3 7.5A16 16 0 0 0 2.5 12s3.5 6 9.5 6c1.5 0 2.9-.3 4.2-.9" /><path d="M9.9 9.9a3 3 0 0 0 4.2 4.2" /></>,
    layers: <><path d="m12 3 9 5-9 5-9-5z" /><path d="m3 12 9 5 9-5M3 16l9 5 9-5" /></>,
    'chevron-down': <path d="m5 9 7 7 7-7" />,
    menu: <g fill="currentColor"><circle cx="5" cy="12" r="1.5" /><circle cx="12" cy="12" r="1.5" /><circle cx="19" cy="12" r="1.5" /></g>,
};

const CVIcon: React.FC<{name: string}> = ({name}) => (
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8"
        strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        {ICON_PATHS[name]}
    </svg>
);

const TOOL_ICON: Record<CanvasTool,string>={
    select: 'pointer', pan: 'hand', pen: 'pen', line: 'line', rect: 'rect',
    ellipse: 'circle', diamond: 'diamond', text: 'text', note: 'note',
    arrow: 'connector', eraser: 'eraser',
};
const TOOL_LABEL: Record<CanvasTool,string>={
    select: 'lng_canvas_tool_select', pan: 'lng_canvas_tool_pan',
    pen: 'lng_canvas_tool_pen', line: 'lng_canvas_tool_line',
    rect: 'lng_canvas_tool_rect', ellipse: 'lng_canvas_tool_ellipse',
    diamond: 'lng_canvas_tool_diamond', text: 'lng_canvas_tool_text',
    note: 'lng_canvas_tool_note', arrow: 'lng_canvas_tool_arrow',
    eraser: 'lng_canvas_tool_eraser',
};
const TOOL_ORDER: CanvasTool[]=[
    'select', 'pan', 'pen', 'line', 'rect', 'ellipse', 'diamond', 'text', 'note', 'arrow', 'eraser',
];
const SHAPE_TILES: {tool: CanvasTool; icon: string; labelKey: string}[]=[
    {tool: 'rect',icon: 'rect',labelKey: 'lng_canvas_shape_rect'},
    {tool: 'ellipse',icon: 'circle',labelKey: 'lng_canvas_shape_ellipse'},
    {tool: 'diamond',icon: 'diamond',labelKey: 'lng_canvas_shape_diamond'},
    {tool: 'text',icon: 'text',labelKey: 'lng_canvas_shape_text'},
    {tool: 'note',icon: 'note',labelKey: 'lng_canvas_shape_note'},
    {tool: 'line',icon: 'line',labelKey: 'lng_canvas_shape_line'},
    {tool: 'arrow',icon: 'connector',labelKey: 'lng_canvas_shape_arrow'},
    {tool: 'pen',icon: 'pen',labelKey: 'lng_canvas_shape_pen'},
];
const ELEMENT_ICON: Record<CanvasElement['type'],string>={
    rect: 'rect', ellipse: 'circle', diamond: 'diamond', text: 'text',
    note: 'note', line: 'line', arrow: 'connector', pen: 'pen',
};
const ELEMENT_LABEL: Record<CanvasElement['type'],string>={
    rect: 'lng_canvas_shape_rect', ellipse: 'lng_canvas_shape_ellipse',
    diamond: 'lng_canvas_shape_diamond', text: 'lng_canvas_shape_text',
    note: 'lng_canvas_shape_note', line: 'lng_canvas_shape_line',
    arrow: 'lng_canvas_shape_arrow', pen: 'lng_canvas_shape_pen',
};
const CREATE_TOOLS: CanvasTool[]=['pen','line','arrow','rect','ellipse','diamond','text','note'];

// =============================================================
// Вспомогательные функции и поля
// =============================================================

function formatNumber(n: number): string {
    if(!Number.isFinite(n)) return '0';
    const r=Math.round(n*100)/100;
    return String(r);
}

const NumberField: React.FC<{
    label: string;
    value: number;
    min?: number;
    max?: number;
    step?: number;
    unit?: string;
    onCommit: (value: number) => void;
}> = ({label,value,min=-100000,max=100000,step=1,unit,onCommit}) => {
    const [text,setText]=useState(() => formatNumber(value));
    useEffect(() => { setText(formatNumber(value)); },[value]);
    const commit=() => {
        const raw=text.trim().replace(',','.');
        if(raw==='') { setText(formatNumber(value)); return; }
        const n=Number(raw);
        if(!Number.isFinite(n)) { setText(formatNumber(value)); return; }
        const clamped=Math.min(max,Math.max(min,n));
        if(Math.abs(clamped-value)>0.0001) onCommit(clamped);
        setText(formatNumber(clamped));
    };
    return (
        <label className="cv-num-field">
            <span className="cv-num-label">{label}</span>
            <span className="cv-num-line">
                <input
                    className="cv-num-input"
                    type="number"
                    value={text}
                    min={min}
                    max={max}
                    step={step}
                    onChange={(e) => setText(e.target.value)}
                    onBlur={commit}
                    onKeyDown={(e) => {
                        if(e.key==='Enter') { e.preventDefault(); e.currentTarget.blur(); }
                        else if(e.key==='Escape') { setText(formatNumber(value)); e.currentTarget.blur(); }
                    }}
                />
                {unit&&<span className="cv-num-unit">{unit}</span>}
            </span>
        </label>
    );
};

function distanceToSegment(px: number,py: number,x1: number,y1: number,x2: number,y2: number): number {
    const dx=x2-x1, dy=y2-y1;
    const len2=dx*dx+dy*dy;
    if(len2===0) return Math.hypot(px-x1,py-y1);
    let u=((px-x1)*dx+(py-y1)*dy)/len2;
    u=Math.max(0,Math.min(1,u));
    return Math.hypot(px-(x1+u*dx),py-(y1+u*dy));
}

function svgPoints(points: number[]): string {
    const out: string[]=[];
    for(let i=0;i+1<points.length;i+=2) out.push(`${points[i]},${points[i+1]}`);
    return out.join(' ');
}

function themeColor(value: string,role: 'fill'|'stroke'|'text'|'textColor'): string {
    if(!value||value==='transparent') return value||'transparent';
    if(role==='text'&&value===CANVAS_DEFAULT_TEXT) return 'var(--taskas-text)';
    for(let i=0;i<CANVAS_COLORS.length;i++) {
        const p=CANVAS_COLORS[i];
        if(role==='fill'&&value===p.fill) return `var(--cv-pal-${i}-fill)`;
        if(role==='stroke'&&value===p.stroke) return `var(--cv-pal-${i}-stroke)`;
        if(role==='text'&&value===p.text) return `var(--cv-pal-${i}-text)`;
        if(role==='textColor'&&value===p.text) return `var(--cv-pal-${i}-base)`;
    }
    return value;
}

function arrowHeadPoints(x1: number,y1: number,x2: number,y2: number,width: number): string {
    const dx=x2-x1, dy=y2-y1;
    const len=Math.hypot(dx,dy);
    if(len<0.001) return '';
    const ux=dx/len, uy=dy/len;
    const head=Math.max(10,width*3.2);
    const half=Math.max(4.5,width*2.2);
    const bx=x2-ux*head, by=y2-uy*head;
    const p1x=bx-uy*half, p1y=by+ux*half;
    const p2x=bx+uy*half, p2y=by-ux*half;
    return `${x2},${y2} ${p1x},${p1y} ${p2x},${p2y}`;
}

/** Маленькая живая миниатюра холста для левой библиотеки. */
const CanvasThumbnail: React.FC<{data: string}>=({data}) => {
    const d=normalizeCanvasDoc(data);
    const els=d.elements.filter((el) => !el.hidden).slice(0,120);
    if(els.length===0) {
        return <div className="cv-thumb-empty"><CVIcon name="canvas" /></div>;
    }
    let minX=Infinity, minY=Infinity, maxX=-Infinity, maxY=-Infinity;
    for(const el of els) {
        const b=elementBounds(el);
        if(!Number.isFinite(b.x)||!Number.isFinite(b.y)) continue;
        minX=Math.min(minX,b.x);
        minY=Math.min(minY,b.y);
        maxX=Math.max(maxX,b.x+b.w);
        maxY=Math.max(maxY,b.y+b.h);
    }
    if(!Number.isFinite(minX)||!Number.isFinite(minY)) {
        return <div className="cv-thumb-empty"><CVIcon name="canvas" /></div>;
    }
    const pad=20;
    const w=Math.max(1,maxX-minX)+pad*2;
    const h=Math.max(1,maxY-minY)+pad*2;
    return (
        <svg viewBox={`${minX-pad} ${minY-pad} ${w} ${h}`} preserveAspectRatio="xMidYMid meet" aria-hidden="true">
            {els.map((el,idx) => {
                const key=`${el.id}-${idx}`;
                if(isLineElement(el)) {
                    return (
                        <g key={key}>
                            <line
                                x1={el.x1} y1={el.y1} x2={el.x2} y2={el.y2}
                                stroke={themeColor(el.stroke,'stroke')}
                                strokeWidth={1.2}
                                vectorEffect="non-scaling-stroke"
                                strokeLinecap="round"
                            />
                            {el.type==='arrow'&&(
                                <polygon
                                    points={arrowHeadPoints(el.x1,el.y1,el.x2,el.y2,4)}
                                    fill={themeColor(el.stroke,'stroke')}
                                />
                            )}
                        </g>
                    );
                }
                if(el.type==='pen') {
                    return (
                        <polyline
                            key={key}
                            points={svgPoints(el.points)}
                            fill="none"
                            stroke={themeColor(el.stroke,'stroke')}
                            strokeWidth={1.2}
                            vectorEffect="non-scaling-stroke"
                            strokeLinecap="round"
                            strokeLinejoin="round"
                        />
                    );
                }
                if(el.type==='text') {
                    return (
                        <text
                            key={key}
                            x={el.x}
                            y={el.y+el.fontSize}
                            fill={themeColor(el.textColor,'textColor')}
                            fontSize={el.fontSize}
                            fontWeight="600"
                        >{el.text.slice(0,36)}</text>
                    );
                }
                const fill=themeColor(el.fill,'fill');
                const stroke=themeColor(el.stroke,'stroke');
                if(el.type==='ellipse') {
                    return (
                        <ellipse key={key} cx={el.x+el.w/2} cy={el.y+el.h/2} rx={el.w/2} ry={el.h/2}
                            fill={fill} stroke={stroke} strokeWidth={1.2} vectorEffect="non-scaling-stroke" />
                    );
                }
                if(el.type==='diamond') {
                    const pts=`${el.x+el.w/2},${el.y} ${el.x+el.w},${el.y+el.h/2} ${el.x+el.w/2},${el.y+el.h} ${el.x},${el.y+el.h/2}`;
                    return <polygon key={key} points={pts} fill={fill} stroke={stroke} strokeWidth={1.2} vectorEffect="non-scaling-stroke" />;
                }
                return (
                    <rect key={key} x={el.x} y={el.y} width={el.w} height={el.h} rx={el.type==='note'? 10:12}
                        fill={fill} stroke={stroke} strokeWidth={1.2} vectorEffect="non-scaling-stroke" />
                );
            })}
        </svg>
    );
};

function resizeElement(el: CanvasElement, handle: string, world: {x: number; y: number},
    snap: boolean, grid: number): CanvasElement
{
    const snapX=(v: number) => snap ? snapTo(v,grid) : v;
    if(isBoxElement(el)) {
        let x=el.x, y=el.y, w=el.w, h=el.h;
        const right=x+w, bottom=y+h;
        const sx=snapX(world.x), sy=snapX(world.y);
        if(handle.includes('e')) w=Math.max(MIN_BOX,sx-x);
        if(handle.includes('w')) { const nx=Math.min(sx,right-MIN_BOX); x=nx; w=right-nx; }
        if(handle.includes('s')) h=Math.max(MIN_BOX,sy-y);
        if(handle.includes('n')) { const ny=Math.min(sy,bottom-MIN_BOX); y=ny; h=bottom-ny; }
        return {...el,x,y,w,h};
    }
    if(isLineElement(el)) {
        let {x1,y1,x2,y2}=el;
        if(handle==='a') { x1=snapX(world.x); y1=snapX(world.y); }
        else if(handle==='b') { x2=snapX(world.x); y2=snapX(world.y); }
        return {...el,x1,y1,x2,y2};
    }
    return el;
}

interface Draft {
    tool: CanvasTool;
    startX: number;
    startY: number;
    x: number;
    y: number;
    points?: number[];
}

type DragState=
    |{kind: 'pan'; startX: number; startY: number; startPan: {x: number; y: number}}
    |{kind: 'move'; id: string; startPoint: {x: number; y: number}; startEl: CanvasElement; startDoc: CanvasDoc}
    |{kind: 'resize'; id: string; handle: string; startEl: CanvasElement; startDoc: CanvasDoc}
    |{kind: 'create'; tool: CanvasTool; startDoc: CanvasDoc};

// =============================================================
// Компонент
// =============================================================

const CanvasPanel: React.FC<Props>=({disabled,onActiveTitleChange}) => {
    const {canvases,loading,error,saveCanvas,deleteCanvas}=useCanvases();
    const {status: syncStatus}=useSyncStatus();

    const [tool,setTool]=useState<CanvasTool>('select');
    const [activeId,setActiveId]=useState<string|null>(null);
    const [doc,setDoc]=useState<CanvasDoc>(emptyCanvasDoc());
    const [title,setTitle]=useState('');
    const [selectedId,setSelectedId]=useState<string|null>(null);
    const [editingId,setEditingId]=useState<string|null>(null);
    const [draft,setDraft]=useState<Draft|null>(null);
    const [pan,setPan]=useState({x: 0,y: 0});
    const [zoom,setZoom]=useState(1);
    const [historyVersion,setHistoryVersion]=useState(0);
    const [showNewCanvas,setShowNewCanvas]=useState(false);
    const [confirmDelete,setConfirmDelete]=useState(false);
    const [canvasFilter,setCanvasFilter]=useState('');

    const viewportRef=useRef<HTMLDivElement|null>(null);
    const docRef=useRef(doc);
    const titleRef=useRef(title);
    const activeIdRef=useRef<string|null>(null);
    const panRef=useRef(pan);
    const zoomRef=useRef(zoom);
    const dragRef=useRef<DragState|null>(null);
    const historyRef=useRef<{past: CanvasDoc[]; future: CanvasDoc[]}>({past: [],future: []});
    const fieldSnapshotRef=useRef<CanvasDoc|null>(null);
    const saveTimerRef=useRef<number|null>(null);
    const lastSavedFullRef=useRef('');
    const lastSavedDataRef=useRef('');
    const lastSeenDataRef=useRef('');
    const loadedIdRef=useRef<string|null>(null);
    const pendingNewIdRef=useRef<string|null>(null);
    const flushSaveRef=useRef<()=>void>(()=>{});
    const keyHandlerRef=useRef<(e: KeyboardEvent)=>void>(()=>{});

    useEffect(() => { docRef.current=doc; },[doc]);
    useEffect(() => { titleRef.current=title; },[title]);
    useEffect(() => { activeIdRef.current=activeId; },[activeId]);
    useEffect(() => { panRef.current=pan; },[pan]);
    useEffect(() => { zoomRef.current=zoom; },[zoom]);

    const activeRecord=canvases.find((c) => c.id===activeId)??null;
    const ready=!!activeRecord&&loadedIdRef.current===activeRecord.id;

    const applyDocLive=(next: CanvasDoc) => {
        docRef.current=next;
        setDoc(next);
    };

    const pushHistory=(snapshot: CanvasDoc) => {
        const h=historyRef.current;
        h.past.push(snapshot);
        if(h.past.length>100) h.past.shift();
        h.future=[];
        setHistoryVersion((v) => v+1);
    };

    const resetHistory=() => {
        historyRef.current={past: [],future: []};
        setHistoryVersion((v) => v+1);
    };

    const loadFromRecord=(rec: CanvasRecord,resetView: boolean) => {
        const d=normalizeCanvasDoc(rec.data);
        const json=JSON.stringify(d);
        docRef.current=d;
        setDoc(d);
        titleRef.current=rec.title;
        setTitle(rec.title);
        loadedIdRef.current=rec.id;
        lastSeenDataRef.current=rec.data;
        lastSavedDataRef.current=json;
        lastSavedFullRef.current=json+'\u0000'+rec.title;
        fieldSnapshotRef.current=null;
        dragRef.current=null;
        setDraft(null);
        resetHistory();
        setEditingId(null);
        setSelectedId((prev) => resetView? null : (prev&&d.elements.some((e) => e.id===prev)? prev:null));
        if(resetView) {
            panRef.current={x: 0,y: 0};
            zoomRef.current=1;
            setPan({x: 0,y: 0});
            setZoom(1);
            setTool('select');
        }
    };

    const finishFieldEdit=() => {
        const snapshot=fieldSnapshotRef.current;
        fieldSnapshotRef.current=null;
        if(snapshot&&JSON.stringify(snapshot)!==JSON.stringify(docRef.current)) {
            pushHistory(snapshot);
        }
    };

    const beginFieldEdit=() => {
        if(fieldSnapshotRef.current===null) fieldSnapshotRef.current=docRef.current;
    };

    const commitDoc=(updater: (prev: CanvasDoc)=>CanvasDoc) => {
        const prev=docRef.current;
        const next=updater(prev);
        if(JSON.stringify(prev)===JSON.stringify(next)) return;
        pushHistory(prev);
        applyDocLive(next);
    };

    const flushSaveNow=() => {
        if(saveTimerRef.current!==null) {
            window.clearTimeout(saveTimerRef.current);
            saveTimerRef.current=null;
        }
        const id=activeIdRef.current;
        if(!id||loadedIdRef.current!==id) return;
        const dataJson=JSON.stringify(docRef.current);
        const full=dataJson+'\u0000'+titleRef.current;
        if(full===lastSavedFullRef.current) return;
        lastSavedFullRef.current=full;
        lastSavedDataRef.current=dataJson;
        saveCanvas({id,title: titleRef.current,data: dataJson,modified: ''});
    };
    flushSaveRef.current=flushSaveNow;

    useEffect(() => {
        return () => { flushSaveRef.current(); };
    },[]);

    // Закрытие/скрытие окна не должно терять последние правки в пределах
    // debounce: немедленно отправляем документ на сохранение.
    useEffect(() => {
        const flush=() => { flushSaveRef.current(); };
        const onVisibility=() => {
            if(document.visibilityState==='hidden') flush();
        };
        window.addEventListener('pagehide',flush);
        window.addEventListener('beforeunload',flush);
        document.addEventListener('visibilitychange',onVisibility);
        return () => {
            window.removeEventListener('pagehide',flush);
            window.removeEventListener('beforeunload',flush);
            document.removeEventListener('visibilitychange',onVisibility);
        };
    },[]);

    // ---- Выбор активного холста / внешние обновления из store ----
    useEffect(() => {
        if(pendingNewIdRef.current) {
            const pending=pendingNewIdRef.current;
            if(canvases.some((c) => c.id===pending)) {
                pendingNewIdRef.current=null;
                activeIdRef.current=pending;
                setActiveId(pending);
                return;
            }
        }
        if(canvases.length===0) {
            if(activeId!==null||loadedIdRef.current!==null) {
                activeIdRef.current=null;
                loadedIdRef.current=null;
                setActiveId(null);
                const empty=emptyCanvasDoc();
                docRef.current=empty;
                setDoc(empty);
                titleRef.current='';
                setTitle('');
                lastSavedFullRef.current='';
                lastSavedDataRef.current='';
                lastSeenDataRef.current='';
                fieldSnapshotRef.current=null;
                dragRef.current=null;
                setDraft(null);
                setSelectedId(null);
                setEditingId(null);
                resetHistory();
            }
            return;
        }
        if(!activeId) {
            const id=canvases[0].id;
            activeIdRef.current=id;
            setActiveId(id);
            return;
        }
        const rec=canvases.find((c) => c.id===activeId);
        if(!rec) {
            const id=canvases[0].id;
            activeIdRef.current=id;
            setActiveId(id);
            return;
        }
        if(loadedIdRef.current!==activeId) {
            loadFromRecord(rec,true);
            return;
        }
        if(rec.data!==lastSeenDataRef.current) {
            lastSeenDataRef.current=rec.data;
            const localData=JSON.stringify(docRef.current);
            const clean=localData===lastSavedDataRef.current;
            if(clean&&rec.data!==localData) {
                loadFromRecord(rec,false);
                return;
            }
            if(clean&&rec.title!==titleRef.current) {
                titleRef.current=rec.title;
                setTitle(rec.title);
                lastSavedFullRef.current=localData+'\u0000'+rec.title;
            }
        }
        else if(rec.title!==titleRef.current) {
            const localData=JSON.stringify(docRef.current);
            if(localData===lastSavedDataRef.current) {
                titleRef.current=rec.title;
                setTitle(rec.title);
                lastSavedFullRef.current=localData+'\u0000'+rec.title;
            }
        }
    },[canvases,activeId]);

    // ---- Автосохранение (debounce) ----
    useEffect(() => {
        if(!activeId||loadedIdRef.current!==activeId) return;
        const dataJson=JSON.stringify(doc);
        const full=dataJson+'\u0000'+title;
        if(full===lastSavedFullRef.current) return;
        if(saveTimerRef.current!==null) window.clearTimeout(saveTimerRef.current);
        saveTimerRef.current=window.setTimeout(() => {
            saveTimerRef.current=null;
            if(activeIdRef.current!==activeId||loadedIdRef.current!==activeId) return;
            lastSavedFullRef.current=full;
            lastSavedDataRef.current=dataJson;
            saveCanvas({id: activeId,title,data: dataJson,modified: ''});
        },SAVE_DEBOUNCE_MS);
        return () => {
            if(saveTimerRef.current!==null) {
                window.clearTimeout(saveTimerRef.current);
                saveTimerRef.current=null;
            }
        };
    },[doc,title,activeId,saveCanvas]);

    // ---- Колесо мыши: Ctrl — масштаб, без Ctrl — панорама ----
    useEffect(() => {
        if(!ready) return;
        const el=viewportRef.current;
        if(!el) return;
        const onWheel=(e: WheelEvent) => {
            e.preventDefault();
            if(e.ctrlKey||e.metaKey) {
                const rect=el.getBoundingClientRect();
                const mx=e.clientX-rect.left, my=e.clientY-rect.top;
                const z=zoomRef.current;
                const nz=Math.min(2,Math.max(0.4,z*Math.exp(-e.deltaY*0.0015)));
                if(Math.abs(nz-z)<0.0001) return;
                const p=panRef.current;
                const wx=(mx-p.x)/z, wy=(my-p.y)/z;
                const np={x: mx-wx*nz,y: my-wy*nz};
                zoomRef.current=nz;
                panRef.current=np;
                setZoom(nz);
                setPan(np);
            }
            else {
                const p=panRef.current;
                const np={x: p.x-e.deltaX,y: p.y-e.deltaY};
                panRef.current=np;
                setPan(np);
            }
        };
        el.addEventListener('wheel',onWheel,{passive: false});
        return () => el.removeEventListener('wheel',onWheel);
    },[ready]);

    // ---- Заголовок в статусбаре ----
    useEffect(() => {
        onActiveTitleChange?.(activeId? (title||t('lng_canvas_untitled')):null);
    },[activeId,title,onActiveTitleChange]);

    useEffect(() => {
        const onKey=(e: KeyboardEvent) => keyHandlerRef.current(e);
        window.addEventListener('keydown',onKey);
        return () => window.removeEventListener('keydown',onKey);
    },[]);

    // =============================================================
    // Операции с документом
    // =============================================================

    const undo=() => {
        const h=historyRef.current;
        if(h.past.length===0) return;
        const prev=h.past.pop() as CanvasDoc;
        const cur=docRef.current;
        h.future.unshift(cur);
        if(h.future.length>100) h.future.pop();
        fieldSnapshotRef.current=null;
        applyDocLive(prev);
        setEditingId(null);
        setSelectedId((sel) => sel&&prev.elements.some((el) => el.id===sel)? sel:null);
        setHistoryVersion((v) => v+1);
    };

    const redo=() => {
        const h=historyRef.current;
        if(h.future.length===0) return;
        const next=h.future.shift() as CanvasDoc;
        const cur=docRef.current;
        h.past.push(cur);
        if(h.past.length>100) h.past.shift();
        fieldSnapshotRef.current=null;
        applyDocLive(next);
        setEditingId(null);
        setSelectedId((sel) => sel&&next.elements.some((el) => el.id===sel)? sel:null);
        setHistoryVersion((v) => v+1);
    };

    const deleteElement=(id: string) => {
        commitDoc((prev) => ({...prev,elements: prev.elements.filter((el) => el.id!==id)}));
        setSelectedId((sel) => sel===id? null:sel);
        setEditingId((cur) => cur===id? null:cur);
    };

    keyHandlerRef.current=(e: KeyboardEvent) => {
        const target=e.target as HTMLElement|null;
        if(target&&typeof target.closest==='function'&&
            target.closest('input,textarea,select,[contenteditable="true"]')) return;
        const mod=e.ctrlKey||e.metaKey;
        if(e.key==='Escape') {
            if(dragRef.current&&dragRef.current.kind!=='pan') {
                const drag=dragRef.current;
                dragRef.current=null;
                setDraft(null);
                if(drag.kind==='move'||drag.kind==='resize') applyDocLive(drag.startDoc);
                e.preventDefault();
                return;
            }
            if(editingId) { setEditingId(null); finishFieldEdit(); e.preventDefault(); return; }
            if(selectedId) { setSelectedId(null); e.preventDefault(); }
            return;
        }
        if((e.key==='Delete'||e.key==='Backspace')&&selectedId) {
            e.preventDefault();
            deleteElement(selectedId);
            return;
        }
        if(mod&&e.key.toLowerCase()==='z') {
            e.preventDefault();
            if(e.shiftKey) redo(); else undo();
            return;
        }
        if(mod&&e.key.toLowerCase()==='y') {
            e.preventDefault();
            redo();
        }
    };

    const toggleSnap=() => {
        commitDoc((prev) => ({...prev,grid: {...prev.grid,snap: !prev.grid.snap}}));
    };

    const selectCanvas=(id: string) => {
        if(id===activeId) return;
        flushSaveNow();
        activeIdRef.current=id;
        fieldSnapshotRef.current=null;
        setEditingId(null);
        setActiveId(id);
    };

    const createCanvas=(name: string) => {
        flushSaveNow();
        setCanvasFilter('');
        const id=createCanvasId();
        const d=emptyCanvasDoc();
        pendingNewIdRef.current=id;
        saveCanvas({id,title: name,data: JSON.stringify(d),modified: ''});
    };

    const requestDelete=() => {
        if(!activeId) return;
        if(saveTimerRef.current!==null) {
            window.clearTimeout(saveTimerRef.current);
            saveTimerRef.current=null;
        }
        loadedIdRef.current=null;
        deleteCanvas(activeId);
        setConfirmDelete(false);
        setSelectedId(null);
        setEditingId(null);
    };

    const toggleHidden=(id: string) => {
        const el=docRef.current.elements.find((x) => x.id===id);
        if(!el) return;
        commitDoc((prev) => ({...prev,elements: prev.elements.map((x) => x.id===id? {...x,hidden: !x.hidden}:x)}));
        if(selectedId===id&&!el.hidden) setSelectedId(null);
    };

    // =============================================================
    // Свойства выбранного элемента
    // =============================================================

    const selected=selectedId? doc.elements.find((el) => el.id===selectedId)??null:null;

    const selectedChanged=(updater: (el: CanvasElement)=>CanvasElement) => {
        if(!selectedId) return;
        applyDocLive({...docRef.current,elements: docRef.current.elements.map((el) => el.id===selectedId? updater(el):el)});
    };

    const commitSelected=(updater: (el: CanvasElement)=>CanvasElement) => {
        if(!selectedId) return;
        commitDoc((prev) => ({...prev,elements: prev.elements.map((el) => el.id===selectedId? updater(el):el)}));
    };

    const commitBoxField=(field: 'x'|'y'|'w'|'h',value: number) => {
        if(!selectedId) return;
        commitDoc((prev) => ({...prev,elements: prev.elements.map((el) => {
            if(el.id!==selectedId||!isBoxElement(el)) return el;
            let v=value;
            if(prev.grid.snap) v=snapTo(v,prev.grid.size);
            if(field==='w'||field==='h') v=Math.max(MIN_BOX,v);
            const next: CanvasBoxElement={...el};
            next[field]=v;
            return next;
        })}));
    };

    const commitLineField=(field: 'x1'|'y1'|'x2'|'y2',value: number) => {
        if(!selectedId) return;
        commitDoc((prev) => ({...prev,elements: prev.elements.map((el) => {
            if(el.id!==selectedId||!isLineElement(el)) return el;
            const next={...el};
            next[field]=prev.grid.snap? snapTo(value,prev.grid.size):value;
            return next;
        })}));
    };

    const commitStrokeWidth=(value: number) => {
        commitSelected((el) => ({...el,strokeWidth: Math.max(0.5,Math.min(24,value))}));
    };

    // =============================================================
    // Создание и перетаскивание
    // =============================================================

    const getWorld=(clientX: number,clientY: number) => {
        const rect=viewportRef.current?.getBoundingClientRect();
        if(!rect) return {x: 0,y: 0};
        return {
            x: (clientX-rect.left-panRef.current.x)/zoomRef.current,
            y: (clientY-rect.top-panRef.current.y)/zoomRef.current,
        };
    };

    const hitLinear=(x: number,y: number): string|null => {
        const threshold=8/zoomRef.current;
        const els=docRef.current.elements;
        for(let i=els.length-1;i>=0;i--) {
            const el=els[i];
            if(el.hidden) continue;
            if(isLineElement(el)) {
                if(distanceToSegment(x,y,el.x1,el.y1,el.x2,el.y2)<=threshold+el.strokeWidth/2) return el.id;
            }
            else if(el.type==='pen') {
                for(let j=0;j+3<el.points.length;j+=2) {
                    if(distanceToSegment(x,y,el.points[j],el.points[j+1],el.points[j+2],el.points[j+3])<=threshold+el.strokeWidth/2) return el.id;
                }
            }
        }
        return null;
    };

    const capturePointer=(e: React.PointerEvent<HTMLDivElement>) => {
        try { e.currentTarget.setPointerCapture(e.pointerId); } catch { /* pointer уже не активен */ }
    };

    const onCanvasPointerDown=(e: React.PointerEvent<HTMLDivElement>) => {
        if(e.button!==0&&e.button!==1) return;
        const target=e.target as HTMLElement;
        if(target.closest('textarea,input,select,button,[contenteditable="true"]')) return;
        if(fieldSnapshotRef.current) { finishFieldEdit(); setEditingId(null); }
        if(e.button===1||tool==='pan') {
            dragRef.current={kind: 'pan',startX: e.clientX,startY: e.clientY,startPan: {...panRef.current}};
            capturePointer(e);
            e.preventDefault();
            return;
        }
        const world=getWorld(e.clientX,e.clientY);
        const current=docRef.current;
        const handleNode=target.closest<HTMLElement>('[data-handle]');
        const elNode=target.closest<HTMLElement>('[data-el-id]');
        if(tool==='eraser') {
            const id=elNode?.dataset.elId??hitLinear(world.x,world.y);
            if(id) deleteElement(id);
            return;
        }
        if(tool==='select') {
            if(handleNode&&selectedId) {
                const el=current.elements.find((x) => x.id===selectedId);
                if(!el) return;
                dragRef.current={kind: 'resize',id: el.id,handle: handleNode.dataset.handle??'',startEl: el,startDoc: current};
                capturePointer(e);
                e.preventDefault();
                return;
            }
            if(elNode) {
                const id=elNode.dataset.elId??'';
                const el=current.elements.find((x) => x.id===id);
                if(!el) return;
                setSelectedId(id);
                dragRef.current={kind: 'move',id,startPoint: world,startEl: el,startDoc: current};
                capturePointer(e);
                e.preventDefault();
                return;
            }
            const hit=hitLinear(world.x,world.y);
            if(hit) {
                const el=current.elements.find((x) => x.id===hit);
                if(el) {
                    setSelectedId(hit);
                    dragRef.current={kind: 'move',id: hit,startPoint: world,startEl: el,startDoc: current};
                    capturePointer(e);
                    e.preventDefault();
                    return;
                }
            }
            setSelectedId(null);
            return;
        }
        if(CREATE_TOOLS.indexOf(tool)>=0) {
            setSelectedId(null);
            setEditingId(null);
            const start=current.grid.snap
                ? {x: snapTo(world.x,current.grid.size),y: snapTo(world.y,current.grid.size)}
                : world;
            setDraft({
                tool,
                startX: start.x,startY: start.y,x: start.x,y: start.y,
                points: tool==='pen'? [start.x,start.y]:undefined,
            });
            dragRef.current={kind: 'create',tool,startDoc: current};
            capturePointer(e);
            e.preventDefault();
        }
    };

    const onCanvasPointerMove=(e: React.PointerEvent<HTMLDivElement>) => {
        const drag=dragRef.current;
        if(!drag) return;
        if(drag.kind==='pan') {
            const np={x: drag.startPan.x+(e.clientX-drag.startX),y: drag.startPan.y+(e.clientY-drag.startY)};
            panRef.current=np;
            setPan(np);
            return;
        }
        const current=docRef.current;
        const world=getWorld(e.clientX,e.clientY);
        const grid=current.grid;
        const pt=grid.snap? {x: snapTo(world.x,grid.size),y: snapTo(world.y,grid.size)}:world;
        if(drag.kind==='move') {
            const moved=moveElement(drag.startEl,world.x-drag.startPoint.x,world.y-drag.startPoint.y,grid.snap,grid.size);
            applyDocLive({...current,elements: current.elements.map((el) => el.id===drag.id? moved:el)});
            return;
        }
        if(drag.kind==='resize') {
            const resized=resizeElement(drag.startEl,drag.handle,world,grid.snap,grid.size);
            applyDocLive({...current,elements: current.elements.map((el) => el.id===drag.id? resized:el)});
            return;
        }
        if(drag.kind==='create') {
            setDraft((prev) => {
                if(!prev) return prev;
                if(prev.tool==='pen') {
                    const pts=prev.points??[];
                    const lx=pts[pts.length-2]??prev.startX;
                    const ly=pts[pts.length-1]??prev.startY;
                    const minStep=grid.snap? grid.size*0.6:1.5/zoomRef.current;
                    if(Math.hypot(pt.x-lx,pt.y-ly)<minStep) return prev;
                    if(pts.length>=16000) return prev;
                    return {...prev,x: pt.x,y: pt.y,points: [...pts,pt.x,pt.y]};
                }
                return {...prev,x: pt.x,y: pt.y};
            });
        }
    };

    const finishPointer=(e: React.PointerEvent<HTMLDivElement>,cancelled: boolean) => {
        const drag=dragRef.current;
        if(!drag) return;
        dragRef.current=null;
        try {
            if(e.currentTarget.hasPointerCapture(e.pointerId)) e.currentTarget.releasePointerCapture(e.pointerId);
        } catch { /* pointer уже отпущен */ }
        if(drag.kind==='pan') return;
        if(drag.kind==='move'||drag.kind==='resize') {
            if(cancelled) { applyDocLive(drag.startDoc); return; }
            if(JSON.stringify(drag.startDoc)!==JSON.stringify(docRef.current)) pushHistory(drag.startDoc);
            return;
        }
        if(drag.kind==='create') {
            const d=draft;
            setDraft(null);
            if(cancelled||!d) return;
            let el: CanvasElement|null=null;
            if(d.tool==='pen') {
                if(d.points&&d.points.length>=4) el=makePenElement(d.points,0);
            }
            else if(d.tool==='line'||d.tool==='arrow') {
                if(Math.hypot(d.x-d.startX,d.y-d.startY)>=4) el=makeLineElement(d.tool,d.startX,d.startY,d.x,d.y,0);
            }
            else {
                let x=Math.min(d.startX,d.x);
                let y=Math.min(d.startY,d.y);
                let w=Math.abs(d.x-d.startX);
                let h=Math.abs(d.y-d.startY);
                if(w<8||h<8) {
                    x=d.startX;
                    y=d.startY;
                    if(d.tool==='note') { w=220; h=120; }
                    else if(d.tool==='text') { w=220; h=60; }
                    else { w=180; h=80; }
                }
                const type=d.tool as CanvasBoxType;
                const text=type==='text'? t('lng_canvas_shape_text') : (type==='note'? t('lng_canvas_shape_note'):'');
                el=makeBoxElement(type,x,y,w,h,text,0);
            }
            if(!el) return;
            const created=el;
            commitDoc((prev) => ({...prev,elements: [...prev.elements,created]}));
            setSelectedId(created.id);
            if(created.type==='text'||created.type==='note') {
                setEditingId(created.id);
            }
            return;
        }
    };

    const onCanvasDoubleClick=(e: React.MouseEvent<HTMLDivElement>) => {
        const target=e.target as HTMLElement;
        if(target.closest('textarea,input,select,button,[contenteditable="true"]')) return;
        const elNode=target.closest<HTMLElement>('[data-el-id]');
        if(!elNode) return;
        const id=elNode.dataset.elId??'';
        const el=docRef.current.elements.find((x) => x.id===id);
        if(!el||!isBoxElement(el)) return;
        setSelectedId(id);
        setEditingId(id);
        e.preventDefault();
    };

    const zoomBy=(factor: number) => {
        const vp=viewportRef.current;
        const z=zoomRef.current;
        const nz=Math.min(2,Math.max(0.4,z*factor));
        if(Math.abs(nz-z)<0.0001) return;
        let cx=0, cy=0;
        if(vp) {
            const r=vp.getBoundingClientRect();
            cx=r.width/2;
            cy=r.height/2;
        }
        const p=panRef.current;
        const wx=(cx-p.x)/z;
        const wy=(cy-p.y)/z;
        const np={x: cx-wx*nz,y: cy-wy*nz};
        zoomRef.current=nz;
        panRef.current=np;
        setZoom(nz);
        setPan(np);
    };

    // =============================================================
    // Рендер: вычисляемые подписи/состояния
    // =============================================================

    const canUndo=historyRef.current.past.length>0;
    const canRedo=historyRef.current.future.length>0;
    const zoomPercent=Math.round(zoom*100);

    let syncStateText=t('lng_canvas_sync_auto');
    if(syncStatus?.offline) syncStateText=t('lng_offline_data_stored_local_database');
    else if(syncStatus&&syncStatus.stage>=1&&syncStatus.stage<=6) syncStateText=t('lng_syncing');
    else if(syncStatus?.stage===8) syncStateText=syncStatus.errorText||t('lng_sync_error');
    else if(syncStatus?.haveLastSync&&syncStatus.lastSyncHms) {
        syncStateText=t('lng_synced_at',{time: syncStatus.lastSyncHms});
    }

    const toolButtons=TOOL_ORDER.map((id) => (
        <button
            key={id}
            type="button"
            className={`cv-tool${tool===id? ' active':''}`}
            title={t(TOOL_LABEL[id])}
            aria-label={t(TOOL_LABEL[id])}
            aria-pressed={tool===id}
            onClick={() => setTool(id)}
        >
            <CVIcon name={TOOL_ICON[id]} />
        </button>
    ));

    const shapeTiles=SHAPE_TILES.map((tile) => (
        <button
            key={tile.tool}
            type="button"
            className={`cv-shape-tile${tool===tile.tool? ' active':''}`}
            title={t(TOOL_LABEL[tile.tool])}
            aria-pressed={tool===tile.tool}
            onClick={() => setTool(tile.tool)}
        >
            <CVIcon name={tile.icon} />
            <span>{t(tile.labelKey)}</span>
        </button>
    ));

    const layers=[...doc.elements].reverse().map((el) => {
        const label=(isBoxElement(el)&&el.text.trim())
            ? el.text.trim().split('\n')[0]
            : t(ELEMENT_LABEL[el.type]);
        return (
            <div
                key={el.id}
                role="button"
                tabIndex={0}
                className={`cv-layer${selectedId===el.id? ' active':''}${el.hidden? ' hidden':''}`}
                onClick={() => setSelectedId(el.id)}
                onKeyDown={(e) => {
                    if(e.key==='Enter'||e.key===' ') {
                        e.preventDefault();
                        setSelectedId(el.id);
                    }
                }}
            >
                <CVIcon name={ELEMENT_ICON[el.type]} />
                <span>{label}</span>
                <button
                    type="button"
                    className="cv-layer-eye"
                    title={t(el.hidden? 'lng_canvas_layer_show':'lng_canvas_layer_hide')}
                    aria-label={t(el.hidden? 'lng_canvas_layer_show':'lng_canvas_layer_hide')}
                    onClick={(e) => {e.stopPropagation(); toggleHidden(el.id);}}
                >
                    <CVIcon name={el.hidden? 'eye-off':'eye'} />
                </button>
            </div>
        );
    });

    const renderBox=(el: CanvasBoxElement) => {
        const isSelected=el.id===selectedId;
        const isEditing=el.id===editingId;
        const style: React.CSSProperties={
            left: el.x,
            top: el.y,
            width: el.w,
            height: el.h,
            fontSize: el.fontSize,
            color: themeColor(el.textColor,el.type==='text'? 'textColor':'text'),
        };
        if(el.type==='rect'||el.type==='note') {
            style.backgroundColor=themeColor(el.fill,'fill');
            style.borderColor=themeColor(el.stroke,'stroke');
            style.borderWidth=el.strokeWidth;
            style.borderStyle='solid';
        }
        else if(el.type==='ellipse') {
            style.backgroundColor=themeColor(el.fill,'fill');
            style.borderColor=themeColor(el.stroke,'stroke');
            style.borderWidth=el.strokeWidth;
            style.borderStyle='solid';
        }
        return (
            <div
                key={el.id}
                data-el-id={el.id}
                className={`cv-el cv-el-${el.type}${isSelected? ' selected':''}${isEditing? ' editing':''}`}
                style={style}
            >
                {el.type==='diamond'&&(
                    <svg className="cv-diamond" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">
                        <polygon
                            points="50,2 98,50 50,98 2,50"
                            fill={themeColor(el.fill,'fill')}
                            stroke={themeColor(el.stroke,'stroke')}
                            strokeWidth={Math.max(1,el.strokeWidth)}
                            vectorEffect="non-scaling-stroke"
                        />
                    </svg>
                )}
                {isEditing? (
                    <textarea
                        className="cv-el-editor"
                        value={el.text}
                        placeholder={t('lng_canvas_text_placeholder')}
                        autoFocus
                        onChange={(ev) => selectedChanged((cur) => isBoxElement(cur)? {...cur,text: ev.target.value}:cur)}
                        onFocus={(ev) => { beginFieldEdit(); ev.currentTarget.select(); }}
                        onBlur={() => { finishFieldEdit(); setEditingId(null); }}
                        onPointerDown={(ev) => ev.stopPropagation()}
                        onDoubleClick={(ev) => ev.stopPropagation()}
                        onKeyDown={(ev) => {
                            if(ev.key==='Escape') {
                                ev.preventDefault();
                                ev.stopPropagation();
                                ev.currentTarget.blur();
                            }
                        }}
                    />
                ):(
                    <span className="cv-el-label">{el.text}</span>
                )}
                {isSelected&&tool==='select'&&!isEditing&&!el.hidden&&(
                    <>
                        <span className="cv-handle nw" data-handle="nw" data-handle-id={el.id} />
                        <span className="cv-handle ne" data-handle="ne" data-handle-id={el.id} />
                        <span className="cv-handle sw" data-handle="sw" data-handle-id={el.id} />
                        <span className="cv-handle se" data-handle="se" data-handle-id={el.id} />
                    </>
                )}
            </div>
        );
    };

    const visible=doc.elements.filter((el) => !el.hidden);
    const boxes=visible.filter(isBoxElement);
    const lines=visible.filter(isLineElement);
    const pens=visible.filter((el): el is CanvasPenElement => el.type==='pen');

    const draftRect=() => {
        if(!draft||draft.tool==='pen'||draft.tool==='line'||draft.tool==='arrow') return null;
        const x=Math.min(draft.startX,draft.x);
        const y=Math.min(draft.startY,draft.y);
        const w=Math.abs(draft.x-draft.startX);
        const h=Math.abs(draft.y-draft.startY);
        if(w<2&&h<2) return null;
        return (
            <div
                className={`cv-draft cv-draft-${draft.tool}`}
                style={{left: x,top: y,width: Math.max(1,w),height: Math.max(1,h)}}
            />
        );
    };

    const canvasFilterNorm=canvasFilter.trim().toLowerCase();
    const filteredCanvases=canvases.filter((c) => {
        if(!canvasFilterNorm) return true;
        return (c.title||t('lng_canvas_untitled')).toLowerCase().includes(canvasFilterNorm);
    });
    const emptyState=!loading&&canvases.length===0;
    const loadingState=!emptyState&&!ready;

    const deleteName=activeRecord?.title||t('lng_canvas_untitled');

    return (
        <div
            className={`cv-panel${disabled? ' cv-busy':''}`}
            aria-busy={disabled||undefined}
            data-history={historyVersion}
        >
            {emptyState&&(
                <div className="cv-empty">
                    <div className="cv-empty-icon"><CVIcon name="canvas" /></div>
                    <div className="cv-empty-title">{t('lng_canvas_empty_title')}</div>
                    <div className="cv-empty-text">{t('lng_canvas_empty_text')}</div>
                    <button type="button" className="cv-empty-button" onClick={() => setShowNewCanvas(true)}>
                        <CVIcon name="plus" />
                        {t('lng_canvas_create_first')}
                    </button>
                </div>
            )}
            {loadingState&&!emptyState&&(
                <div className="cv-loading">{t('lng_canvas_loading')}</div>
            )}
            {ready&&activeRecord&&(
                <>
                    <div className="cv-topbar">
                        <div className="cv-title-wrap">
                            <div className="cv-title-icon"><CVIcon name="canvas" /></div>
                            <div className="cv-title-block">
                                <div className="cv-kicker">{t('lng_canvas_schemes')}</div>
                                <input
                                    className="cv-title-input"
                                    value={title}
                                    maxLength={120}
                                    placeholder={t('lng_canvas_untitled')}
                                    aria-label={t('lng_name')}
                                    onChange={(e) => {titleRef.current=e.target.value; setTitle(e.target.value);}}
                                />
                            </div>
                        </div>
                        <div className="cv-toolbar">
                            {toolButtons}
                            <span className="cv-sep" />
                            <button
                                type="button"
                                className="cv-tool"
                                title={t('lng_undo_ctrl_z')}
                                aria-label={t('lng_undo_ctrl_z')}
                                disabled={!canUndo}
                                onClick={undo}
                            ><CVIcon name="undo" /></button>
                            <button
                                type="button"
                                className="cv-tool"
                                title={t('lng_redo_ctrl_y')}
                                aria-label={t('lng_redo_ctrl_y')}
                                disabled={!canRedo}
                                onClick={redo}
                            ><CVIcon name="redo" /></button>
                        </div>
                        <div className="cv-right-tools">
                            <button
                                type="button"
                                className={`cv-snap${doc.grid.snap? ' active':''}`}
                                aria-pressed={doc.grid.snap}
                                title={t(doc.grid.snap? 'lng_canvas_snap_enabled':'lng_canvas_snap_disabled')}
                                onClick={toggleSnap}
                            >
                                <CVIcon name="magnet" />
                                {t('lng_canvas_snap')}
                            </button>
                            <span className="cv-grid-size" title={t('lng_canvas_grid')}>{doc.grid.size} px</span>
                            <div className="cv-zoom">
                                <button type="button" className="cv-zoom-btn" title={t('lng_canvas_zoom_out')} onClick={() => zoomBy(1/1.15)}><CVIcon name="zoom-out" /></button>
                                <span className="cv-zoom-value">{zoomPercent}%</span>
                                <button type="button" className="cv-zoom-btn" title={t('lng_canvas_zoom_in')} onClick={() => zoomBy(1.15)}><CVIcon name="zoom-in" /></button>
                            </div>
                            <button
                                type="button"
                                className="cv-icon-btn cv-trash"
                                title={t('lng_canvas_delete')}
                                aria-label={t('lng_canvas_delete')}
                                onClick={() => setConfirmDelete(true)}
                            ><CVIcon name="trash" /></button>
                        </div>
                    </div>
                    <div className="cv-body">
                        <aside className="cv-library">
                            <div className="cv-library-head">
                                <div>
                                    <div className="cv-library-title">{t('lng_canvas_list_title')}</div>
                                    <div className="cv-library-count">{canvases.length}</div>
                                </div>
                                <button
                                    type="button"
                                    className="cv-library-add"
                                    title={t('lng_new_canvas')}
                                    aria-label={t('lng_new_canvas')}
                                    onClick={() => setShowNewCanvas(true)}
                                ><CVIcon name="plus" /></button>
                            </div>
                            <div className="cv-library-search">
                                <CVIcon name="search" />
                                <input
                                    className="cv-library-search-input"
                                    value={canvasFilter}
                                    placeholder={t('lng_canvas_search_placeholder')}
                                    aria-label={t('lng_canvas_search_placeholder')}
                                    onChange={(e) => setCanvasFilter(e.target.value)}
                                />
                            </div>
                            <div className="cv-library-section">{t('lng_canvas_all')}</div>
                            <div className="cv-library-list">
                                {filteredCanvases.map((c) => (
                                    <button
                                        key={c.id}
                                        type="button"
                                        className={`cv-library-item${c.id===activeId? ' active':''}`}
                                        onClick={() => selectCanvas(c.id)}
                                    >
                                        <span className="cv-canvas-thumb"><CanvasThumbnail data={c.data} /></span>
                                        <span className="cv-library-info">
                                            <span className="cv-library-name">{c.title||t('lng_canvas_untitled')}</span>
                                            <span className="cv-library-meta"><span className="cv-mini-dot" />{t('lng_saved_locally')}</span>
                                        </span>
                                    </button>
                                ))}
                                {filteredCanvases.length===0&&(
                                    <div className="cv-library-empty">{t('lng_canvas_nothing_found')}</div>
                                )}
                            </div>
                            <div className="cv-sync-card">
                                <CVIcon name="cloud-check" />
                                <div>
                                    <b>{t('lng_saved_locally')}</b>
                                    <span>{syncStateText}</span>
                                </div>
                            </div>
                        </aside>
                        <aside className="cv-shapes">
                            <div className="cv-panel-kicker">{t('lng_canvas_library')}</div>
                            <div className="cv-panel-title">{t('lng_canvas_shapes')}</div>
                            <div className="cv-shape-grid">{shapeTiles}</div>
                            <div className="cv-divider" />
                            <div className="cv-panel-kicker">{t('lng_canvas_structure')}</div>
                            <div className="cv-panel-title-row">
                                <div className="cv-panel-title">{t('lng_canvas_layers')}</div>
                                <CVIcon name="layers" />
                            </div>
                            <div className="cv-layer-list">
                                {layers.length>0? layers:(
                                    <div className="cv-layers-empty">{t('lng_canvas_layers_empty')}</div>
                                )}
                            </div>
                        </aside>
                        <div
                            ref={viewportRef}
                            className="cv-canvas"
                            data-tool={tool}
                            onPointerDown={onCanvasPointerDown}
                            onPointerMove={onCanvasPointerMove}
                            onPointerUp={(e) => finishPointer(e,false)}
                            onPointerCancel={(e) => finishPointer(e,true)}
                            onDoubleClick={onCanvasDoubleClick}
                            onContextMenu={(e) => e.preventDefault()}
                        >
                            <div
                                className="cv-world"
                                style={{transform: `translate(${pan.x}px, ${pan.y}px) scale(${zoom})`}}
                            >
                                <svg className="cv-wires" width="1" height="1" aria-hidden="true">
                                    {lines.map((el) => (
                                        <g key={el.id}>
                                            <line
                                                x1={el.x1} y1={el.y1} x2={el.x2} y2={el.y2}
                                                stroke={themeColor(el.stroke,'stroke')}
                                                strokeWidth={el.strokeWidth}
                                                strokeLinecap="round"
                                            />
                                            {el.type==='arrow'&&(
                                                <polygon
                                                    points={arrowHeadPoints(el.x1,el.y1,el.x2,el.y2,el.strokeWidth)}
                                                    fill={themeColor(el.stroke,'stroke')}
                                                />
                                            )}
                                        </g>
                                    ))}
                                    {pens.map((el) => (
                                        <polyline
                                            key={el.id}
                                            points={svgPoints(el.points)}
                                            fill="none"
                                            stroke={themeColor(el.stroke,'stroke')}
                                            strokeWidth={el.strokeWidth}
                                            strokeLinecap="round"
                                            strokeLinejoin="round"
                                        />
                                    ))}
                                    {draft&&(draft.tool==='pen')&&draft.points&&(
                                        <polyline
                                            points={svgPoints(draft.points)}
                                            fill="none"
                                            stroke="var(--cv-accent)"
                                            strokeWidth="2"
                                            strokeDasharray="5 5"
                                            strokeLinecap="round"
                                            strokeLinejoin="round"
                                        />
                                    )}
                                    {draft&&(draft.tool==='line'||draft.tool==='arrow')&&(
                                        <line
                                            x1={draft.startX} y1={draft.startY} x2={draft.x} y2={draft.y}
                                            stroke="var(--cv-accent)"
                                            strokeWidth="2"
                                            strokeDasharray="6 5"
                                            strokeLinecap="round"
                                        />
                                    )}
                                </svg>
                                {boxes.map(renderBox)}
                                {selected&&tool==='select'&&!editingId&&!selected.hidden&&isLineElement(selected)&&(
                                    <>
                                        <span className="cv-handle line-a" data-handle="a" data-handle-id={selected.id} style={{left: selected.x1-4,top: selected.y1-4}} />
                                        <span className="cv-handle line-b" data-handle="b" data-handle-id={selected.id} style={{left: selected.x2-4,top: selected.y2-4}} />
                                    </>
                                )}
                                {draftRect()}
                            </div>
                        </div>
                        <aside className="cv-props">
                            <div className="cv-props-head">
                                <div className="cv-props-title">{t('lng_canvas_properties')}</div>
                                <span className="cv-badge">{selected? t(ELEMENT_LABEL[selected.type]):t('lng_canvas_properties_canvas')}</span>
                            </div>
                            {selected? (
                                <>
                                    <div className="cv-section">
                                        <div className="cv-section-label">{t('lng_canvas_object')}</div>
                                        {isBoxElement(selected)? (
                                            <>
                                                <div className="cv-prop-field-label">{t('lng_canvas_text')}</div>
                                                <textarea
                                                    className="cv-prop-textarea"
                                                    value={selected.text}
                                                    rows={2}
                                                    placeholder={t('lng_canvas_text_placeholder')}
                                                    onFocus={beginFieldEdit}
                                                    onChange={(e) => selectedChanged((el) => isBoxElement(el)? {...el,text: e.target.value}:el)}
                                                    onBlur={finishFieldEdit}
                                                />
                                            </>
                                        ):(
                                            <div className="cv-prop-info">{t(ELEMENT_LABEL[selected.type])}</div>
                                        )}
                                    </div>
                                    {isBoxElement(selected)&&(
                                        <div className="cv-section">
                                            <div className="cv-section-label">{t('lng_canvas_geometry')}</div>
                                            <div className="cv-num-grid">
                                                <NumberField label="X" value={selected.x} onCommit={(v) => commitBoxField('x',v)} />
                                                <NumberField label="Y" value={selected.y} onCommit={(v) => commitBoxField('y',v)} />
                                                <NumberField label={t('lng_canvas_width')} value={selected.w} min={MIN_BOX} onCommit={(v) => commitBoxField('w',v)} />
                                                <NumberField label={t('lng_canvas_height')} value={selected.h} min={MIN_BOX} onCommit={(v) => commitBoxField('h',v)} />
                                            </div>
                                        </div>
                                    )}
                                    {isLineElement(selected)&&(
                                        <div className="cv-section">
                                            <div className="cv-section-label">{t('lng_canvas_geometry')}</div>
                                            <div className="cv-num-grid">
                                                <NumberField label="X1" value={selected.x1} onCommit={(v) => commitLineField('x1',v)} />
                                                <NumberField label="Y1" value={selected.y1} onCommit={(v) => commitLineField('y1',v)} />
                                                <NumberField label="X2" value={selected.x2} onCommit={(v) => commitLineField('x2',v)} />
                                                <NumberField label="Y2" value={selected.y2} onCommit={(v) => commitLineField('y2',v)} />
                                            </div>
                                        </div>
                                    )}
                                    <div className="cv-section">
                                        <div className="cv-section-label">{t('lng_color')}</div>
                                        <div className="cv-swatches">
                                            {CANVAS_COLORS.map((_p,i) => {
                                                const active=paletteIndexFor(selected)===i;
                                                const swatchBg=`var(--cv-pal-${i}-base)`;
                                                return (
                                                    <button
                                                        key={i}
                                                        type="button"
                                                        className={`cv-swatch${active? ' active':''}`}
                                                        style={{background: swatchBg}}
                                                        title={t('lng_color')}
                                                        aria-label={`${t('lng_color')} ${i+1}`}
                                                        aria-pressed={active}
                                                        onClick={() => commitSelected((el) => applyPaletteToElement(el,i))}
                                                    />
                                                );
                                            })}
                                        </div>
                                    </div>
                                    {!(isBoxElement(selected)&&selected.type==='text')&&(
                                        <div className="cv-section">
                                            <div className="cv-section-label">{t('lng_canvas_stroke')}</div>
                                            <div className="cv-stroke-row">
                                                <span className="cv-stroke-line" />
                                                <NumberField label={t('lng_canvas_stroke_width')} value={selected.strokeWidth} min={0.5} max={24} step={0.5} unit="px" onCommit={commitStrokeWidth} />
                                            </div>
                                        </div>
                                    )}
                                    <div className="cv-section">
                                        <div className="cv-snap-info"><CVIcon name="magnet" /><span>{t('lng_canvas_snap')} · {doc.grid.size} px</span></div>
                                    </div>
                                    <div className="cv-hint">{t('lng_canvas_hint_text_edit')}</div>
                                </>
                            ):(
                                <>
                                    <div className="cv-section">
                                        <div className="cv-section-label">{t('lng_canvas_properties_canvas')}</div>
                                        <div className="cv-prop-info">{t('lng_canvas_no_selection')}</div>
                                        <div className="cv-prop-info">{t('lng_canvas_elements_count',{count:doc.elements.length})}</div>
                                    </div>
                                    <div className="cv-section">
                                        <div className="cv-section-label">{t('lng_canvas_grid')}</div>
                                        <button type="button" className={`cv-snap${doc.grid.snap? ' active':''}`} aria-pressed={doc.grid.snap} onClick={toggleSnap}>
                                            <CVIcon name="magnet" />
                                            {t('lng_canvas_snap')} · {doc.grid.size} px
                                        </button>
                                    </div>
                                    <div className="cv-hint">{t('lng_canvas_hint_text_edit')}</div>
                                </>
                            )}
                            <div className="cv-sync-card">
                                <CVIcon name="cloud-check" />
                                <div>
                                    <b>{t('lng_saved_locally')}</b>
                                    <span>{syncStateText}</span>
                                </div>
                            </div>
                        </aside>
                    </div>
                </>
            )}
            {error&&ready&&(
                <div className="cv-error" role="alert">{error}</div>
            )}
            {showNewCanvas&&(
                <CanvasNameDialog
                    onClose={() => setShowNewCanvas(false)}
                    onConfirm={createCanvas}
                />
            )}
            {confirmDelete&&activeRecord&&(
                <Modal
                    title={t('lng_canvas_delete')}
                    onClose={() => setConfirmDelete(false)}
                    footer={
                        <>
                            <button type="button" className="modal-btn" onClick={() => setConfirmDelete(false)}>{t('lng_cancel')}</button>
                            <button type="button" className="modal-btn danger" onClick={requestDelete}>{t('lng_delete')}</button>
                        </>
                    }
                >
                    <div className="modal-field">
                        <div className="cv-delete-question">
                            {t('lng_canvas_delete_question',{name: deleteName})}
                        </div>
                        <div className="modal-hint">{t('lng_canvas_delete_hint')}</div>
                    </div>
                </Modal>
            )}
        </div>
    );
};

export default CanvasPanel;
