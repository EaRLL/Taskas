// hashtags.ts — поиск #хештегов и @меток в тексте, плюс
// сборщики частот для каталога меток и хештегов.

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