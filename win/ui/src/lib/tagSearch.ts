// tagSearch.ts — единые правила хештегов для просмотра заметок и поиска.
//
// Хештег: # + буквы/цифры/подчёркивания, внутри допустим дефис.
// Чисто числовые последовательности (#4, #11) не считаются хештегами:
// в заметках они обычно обозначают пункты списка. Символ перед # не должен
// быть частью слова или URL-разделителем.

export interface HashtagMatch {
    start: number;
    end: number;
    tag: string;
}

export interface TagExcerpt {
    before: string;
    hashtag: string;
    after: string;
    prefix: string;
    suffix: string;
}

const HASHTAG_RE=/(?<![\p{L}\p{N}_#/&?=])#([\p{L}\p{N}_]+(?:-[\p{L}\p{N}_]+)*)/gu;
const HAS_LETTER_RE=/\p{L}/u;

export function normalizeTag(raw: string): string {
    return raw.trim().replace(/^#+/,'');
}

export function findHashtagsInText(text: string): HashtagMatch[] {
    const out: HashtagMatch[]=[];
    if(!text) return out;
    HASHTAG_RE.lastIndex=0;
    let match: RegExpExecArray|null;
    while((match=HASHTAG_RE.exec(text))!==null) {
        const tag=match[1];
        if(!HAS_LETTER_RE.test(tag)) continue;
        const start=match.index;
        out.push({start,end: start+1+tag.length,tag});
    }
    return out;
}

/** Короткий фрагмент вокруг первого вхождения с запасом по краям. */
export function buildTagExcerpt(text: string, match: HashtagMatch): TagExcerpt {
    let from=Math.max(0,match.start-80);
    if(from>0) {
        const context=text.slice(from,match.start);
        const ws=context.search(/\s/);
        if(ws>=0) from+=ws+1;
    }
    let to=Math.min(text.length,match.end+120);
    if(to<text.length) {
        const context=text.slice(match.end,to);
        const cutoff=Math.max(context.lastIndexOf(' '),context.lastIndexOf('\n'),context.lastIndexOf('\t'));
        if(cutoff>=0) to=match.end+cutoff;
    }
    const squeeze=(value: string) => value.replace(/[ \t\r\n]+/g,' ').trim();
    return {
        before: squeeze(text.slice(from,match.start)),
        hashtag: text.slice(match.start,match.end),
        after: squeeze(text.slice(match.end,to)),
        prefix: from>0? '…':'',
        suffix: to<text.length? '…':'',
    };
}
