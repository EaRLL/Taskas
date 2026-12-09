// markdown.tsx — рендер Markdown в HTML через markdown-it,
// sanitize через DOMPurify, подсветка кода через highlight.js.
import {useMemo} from 'react';
import MarkdownIt from 'markdown-it';
import footnote from 'markdown-it-footnote';
import taskLists from 'markdown-it-task-lists';
import DOMPurify from 'dompurify';
import hljs from 'highlight.js';
import 'highlight.js/styles/vs2015.css';

// Внешние картинки в заметке «стучатся» на сторонний хост при просмотре:
// убираем Referer хотя бы. target оставляем (ссылки открывает C++ через
// NavigationStarting → системный браузер), но добавляем rel.
DOMPurify.addHook('afterSanitizeAttributes',(node) => {
    if(node.tagName==='IMG') {
        node.setAttribute('referrerpolicy','no-referrer');
        node.setAttribute('loading','lazy');
    } else if(node.tagName==='A') {
        node.setAttribute('rel','noopener noreferrer');
    }
});

const md: MarkdownIt=new MarkdownIt({
    // HTML в заметках разрешён — но результат обязательно проходит через
    // DOMPurify (см. renderMarkdownToHtml), поэтому script/on*/iframe не пройдут.
    html: true,
    linkify: true,
    breaks: true,
    typographer: true,
    highlight: (str: string,lang: string): string => {
        if(lang&&hljs.getLanguage(lang)) {
            try {
                return (
                    '<pre class="hljs"><code>'+
                    hljs.highlight(str,{language: lang,ignoreIllegals: true}).value+
                    '</code></pre>'
                );
            } catch {
                // fallback — без подсветки
            }
        }
        return (
            '<pre class="hljs"><code>'+
            md.utils.escapeHtml(str)+
            '</code></pre>'
        );
    },
});

// Сноски: [^1] + [^1]: текст. В базовом markdown-it их нет.
md.use(footnote);
// Чекбоксы в списках: - [x] / - [ ] (только для чтения в просмотре).
md.use(taskLists,{enabled: false,label: false});

export function renderMarkdownToHtml(src: string): string {
    const raw=md.render(src);
    return DOMPurify.sanitize(raw,{
        // Ссылки открываются в системном браузере (перехват в C++),
        // здесь достаточно разрешить стандартные атрибуты.
        ADD_ATTR: ['target','align'],
        USE_PROFILES: {html: true},
    });
}

export interface RenderedMarkdownProps {
    text: string;
}

export const RenderedMarkdown: React.FC<RenderedMarkdownProps>=({text}) => {
    // Раньше markdown рендерился и санитайзился на КАЖДОМ рендере родителя
    // (в т.ч. при вводе в поиске и каждом TASKS_UPDATED на больших заметках).
    const html=useMemo(() => renderMarkdownToHtml(text||''),[text]);
    return (
        <div
            className="markdown-body"
            // eslint-disable-next-line react/no-danger
            dangerouslySetInnerHTML={{__html: html}}
        />
    );
};

export default RenderedMarkdown;
