/* md_node_hashtags.js — хештеги в просмотре заметок Taskas.
 *
 * Подключение: Настройки → Markdown → «Дополнительные JS-файлы»:
 *   md_node_hashtags.js
 * и включить «Разрешить выполнение JS-файлов». После изменения списка
 * файлов или самого JS перезапустите Taskas.
 *
 * Расширение дорабатывает готовый DOM просмотра (.note-preview .markdown-body):
 * хештеги становятся кликабельными плашками. Код, блоки кода и существующие
 * ссылки не изменяются. Клик (или Enter/Пробел) отправляет IPC
 * OPEN_TAG_SEARCH, и Taskas открывает отдельное окно поиска по этому хештегу.
 *
 * Хештег — это # + буквы/цифры/подчёркивания; внутри допустим дефис.
 * Чисто числовые последовательности (#4, #11) не подсвечиваются.
 */
(function(){
    'use strict';

    if(window.__taskasMdNodeHashtagsInstalled) return;
    window.__taskasMdNodeHashtagsInstalled=true;

    var webview=window.chrome&&window.chrome.webview;
    if(!webview) return;

    var SELECTOR='.note-preview .markdown-body';
    var HASH_CLASS='md-node-hashtag';
    var HASHTAG_RE=/(?<![\p{L}\p{N}_#\/&?=])#([\p{L}\p{N}_]+(?:-[\p{L}\p{N}_]+)*)/gu;
    var HAS_LETTER_RE=/\p{L}/u;
    var SKIP_TAGS={CODE:1,PRE:1,A:1,SCRIPT:1,STYLE:1,TEXTAREA:1,KBD:1,SAMP:1};

    var pendingRoots=new Set();
    var scheduled=null;
    var observer=null;

    function injectStyle(){
        if(document.getElementById('taskas-md-node-hashtag-style')) return;
        var style=document.createElement('style');
        style.id='taskas-md-node-hashtag-style';
        style.textContent=[
            '.markdown-body a.md-node-hashtag{display:inline;padding:1px 5px;border-radius:6px;background:var(--taskas-hashtag-bg,rgba(143,200,174,.16));color:var(--taskas-hashtag-text,var(--taskas-accent,#8fc8ae));font-weight:600;line-height:inherit;text-decoration:none;white-space:nowrap;cursor:pointer;box-decoration-break:clone;-webkit-box-decoration-break:clone;transition:background .12s ease,color .12s ease;}',
            '.markdown-body a.md-node-hashtag:hover{background:var(--taskas-hashtag-bg-hover,var(--taskas-hashtag-bg,rgba(143,200,174,.24)));color:var(--taskas-hashtag-text,var(--taskas-accent,#8fc8ae));text-decoration:none;}',
            '.markdown-body a.md-node-hashtag:focus-visible{outline:2px solid var(--taskas-accent,#5fb79f);outline-offset:2px;}'
        ].join('\n');
        (document.head||document.documentElement).appendChild(style);
    }

    function collectTextNodes(root){
        var out=[];
        (function walk(el){
            for(var n=el.firstChild;n;n=n.nextSibling){
                if(n.nodeType===1){
                    if(SKIP_TAGS[n.tagName.toUpperCase()]||n.isContentEditable) continue;
                    walk(n);
                } else if(n.nodeType===3){
                    out.push(n);
                }
            }
        })(root);
        return out;
    }

    function enhance(root){
        if(!root||!root.isConnected) return;
        var nodes=collectTextNodes(root);
        for(var ni=0;ni<nodes.length;ni++){
            var node=nodes[ni];
            var text=node.nodeValue;
            if(text.indexOf('#')<0) continue;
            HASHTAG_RE.lastIndex=0;
            var match,last=0,changed=false;
            var frag=document.createDocumentFragment();
            while((match=HASHTAG_RE.exec(text))!==null){
                var token=match[1];
                if(!HAS_LETTER_RE.test(token)) continue;
                var start=match.index;
                var end=start+1+token.length;
                if(start>last) frag.appendChild(document.createTextNode(text.slice(last,start)));
                var hashtagText=text.slice(start,end);
                var a=document.createElement('a');
                a.className=HASH_CLASS;
                a.setAttribute('role','link');
                a.tabIndex=0;
                a.setAttribute('data-tag',token);
                a.textContent=hashtagText;
                a.title='Найти заметки с '+hashtagText;
                a.setAttribute('aria-label','Найти заметки с хештегом '+hashtagText);
                frag.appendChild(a);
                last=end;
                changed=true;
            }
            if(!changed) continue;
            if(last<text.length) frag.appendChild(document.createTextNode(text.slice(last)));
            if(node.parentNode) node.parentNode.replaceChild(frag,node);
        }
    }

    function addRoot(el){
        if(!el) return;
        pendingRoots.add(el);
        schedule();
    }

    function noteRootsIn(node){
        if(!node||node.nodeType!==1) return;
        if(node.matches&&node.matches(SELECTOR)) addRoot(node);
        if(node.closest){
            var owner=node.closest(SELECTOR);
            if(owner) addRoot(owner);
        }
        if(node.querySelectorAll){
            var list=node.querySelectorAll(SELECTOR);
            for(var i=0;i<list.length;i++) addRoot(list[i]);
        }
    }

    function onMutations(mutations){
        for(var mi=0;mi<mutations.length;mi++){
            var m=mutations[mi];
            var target=m.target;
            if(target&&target.nodeType===3) target=target.parentElement;
            if(target&&target.closest){
                var owner=target.closest(SELECTOR);
                if(owner){
                    addRoot(owner);
                    continue;
                }
            }
            if(m.type==='childList'){
                for(var ai=0;ai<m.addedNodes.length;ai++){
                    noteRootsIn(m.addedNodes[ai]);
                }
            }
        }
    }

    function observe(){
        if(!observer) return;
        observer.observe(document.body||document.documentElement,{
            childList:true,
            subtree:true,
            characterData:true
        });
    }

    function flush(){
        scheduled=null;
        if(!observer) return;
        // Свои изменения не должны снова будить наблюдатель.
        observer.disconnect();
        try{
            var roots=Array.from(pendingRoots);
            pendingRoots.clear();
            for(var i=0;i<roots.length;i++){
                if(roots[i].isConnected) enhance(roots[i]);
            }
        } finally {
            observe();
        }
    }

    function schedule(){
        if(scheduled!==null) return;
        scheduled=window.setTimeout(flush,0);
    }

    function linkFromEvent(ev){
        var target=ev.target;
        return target&&target.closest?target.closest('a.'+HASH_CLASS):null;
    }

    function openTagSearch(link){
        var tag=(link.getAttribute('data-tag')||'').trim();
        if(!tag) return;
        webview.postMessage({type:'OPEN_TAG_SEARCH',payload:{tag:tag}});
    }

    document.addEventListener('click',function(ev){
        var link=linkFromEvent(ev);
        if(!link) return;
        ev.preventDefault();
        openTagSearch(link);
    },true);
    document.addEventListener('keydown',function(ev){
        if(ev.key!=='Enter'&&ev.key!==' ') return;
        if(ev.repeat) return;
        var link=linkFromEvent(ev);
        if(!link) return;
        ev.preventDefault();
        openTagSearch(link);
    },true);

    injectStyle();
    observer=new MutationObserver(onMutations);
    observe();

    var initial=document.querySelectorAll(SELECTOR);
    for(var i=0;i<initial.length;i++) pendingRoots.add(initial[i]);
    if(pendingRoots.size) schedule();
})();
