// hashtags.ts — порт FindHashtags и SplitLabels из C++, плюс
// сборщики частот для облака тегов.

export interface HashtagSpan {
    start: number;
    end: number;
}

export function findHashtags(text: string): HashtagSpan[] {
    const result: HashtagSpan[]=[];
    let i=0;
    const n=text.length;
    while(i<n) {
        if(text[i]!=='#') {
            i++;
            continue;
        }
        const start=i;
        i++;
        const wordStart=i;
        while(i<n) {
            const c=text[i];
            if(c===' '||c==='\t'||c==='\r'||c==='\n') break;
            i++;
        }
        if(i>wordStart) {
            result.push({start,end: i});
        }
    }
    return result;
}

export function splitLabels(labels: string): string[] {
    const out: string[]=[];
    let cur='';
    for(let i=0;i<labels.length;i++) {
        const c=labels[i];
        if(c===' '||c==='\t'||c==='\r'||c==='\n') {
            if(cur.length>0) {
                out.push(cur);
                cur='';
            }
        } else {
            cur+=c;
        }
    }
    if(cur.length>0) out.push(cur);
    return out;
}

// Счётчик: "#tag" -> count. Возвращает отсортированный по убыванию
// частоты массив. Хештеги с одинаковой частотой — по алфавиту
// (case-insensitive, как в C++ CollectAllHashtags).
export interface TagCount {
    tag: string;   // "#tag" или "@label"
    count: number;
}

function compareTagCounts(a: TagCount,b: TagCount): number {
    if(a.count!==b.count) return b.count-a.count;
    return a.tag.toLocaleLowerCase().localeCompare(b.tag.toLocaleLowerCase());
}

export function collectHashtagCounts(
    texts: string[]
): TagCount[] {
    const counts=new Map<string,number>();
    for(const text of texts) {
        const spans=findHashtags(text);
        for(const hs of spans) {
            const tag=text.slice(hs.start,hs.end);
            counts.set(tag,(counts.get(tag)??0)+1);
        }
    }
    const out: TagCount[]=[];
    for(const [tag,count] of counts) out.push({tag,count});
    out.sort(compareTagCounts);
    return out;
}

export function collectLabelCounts(
    extra1s: string[]
): TagCount[] {
    const counts=new Map<string,number>();
    for(const ex of extra1s) {
        const labels=splitLabels(ex);
        for(const lb of labels) {
            if(!lb) continue;
            const key='@'+lb;
            counts.set(key,(counts.get(key)??0)+1);
        }
    }
    const out: TagCount[]=[];
    for(const [tag,count] of counts) out.push({tag,count});
    out.sort(compareTagCounts);
    return out;
}