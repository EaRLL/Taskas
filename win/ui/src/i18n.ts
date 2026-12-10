// i18n.ts — UI-каркас локализации Windows-клиента.
//
// Словарь приходит из C++ в SETTINGS.payload.language / LANG_CHANGED:
// ключ — точная исходная русская строка, значение — перевод. Если ключа
// нет (или язык ещё не загрузился), t() возвращает исходную строку.
// Сам по себе модуль не подписывается на IPC: перерендер дерева при смене
// языка делает LanguageRoot в main.tsx. Для memo-компонентов (TaskRow)
// здесь есть версия словаря и useLanguageVersion(): подписка на неё
// перерисовывает строку при live-смене языка без ремоунта.

import {useSyncExternalStore} from 'react';
import ruFallbackRaw from '../../Latest/data/lng/ru.json?raw';

export interface LanguageInfo {
    code: string;
    name: string;
}

export interface LanguagePayload {
    code: string;
    name: string;
    available: LanguageInfo[];
    strings: Record<string, string>;
}

const FALLBACK_CODE='ru';

interface FallbackFile {
    code?: unknown;
    name?: unknown;
    available?: unknown;
    strings?: unknown;
}

function readRuFallback(): FallbackFile {
    try {
        const parsed: unknown=JSON.parse(ruFallbackRaw);
        return parsed&&typeof parsed==='object'? parsed as FallbackFile:{};
    } catch {
        return {};
    }
}

const RU_FALLBACK=readRuFallback();
const fallbackCode=asNonEmptyString(RU_FALLBACK.code)??FALLBACK_CODE;
const fallbackName=asNonEmptyString(RU_FALLBACK.name)??fallbackCode;
const FALLBACK_LANGUAGE: LanguagePayload={
    code: fallbackCode,
    name: fallbackName,
    available: [],
    strings: normalizeStrings(RU_FALLBACK.strings),
};

let currentLanguage: LanguagePayload=FALLBACK_LANGUAGE;

// Версия словаря для memo-компонентов. setLanguagePayload увеличивает её
// и будит подписчиков; useSyncExternalStore гарантирует перерисовку даже
// React.memo(TaskRow) без изменения props и без размонтирования.
let languageVersion=0;
const languageListeners=new Set<() => void>();

export function subscribeLanguage(listener: () => void): () => void {
    languageListeners.add(listener);
    return () => {
        languageListeners.delete(listener);
    };
}

export function getLanguageVersion(): number {
    return languageVersion;
}

export function useLanguageVersion(): number {
    return useSyncExternalStore(subscribeLanguage,getLanguageVersion,getLanguageVersion);
}

function asNonEmptyString(v: unknown): string|null {
    return typeof v==='string'&&v.trim()!==''? v:null;
}

function normalizeStrings(raw: unknown): Record<string,string> {
    const out: Record<string,string>={};
    if(!raw||typeof raw!=='object'||Array.isArray(raw)) return out;
    for(const [key,value] of Object.entries(raw as Record<string,unknown>)) {
        if(typeof value==='string') out[key]=value;
    }
    return out;
}

function normalizeAvailable(raw: unknown,code: string,name: string): LanguageInfo[] {
    const out: LanguageInfo[]=[];
    const seen=new Set<string>();
    if(Array.isArray(raw)) {
        for(const item of raw) {
            if(!item||typeof item!=='object') continue;
            const maybe=item as {code?: unknown; name?: unknown};
            const itemCode=asNonEmptyString(maybe.code);
            if(!itemCode||seen.has(itemCode)) continue;
            seen.add(itemCode);
            out.push({code: itemCode,name: asNonEmptyString(maybe.name)??itemCode});
        }
    }
    // Текущий язык обязан присутствовать: select в настройках не должен
    // показывать пустое значение, даже если C++ прислал неполный список.
    if(!seen.has(code)) out.unshift({code,name});
    return out;
}

/** Нормализовать payload из IPC (устойчиво к неполям старых сборок C++). */
export function normalizeLanguagePayload(raw: unknown): LanguagePayload {
    if(!raw||typeof raw!=='object'||Array.isArray(raw)) return FALLBACK_LANGUAGE;
    const p=raw as {code?: unknown; name?: unknown; available?: unknown; strings?: unknown};
    const code=asNonEmptyString(p.code)??FALLBACK_CODE;
    const name=asNonEmptyString(p.name)??code;
    return {
        code,
        name,
        available: normalizeAvailable(p.available,code,name),
        strings: normalizeStrings(p.strings),
    };
}

/** Подставить {name}/{count} и другие именованные плейсхолдеры. */
export function formatTemplate(
    source: string,
    vars?: Record<string,string|number>
): string {
    if(!vars) return source;
    return source.replace(/\{([A-Za-z0-9_]+)\}/g,(match,key: string) => {
        if(!Object.prototype.hasOwnProperty.call(vars,key)) return match;
        const value=vars[key];
        return value===undefined||value===null? '':String(value);
    });
}

/**
 * Человекочитаемый fallback для lng_* ID, пока словарь не пришёл:
 * lng_mark_done → «Mark done», lng_0_words → «0 words».
 * Пустой id возвращается как есть.
 */
export function fallbackLabel(id: string): string {
    if(!id) return id;
    const base=id.startsWith('lng_')? id.slice(4):id;
    if(!base) return id;
    const words=base.replace(/_+/g,' ').trim();
    if(!words) return id;
    return words.charAt(0).toUpperCase()+words.slice(1);
}

const HAS_PLACEHOLDER=/\{[A-Za-z0-9_]+\}/;

function varsSuffix(vars?: Record<string,string|number>): string {
    if(!vars) return '';
    const entries=Object.entries(vars).filter(([,value]) => value!==undefined&&value!==null);
    if(entries.length===0) return '';
    return ` (${entries.map(([key,value]) => `${key}=${String(value)}`).join(', ')})`;
}

/** Перевести исходную строку; при отсутствии ключа вернуть её как есть. */
export function t(source: string,vars?: Record<string,string|number>): string {
    // Debug-режим: показываем ровно lng_* ID без перевода и подстановок.
    if(currentLanguage.code==='debug') return source;

    const translated=currentLanguage.strings[source];
    if(typeof translated==='string'&&translated!=='') {
        const formatted=formatTemplate(translated,vars);
        // Пока SETTINGS не пришёл, currentLanguage — это ru-каталог fallback.
        // Параметры, которых нет в его строке, не теряем.
        if(currentLanguage===FALLBACK_LANGUAGE&&!HAS_PLACEHOLDER.test(translated)) {
            return formatted+varsSuffix(vars);
        }
        return formatted;
    }

    // Словарь ещё не пришёл/ключа нет: показываем полный русский текст из
    // ru.json, а не сырой lng_* ID. Файл остаётся единственным источником.
    const ru=FALLBACK_LANGUAGE.strings[source];
    if(typeof ru==='string'&&ru!=='') {
        const formatted=formatTemplate(ru,vars);
        if(HAS_PLACEHOLDER.test(ru)) return formatted;
        return formatted+varsSuffix(vars);
    }

    const fallback=fallbackLabel(source);
    const formatted=formatTemplate(fallback,vars);
    // В fallback-ID нет плейсхолдеров, поэтому подписи с числами иначе
    // потерялись бы: t('lng_task', {count: 5}) → «Task (count=5)».
    if(!HAS_PLACEHOLDER.test(fallback)) return formatted+varsSuffix(vars);
    return formatted;
}

export type PluralCategory='one'|'few'|'many'|'other';

/**
 * Категория числа для текущего языка (Intl.PluralRules).
 *
 * Для UI используются три исходные формы: one/few/many; категория other
 * (в en — всё, кроме 1) отображается на many. Для ru Intl возвращает те же
 * one/few/many, что и прежние ручные правила; для en 1 → one, 2/21 → other.
 */
export function pluralCategory(n: number): PluralCategory {
    try {
        const code=getLanguagePayload().code||'ru';
        const category=new Intl.PluralRules(code).select(n);
        if(category==='one'||category==='few'||category==='many'||category==='other') {
            return category;
        }
    } catch {
        // Неизвестная локаль или старый WebView — ниже безопасный fallback.
    }
    return n===1? 'one':'other';
}

/** Заменить текущий словарь (вызывает LanguageRoot при SETTINGS/LANG_CHANGED). */
export function setLanguagePayload(p: LanguagePayload): void {
    currentLanguage=normalizeLanguagePayload(p);
    languageVersion+=1;
    for(const listener of languageListeners) listener();
}

export function getLanguagePayload(): LanguagePayload {
    return currentLanguage;
}
