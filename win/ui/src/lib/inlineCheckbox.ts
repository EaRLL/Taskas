// inlineCheckbox.ts — порт ParseInlineCheckboxAt и ToggleInlineCheckbox
// из C++ TaskRowRenderer.cpp.

export interface ParsedInlineCheckbox {
    checked: boolean;
    prefixLen: number; // 4: "[ ] " или "[X] "
}

// Space-like символы (порт IsSpaceLike):
//  ' ', '\t', неразрывный, тонкий, em-space и т.п.
function isSpaceLike(c: string): boolean {
    switch(c) {
        case ' ':
        case '\t':
        case '\u00A0':
        case '\u2000':
        case '\u2002':
        case '\u2003':
        case '\u2009':
        case '\u202F':
            return true;
        default:
            return false;
    }
}

// Проверяет, что в text на позиции start стоит "[ ] ", "[X] " или "[x] ".
// Возвращает { checked, prefixLen } или null.
export function parseInlineCheckboxAt(
    text: string,
    start: number
): ParsedInlineCheckbox|null {
    if(start<0||start+4>text.length) return null;
    if(text[start]!=='[') return null;
    if(text[start+2]!==']') return null;
    const mid=text[start+1];
    if(mid!==' '&&mid!=='X'&&mid!=='x') return null;
    if(!isSpaceLike(text[start+3])) return null;
    return {
        checked: mid==='X'||mid==='x',
        prefixLen: 4,
    };
}

// Переключает состояние чекбокса в тексте, начиная с позиции start
// (start указывает на '['). Возвращает новый текст (или тот же, если
// по указанной позиции не оказалось inline-чекбокса).
export function toggleInlineCheckbox(text: string,start: number): string {
    const parsed=parseInlineCheckboxAt(text,start);
    if(!parsed) return text;
    const nextChar=parsed.checked? ' ':'X';
    return (
        text.slice(0,start+1)+
        nextChar+
        text.slice(start+2)
    );
}