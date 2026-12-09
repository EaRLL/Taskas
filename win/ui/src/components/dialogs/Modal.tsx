// Modal.tsx — общий контейнер модалки.
// Esc закрывает, Tab не выпускает фокус наружу, при закрытии фокус
// возвращается на элемент, с которого модалку открыли.
//
// Модалки складываются в модульный стек: Esc/клик по оверлею и Tab-ловушка
// работают только у верхней. Раньше обработчик висел у каждой модалки и
// Esc закрывал сразу обе (например, настройки + вложенный диалог).
import React,{useEffect,useId,useRef} from 'react';
import './dialogs.css';

interface Props {
    title: string;
    onClose: () => void;
    footer?: React.ReactNode;
    wide?: boolean;
    className?: string;
    children: React.ReactNode;
}

const FOCUSABLE_SELECTOR =
    'button:not([disabled]), input:not([disabled]), ' +
    'select:not([disabled]), textarea:not([disabled]), ' +
    'a[href], [tabindex]:not([tabindex="-1"])';

// Стек открытых модалок (символы-идентификаторы экземпляров).
const modalStack: symbol[]=[];
let modalSeq=0;

const Modal: React.FC<Props>=({
    title,
    onClose,
    footer,
    wide,
    className,
    children,
}) => {
    const winRef=useRef<HTMLDivElement|null>(null);
    const prevFocusRef=useRef<HTMLElement|null>(null);
    const idRef=useRef<symbol>(Symbol(`modal-${++modalSeq}`));
    const titleId=useId();

    const isTop=() => modalStack[modalStack.length-1]===idRef.current;

    const focusables=() => {
        const root=winRef.current;
        if(!root) return [] as HTMLElement[];
        return Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR));
    };

    // При открытии: запомнить фокус и перевести его внутрь модалки.
    useEffect(() => {
        const id=idRef.current;
        modalStack.push(id);
        prevFocusRef.current=document.activeElement as HTMLElement|null;
        const items=focusables();
        if(items.length>0) items[0].focus();
        return () => {
            const idx=modalStack.indexOf(id);
            if(idx>=0) modalStack.splice(idx,1);
            // Возврат фокуса при закрытии (если элемент ещё в документе).
            const prev=prevFocusRef.current;
            if(prev&&document.contains(prev)) prev.focus();
        };
    },[]);

    useEffect(() => {
        const onKey=(e: KeyboardEvent) => {
            if(!isTop()) return;
            if(e.key==='Escape') {
                e.preventDefault();
                e.stopPropagation();
                onClose();
                return;
            }
            if(e.key!=='Tab') return;
            const items=focusables();
            if(items.length===0) return;
            const first=items[0];
            const last=items[items.length-1];
            const active=document.activeElement as HTMLElement|null;
            if(e.shiftKey&&(active===first||!winRef.current?.contains(active))) {
                e.preventDefault();
                last.focus();
            }
            else if(!e.shiftKey&&active===last) {
                e.preventDefault();
                first.focus();
            }
        };
        document.addEventListener('keydown',onKey);
        return () => document.removeEventListener('keydown',onKey);
    },[onClose,children]);

    return (
        <div
            className="modal-overlay"
            onMouseDown={(e) => {
                if(!isTop()) return;
                if(e.target===e.currentTarget) onClose();
            }}
        >
            <div
                ref={winRef}
                className={`modal-window${wide? ' wide':''}${className? ' '+className:''}`}
                onMouseDown={(e) => e.stopPropagation()}
                role="dialog"
                aria-modal="true"
                aria-labelledby={titleId}
            >
                <h2 className="modal-header" id={titleId}>{title}</h2>
                <div className="modal-body">{children}</div>
                {footer&&<div className="modal-footer">{footer}</div>}
            </div>
        </div>
    );
};

export default Modal;
