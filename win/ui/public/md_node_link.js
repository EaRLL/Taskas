/* md_node_link.js — ссылки [[Имя заметки]] в просмотре заметок Taskas.
 *
 * Подключение: Настройки → Markdown → «Дополнительные JS-файлы»:
 *   md_node_link.js
 * и включить «Разрешить выполнение JS-файлов». После изменения настроек
 * или файла перезапустите Taskas.
 *
 * Расширение не меняет markdown-рендер: оно дорабатывает готовый DOM
 * просмотра (.note-preview .markdown-body), пропуская код, блоки кода и
 * существующие ссылки. При наведении внизу слева показывается имя заметки
 * вместо стандартной URL-подсказки Chromium. Для перехода используется IPC Taskas:
 *   GET_NOTES -> поиск по названию -> OPEN_NOTE_WINDOW.
 * Если заметка не найдена, в окно отправляется событие taskas-note-status
 * с текстом «Заметки <имя> не существует»; окно заметки показывает его
 * в статусбаре несколько секунд.
 */
(function(){
    'use strict';

    if(window.__taskasMdNodeLinkInstalled) return;
    window.__taskasMdNodeLinkInstalled=true;

    var webview=window.chrome&&window.chrome.webview;
    if(!webview) return; // вне WebView2 Taskas ссылки открыть нельзя

    var SELECTOR='.note-preview .markdown-body';
    var LINK_CLASS='md-node-link';
    var STATUS_EVENT='taskas-note-status';
    var LINK_RE=/\[\[([^\[\]\r\n]+)\]\]/g;
    var SKIP_TAGS={CODE:1,PRE:1,A:1,SCRIPT:1,STYLE:1,TEXTAREA:1,KBD:1,SAMP:1};

    var pendingNotes=[];
    var pendingRoots=new Set();
    var scheduled=null;
    var observer=null;
    var preview=null;
    var previewLink=null;

    function post(msg){
        webview.postMessage(msg);
    }

    webview.addEventListener('message',function(ev){
        var msg=ev&&ev.data;
        if(!msg||msg.type!=='NOTES'||!msg.payload||!Array.isArray(msg.payload.notes)) return;
        var waiters=pendingNotes;
        pendingNotes=[];
        for(var i=0;i<waiters.length;i++) waiters[i](msg.payload.notes);
    });

    function requestNotes(){
        return new Promise(function(resolve){
            pendingNotes.push(resolve);
            if(pendingNotes.length===1) post({type:'GET_NOTES'});
        });
    }

    function findNote(notes,wanted){
        var i;
        for(i=0;i<notes.length;i++){
            if(notes[i]&&notes[i].title===wanted) return notes[i];
        }
        var lower=wanted.toLocaleLowerCase();
        for(i=0;i<notes.length;i++){
            var n=notes[i];
            if(n&&typeof n.title==='string'&&
                n.title.trim().toLocaleLowerCase()===lower) return n;
        }
        return null;
    }

    function showMissing(name){
        window.dispatchEvent(new CustomEvent(STATUS_EVENT,{detail:{
            text:'Заметки '+name+' не существует',
            tone:'error',
            timeoutMs:4000
        }}));
    }

    function openByTitle(title){
        requestNotes().then(function(notes){
            var note=findNote(notes,title);
            if(note){
                post({type:'OPEN_NOTE_WINDOW',payload:{id:note.id,title:note.title}});
            } else {
                showMissing(title);
            }
        }).catch(function(){});
    }

    function linkFromEvent(ev){
        var target=ev.target;
        return target&&target.closest?target.closest('a.'+LINK_CLASS):null;
    }

    function ensurePreview(){
        if(preview) return preview;
        preview=document.createElement('div');
        preview.className='taskas-md-node-link-preview';
        preview.setAttribute('aria-hidden','true');
        (document.body||document.documentElement).appendChild(preview);
        return preview;
    }

    function showPreview(link){
        var name=link.getAttribute('data-note-title')||'';
        if(!name){
            hidePreview();
            return;
        }
        var el=ensurePreview();
        el.textContent=name;
        el.style.display='block';
        previewLink=link;
    }

    function hidePreview(){
        previewLink=null;
        if(preview) preview.style.display='none';
    }

    function injectStyle(){
        if(document.getElementById('taskas-md-node-link-style')) return;
        var style=document.createElement('style');
        style.id='taskas-md-node-link-style';
        style.textContent=[
            '.markdown-body a.md-node-link{color:var(--taskas-accent,#5fb79f);text-decoration:underline;text-underline-offset:2px;cursor:pointer;border-radius:3px;padding:0 1px;}',
            '.markdown-body a.md-node-link:hover{text-decoration-thickness:2px;background:rgba(127,127,127,.14);}',
            '.markdown-body a.md-node-link:focus-visible{outline:2px solid var(--taskas-accent,#5fb79f);outline-offset:2px;}',
            '.taskas-md-node-link-preview{position:fixed;left:8px;bottom:8px;z-index:2147483647;max-width:calc(100vw - 20px);padding:3px 8px;border:1px solid var(--taskas-border,#444);border-radius:5px;background:var(--taskas-panel,#2b2f36);color:var(--taskas-text,#e6e6e6);font:12px/1.35 var(--taskas-font-ui,"Segoe UI",sans-serif);box-shadow:0 2px 8px rgba(0,0,0,.25);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;pointer-events:none;display:none;box-sizing:border-box;}'
        ].join('\n');
        (document.head||document.documentElement).appendChild(style);
    }

    function collectTextNodes(root){
        var out=[];
        (function walk(el){
            for(var n=el.firstChild;n;n=n.nextSibling){
                if(n.nodeType===1){
                    if(SKIP_TAGS[n.tagName.toUpperCase()]||
                        (n.classList&&n.classList.contains(LINK_CLASS))||
                        n.isContentEditable) continue;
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
            if(text.indexOf('[[')<0) continue;
            LINK_RE.lastIndex=0;
            var match,last=0,changed=false;
            var frag=document.createDocumentFragment();
            while((match=LINK_RE.exec(text))){
                var name=match[1].trim();
                if(!name) continue;
                if(match.index>last){
                    frag.appendChild(document.createTextNode(text.slice(last,match.index)));
                }
                var a=document.createElement('a');
                a.className=LINK_CLASS;
                a.setAttribute('role','link');
                a.tabIndex=0;
                a.setAttribute('data-note-title',name);
                a.textContent=match[0];
                a.title='Открыть заметку «'+name+'»';
                frag.appendChild(a);
                last=LINK_RE.lastIndex;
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
        if(previewLink&&!previewLink.isConnected) hidePreview();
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

    document.addEventListener('click',function(ev){
        var link=linkFromEvent(ev);
        if(!link) return;
        ev.preventDefault();
        hidePreview();
        var title=(link.getAttribute('data-note-title')||'').trim();
        if(title) openByTitle(title);
    },true);
    document.addEventListener('mouseover',function(ev){
        var link=linkFromEvent(ev);
        if(link) showPreview(link);
    },true);
    document.addEventListener('mouseout',function(ev){
        var link=linkFromEvent(ev);
        if(!link) return;
        var to=ev.relatedTarget;
        if(to&&link.contains(to)) return;
        hidePreview();
    },true);
    document.addEventListener('focusin',function(ev){
        var link=linkFromEvent(ev);
        if(link) showPreview(link);
    },true);
    document.addEventListener('focusout',function(ev){
        var link=linkFromEvent(ev);
        if(link) hidePreview();
    },true);
    document.addEventListener('keydown',function(ev){
        if(ev.key!=='Enter'&&ev.key!==' ') return;
        if(ev.repeat) return;
        var link=linkFromEvent(ev);
        if(!link) return;
        ev.preventDefault();
        hidePreview();
        var title=(link.getAttribute('data-note-title')||'').trim();
        if(title) openByTitle(title);
    },true);

    injectStyle();
    ensurePreview();
    observer=new MutationObserver(onMutations);
    observe();

    var initial=document.querySelectorAll(SELECTOR);
    for(var i=0;i<initial.length;i++) pendingRoots.add(initial[i]);
    if(pendingRoots.size) schedule();
})();
