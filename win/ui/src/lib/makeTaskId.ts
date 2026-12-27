// makeTaskId.ts — генератор id задачи.
// Формат: "<UTC YYYY_MM_DD_HH_MM_SS>_<16 hex lowercase>". Случайный суффикс
// (crypto.getRandomValues) делает id независимым от локально известных задач,
// UTC-префикс сохраняет сортировку «Последние».
export function makeTaskId(_existingIds: Set<string>): string {
    const d=new Date();
    const pad=(n: number) => String(n).padStart(2,'0');
    const base=
        `${d.getUTCFullYear()}_${pad(d.getUTCMonth()+1)}_${pad(d.getUTCDate())}`+
        `_${pad(d.getUTCHours())}_${pad(d.getUTCMinutes())}_${pad(d.getUTCSeconds())}`;
    const bytes=new Uint8Array(8);
    crypto.getRandomValues(bytes);
    let suffix='';
    for(const b of bytes) suffix+=b.toString(16).padStart(2,'0');
    return `${base}_${suffix}`;
}
