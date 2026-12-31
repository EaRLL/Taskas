/* md_node_info.js — визуальные блоки-уведомления в заметках Taskas.
 *
 * Подключение: Настройки → Markdown → «Дополнительные JS-файлы»:
 *   md_node_info.js
 * и включить «Разрешить выполнение JS-файлов». После изменения списка
 * файлов или самого JS перезапустите Taskas.
 *
 * Поддерживаются блоки:
 *   > [!INFO] Информация
 *   > Текст
 *
 *   > [!WARNING] Осторожно
 *   > Текст
 *
 *   > [!ERROR]
 *   > Текст
 *
 * Тип определяется без учёта регистра. Текст после маркера в той же строке
 * становится заголовком карточки; если его нет — подставляется заголовок
 * по умолчанию («Информация», «Предупреждение», «Ошибка»). Содержимое
 * цитаты сохраняется как обычный Markdown. Обычные цитаты без маркера
 * не изменяются.
 */
(function(){
    'use strict';

    if(window.__taskasMdNodeInfoInstalled) return;
    window.__taskasMdNodeInfoInstalled=true;

    var SELECTOR='.note-preview .markdown-body';
    var CALLOUT_CLASS='md-callout';
    var MARKER_RE=/^(\s*)\[!\s*([A-Za-z]+)\s*\]\s*/;

    var INFO_ICON='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9"/><path d="M12 11v5"/><path d="M12 7.5h.01"/></svg>';
    var WARNING_ICON='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3.6 22 20H2L12 3.6z"/><path d="M12 9v4.5"/><path d="M12 16.8h.01"/></svg>';
    var ERROR_ICON='<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M13 2 4.5 13.5H11l-1 8.5 9-12.5h-6.5L13 2z"/></svg>';

    var TYPES={
        info:{cls:'info',defaultTitle:'Информация',icon:INFO_ICON},
        warning:{cls:'warning',defaultTitle:'Предупреждение',icon:WARNING_ICON},
        error:{cls:'error',defaultTitle:'Ошибка',icon:ERROR_ICON}
    };

    var pendingRoots=new Set();
    var scheduled=null;
    var observer=null;

    function injectStyle(){
        if(document.getElementById('taskas-md-callout-style')) return;
        var style=document.createElement('style');
        style.id='taskas-md-callout-style';
        style.textContent=[
            '.markdown-body .md-callout{--callout-accent:#3b82f6;margin:1em 0;padding:11px 14px 12px;border:1px solid var(--taskas-border,#3a3f47);border-radius:10px;background:var(--taskas-surface-2,rgba(127,127,127,.08));background:color-mix(in srgb,var(--callout-accent) 11%,var(--taskas-surface,#1f2228));border-color:color-mix(in srgb,var(--callout-accent) 30%,var(--taskas-border,#3a3f47));color:var(--taskas-text,inherit);box-sizing:border-box;}',
            '.markdown-body .md-callout.md-callout-info{--callout-accent:#3b82f6;}',
            '.markdown-body .md-callout.md-callout-warning{--callout-accent:#f59e0b;}',
            '.markdown-body .md-callout.md-callout-error{--callout-accent:#ef4444;}',
            '.markdown-body .md-callout-header{display:flex;align-items:center;gap:8px;min-width:0;line-height:1.4;}',
            '.markdown-body .md-callout-icon{display:inline-flex;align-items:center;justify-content:center;width:18px;height:18px;flex:0 0 auto;color:var(--callout-accent);}',
            '.markdown-body .md-callout-icon svg{display:block;width:18px;height:18px;}',
            '.markdown-body .md-callout-title{color:var(--taskas-text,inherit);font-weight:600;min-width:0;}',
            '.markdown-body .md-callout-body{margin-top:8px;color:var(--taskas-text,inherit);}',
            '.markdown-body .md-callout-body:empty{display:none;}',
            '.markdown-body .md-callout-body>:first-child{margin-top:0;}',
            '.markdown-body .md-callout-body>:last-child{margin-bottom:0;}'
        ].join('\n');
        (document.head||document.documentElement).appendChild(style);
    }

    function findMarker(paragraph){
        var firstText=null;
        for(var n=paragraph.firstChild;n;n=n.nextSibling){
            if(n.nodeType===3){
                if(n.nodeValue.trim()){ firstText=n; break; }
            } else if(n.nodeType===1){
                break; // маркер должен быть обычным текстом в начале строки
            }
        }
        if(!firstText) return null;
        var match=firstText.nodeValue.match(MARKER_RE);
        if(!match) return null;
        var type=String(match[2]).toLowerCase();
        if(!TYPES[type]) return null;
        return {node:firstText,match:match,type:type};
    }

    function transformBlockquote(bq){
        var firstP=bq.firstElementChild;
        if(!firstP||firstP.tagName!=='P') return;
        var marker=findMarker(firstP);
        if(!marker) return;
        var meta=TYPES[marker.type];

        // Убираем [!TYPE] из первого текстового узла.
        marker.node.nodeValue=marker.node.nodeValue.slice(marker.match[0].length);
        if(!marker.node.nodeValue) marker.node.parentNode.removeChild(marker.node);

        // Заголовок — остаток первой строки до <br>; тело — всё после него.
        var br=null;
        var titleParts=[];
        for(var n=firstP.firstChild;n;n=n.nextSibling){
            if(n.nodeType===1&&n.tagName==='BR'){ br=n; break; }
            titleParts.push(n.textContent||'');
        }
        var title=titleParts.join('').trim();
        if(br){
            while(firstP.firstChild&&firstP.firstChild!==br){
                firstP.removeChild(firstP.firstChild);
            }
            if(firstP.firstChild===br) firstP.removeChild(br);
        } else {
            while(firstP.firstChild) firstP.removeChild(firstP.firstChild);
        }
        if(firstP.parentNode&&!firstP.textContent.trim()&&
            !firstP.querySelector('img,svg,video,iframe,table,pre,ul,ol,hr,input,button')){
            firstP.parentNode.removeChild(firstP);
        }

        var body=document.createElement('div');
        body.className='md-callout-body';
        while(bq.firstChild) body.appendChild(bq.firstChild);
        while(body.firstChild&&body.firstChild.nodeType===3&&!body.firstChild.nodeValue.trim()){
            body.removeChild(body.firstChild);
        }
        while(body.lastChild&&body.lastChild.nodeType===3&&!body.lastChild.nodeValue.trim()){
            body.removeChild(body.lastChild);
        }

        var callout=document.createElement('div');
        callout.className=CALLOUT_CLASS+' '+CALLOUT_CLASS+'-'+meta.cls;
        callout.setAttribute('role','note');
        callout.setAttribute('data-callout-type',meta.cls);

        var header=document.createElement('div');
        header.className='md-callout-header';
        var icon=document.createElement('span');
        icon.className='md-callout-icon';
        icon.setAttribute('aria-hidden','true');
        icon.innerHTML=meta.icon;
        var titleEl=document.createElement('span');
        titleEl.className='md-callout-title';
        titleEl.textContent=title||meta.defaultTitle;
        header.appendChild(icon);
        header.appendChild(titleEl);
        callout.appendChild(header);
        if(body.firstChild) callout.appendChild(body);

        bq.parentNode.replaceChild(callout,bq);
    }

    function processRoot(root){
        if(!root||!root.isConnected) return;
        var blocks=root.querySelectorAll('blockquote');
        for(var i=0;i<blocks.length;i++) transformBlockquote(blocks[i]);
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
                if(roots[i].isConnected) processRoot(roots[i]);
            }
        } finally {
            observe();
        }
    }

    function schedule(){
        if(scheduled!==null) return;
        scheduled=window.setTimeout(flush,0);
    }

    injectStyle();
    observer=new MutationObserver(onMutations);
    observe();

    var initial=document.querySelectorAll(SELECTOR);
    for(var i=0;i<initial.length;i++) pendingRoots.add(initial[i]);
    if(pendingRoots.size) schedule();
})();
