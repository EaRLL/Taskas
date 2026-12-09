// makeTaskId.ts — генератор id задачи.
// Тот же формат id, что у задач в C++: "YYYY_MM_DD_HH_MM_SS".
// Если такой id уже есть в задачах (редкий случай в ту же секунду) —
// добавляем суффикс _1, _2, ... — лучше, чем C++ (там коллизия допустима,
// но у нас список точно в памяти).
export function makeTaskId(existingIds: Set<string>): string {
    const d=new Date();
    const pad=(n: number) => String(n).padStart(2,'0');
    const base=
        `${d.getFullYear()}_${pad(d.getMonth()+1)}_${pad(d.getDate())}`+
        `_${pad(d.getHours())}_${pad(d.getMinutes())}_${pad(d.getSeconds())}`;
    let id=base;
    let k=1;
    while(existingIds.has(id)) {
        id=`${base}_${k++}`;
    }
    return id;
}