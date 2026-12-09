// theme.ts — применяет CSS-тему, полученную от C++.
//
// Тема — это CSS-файл (themes/*.css). C++ присылает его текст в
// SETTINGS/THEME; здесь он вставляется в <style id="taskas-theme"> ПОСЛЕ
// бандла стилей. Inline-переменные больше не используются, иначе они
// перебивали бы CSS темы.
import React,{useEffect} from 'react';
import {sendMessage,onMessage} from '../ipc';
import {isSETTINGS,isTHEME} from '../ipc/types';

type CssVarColors=Record<string,string>;   // fallback для старых сборок C++

function themeStyleEl(): HTMLStyleElement {
    let el=document.getElementById('taskas-theme') as HTMLStyleElement|null;
    if(!el) {
        el=document.createElement('style');
        el.id='taskas-theme';
        document.head.appendChild(el);
    }
    return el;
}

function applyThemeCss(css: string|undefined): boolean {
    if(!css) return false;
    themeStyleEl().textContent=css;
    return true;
}

// Fallback для старых C++ без поля css: цвета приходят как RRGGBB.
function applyColors(colors: CssVarColors) {
    const root=document.documentElement;
    for(const [cssVar,hex] of Object.entries(colors)) {
        if(!cssVar.startsWith('--taskas-')) continue;
        if(!/^[0-9A-Fa-f]{6}$/.test(hex)) continue;
        root.style.setProperty(cssVar,'#'+hex);
    }
}

export const ThemeProvider: React.FC<{children: React.ReactNode}>=({children}) => {
    useEffect(() => {
        const off=onMessage((msg) => {
            if(isTHEME(msg)) {
                if(!applyThemeCss(msg.payload.css)) applyColors(msg.payload.colors);
            } else if(isSETTINGS(msg)) {
                if(!applyThemeCss(msg.payload.css)) applyColors(msg.payload.colors);
            }
        });
        sendMessage('GET_SETTINGS');
        return off;
    },[]);

    return React.createElement(React.Fragment,null,children);
};
