// mdToolbar.ts — операции форматирования Markdown для панели редактора.
//
// Функции чистые: получают текст и позицию выделения, возвращают новый текст
// и новое выделение. Так их легко тестировать и переиспользовать.

import {t} from '../i18n';

export interface EditResult {
    text: string;
    selStart: number;
    selEnd: number;
}

/** Обернуть выделение (или вставить пару и поставить курсор внутрь). */
export function wrapSelection(
    text: string,
    start: number,
    end: number,
    prefix: string,
    suffix: string=prefix
): EditResult {
    const s=Math.max(0,Math.min(start,text.length));
    const e=Math.max(s,Math.min(end,text.length));
    const selected=text.slice(s,e);

    // Повторное нажатие снимает обёртку.
    if(selected.startsWith(prefix)&&selected.endsWith(suffix)&&
        selected.length>=prefix.length+suffix.length) {
        const inner=selected.slice(prefix.length,selected.length-suffix.length);
        return {
            text: text.slice(0,s)+inner+text.slice(e),
            selStart: s,
            selEnd: s+inner.length,
        };
    }
    if(text.slice(s-prefix.length,s)===prefix&&text.slice(e,e+suffix.length)===suffix) {
        return {
            text: text.slice(0,s-prefix.length)+selected+text.slice(e+suffix.length),
            selStart: s-prefix.length,
            selEnd: e-prefix.length,
        };
    }

    const before=text.slice(0,s);
    const after=text.slice(e);
    const newText=before+prefix+selected+suffix+after;
    // Выделение не пустое — оставляем его внутри обёртки.
    if(selected.length>0) {
        return {text: newText,selStart: s+prefix.length,selEnd: e+prefix.length};
    }
    // Курсор внутрь.
    const caret=s+prefix.length;
    return {text: newText,selStart: caret,selEnd: caret};
}

/** Применить префикс к каждой выделенной строке (списки, цитаты, заголовки). */
export function prefixLines(
    text: string,
    start: number,
    end: number,
    prefix: string
): EditResult {
    const s=Math.max(0,Math.min(start,text.length));
    const e=Math.max(s,Math.min(end,text.length));
    const lineStart=text.lastIndexOf('\n',s-1)+1;
    // Если выделение заканчивается ровно на начале следующей строки,
    // не захватываем её целиком (иначе маркер попадёт на лишнюю строку).
    let lineEnd: number;
    if(e>s&&text[e-1]==='\n') {
        lineEnd=e-1;
    } else {
        lineEnd=text.indexOf('\n',e);
        if(lineEnd<0) lineEnd=text.length;
    }

    const block=text.slice(lineStart,lineEnd);
    const lines=block.split('\n');

    // Если все строки уже начинаются с префикса — снимаем его.
    const allPrefixed=lines.every((l) => l.startsWith(prefix));
    const newLines=allPrefixed
        ? lines.map((l) => l.slice(prefix.length))
        : lines.map((l) => prefix+l);

    const newBlock=newLines.join('\n');
    return {
        text: text.slice(0,lineStart)+newBlock+text.slice(lineEnd),
        selStart: lineStart,
        selEnd: lineStart+newBlock.length,
    };
}

/** Вставить готовый блок с переводами строк вокруг. */
export function insertBlock(
    text: string,
    start: number,
    end: number,
    block: string,
    caretOffset?: number
): EditResult {
    const s=Math.max(0,Math.min(start,text.length));
    const e=Math.max(s,Math.min(end,text.length));

    // Не прилипаем к предыдущей строке.
    const needBefore=s>0&&text[s-1]!=='\n' ? '\n' : '';
    const needAfter=e<text.length&&text[e]!=='\n' ? '\n' : '';
    const insert=needBefore+block+needAfter;
    const newText=text.slice(0,s)+insert+text.slice(e);
    const caret=caretOffset===undefined
        ? s+insert.length
        : s+insert.length-(block.length-caretOffset);
    return {text: newText,selStart: caret,selEnd: caret};
}

/** Ссылка: [выделенный текст](url). */
export function insertLink(
    text: string,
    start: number,
    end: number
): EditResult {
    const s=Math.max(0,Math.min(start,text.length));
    const e=Math.max(s,Math.min(end,text.length));
    const raw=text.slice(s,e)||t('lng_text');
    // Экранируем символы, ломающие markdown-ссылку.
    const label=raw.replace(/\\/g,'\\\\').replace(/\[/g,'\\[').replace(/]/g,'\\]');
    const insert=`[${label}](url)`;
    const newText=text.slice(0,s)+insert+text.slice(e);
    // Выделяем url, чтобы его сразу можно было заменить.
    const urlStart=s+label.length+3;
    return {text: newText,selStart: urlStart,selEnd: urlStart+3};
}

/** Шаблон таблицы с примером. */
export function insertTable(
    text: string,
    start: number,
    end: number
): EditResult {
    const table=[
        t('lng_column_1_column_2'),
        '|---|---|',
        t('lng_value_1_value_2'),
    ].join('\n');
    return insertBlock(text,start,end,table);
}

/** Блок кода ``` с подсветкой. */
export function insertCodeBlock(
    text: string,
    start: number,
    end: number
): EditResult {
    const s=Math.max(0,Math.min(start,text.length));
    const e=Math.max(s,Math.min(end,text.length));
    const body=text.slice(s,e)||t('lng_code');
    const block='```\n'+body+'\n```';
    return insertBlock(text,s,e,block,3); // курсор после первой ``` строки
}
