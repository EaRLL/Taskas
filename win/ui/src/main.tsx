// main.tsx — точка входа React-приложения.
import React,{useContext,useEffect,useState} from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
import {sendMessage,onMessage} from './ipc';
import {getLanguagePayload,setLanguagePayload,type LanguagePayload,t} from './i18n';
import {isSETTINGS,isLANG_CHANGED} from './ipc/types';
// КРИТИЧНО: импорт CSS. Без него Vite не выпустит assets/index.css,
// и UiHost упадёт с "Read assets/index.css failed".
import './styles/global.css';
import './styles/redesign.css';

const rootEl = document.getElementById('root');
if (!rootEl) {
    throw new Error('Root element #root not found');
}

// Диагностика: проверяем, что CSS реально применился.
// Ожидаем тёмный фон выбранной темы (--taskas-bg); если body белый — CSS не загрузился.
if (import.meta.env.DEV) {
    window.addEventListener('DOMContentLoaded', () => {
        const bg = getComputedStyle(document.body).backgroundColor;
        // eslint-disable-next-line no-console
        console.log('[ui] body background =', bg);
    });
}

// ErrorBoundary: без него любое исключение при рендере (например, не-строка
// в task.text после синхронизации с сервером) размонтирует всё дерево и
// оставляет ПУСТОЕ окно без сообщения и без выхода, кроме перезапуска.
interface BoundaryState {
    error: Error | null;
}

class ErrorBoundary extends React.Component<{children: React.ReactNode},BoundaryState> {
    state: BoundaryState = {error: null};

    static getDerivedStateFromError(error: Error): BoundaryState {
        return {error};
    }

    componentDidCatch(error: Error, info: React.ErrorInfo): void {
        // eslint-disable-next-line no-console
        console.error('[ui] render error', error, info.componentStack);
    }

    render() {
        const err = this.state.error;
        if (!err) return this.props.children;
        return (
            <div className="app app-full" style={{padding: 24, gap: 12}}>
                <div className="app-alert" role="alert" style={{display: 'block'}}>
                    <b>{t('lng_interface_error')}</b>
                    <div style={{marginTop: 6, fontSize: 13}}>
                        {err.message || String(err)}
                    </div>
                    <div style={{marginTop: 6, fontSize: 12, opacity: 0.8}}>
                        {t('lng_data_changed_reload_interface_error_persists_report_text')}
                    </div>
                </div>
                <div style={{display: 'flex', gap: 8}}>
                    <button className="modal-btn primary" onClick={() => window.location.reload()}>
                        {t('lng_reload')}
                    </button>
                </div>
            </div>
        );
    }
}

// LanguageRoot: получает словарь из C++ и перерисовывает дерево при смене
// языка. Важно: без key по языку — раньше он перемонтировал App и терял
// несохранённый ввод в редакторах (debounce не успевал сохранить текст).
// Теперь App рендерится внутри LanguageRoot и обновляется обычным
// ререндером: состояние компонентов и таймеры debounce сохраняются.
const LanguageContext=React.createContext<LanguagePayload>(getLanguagePayload());

// Подписка на контекст гарантирует перерисовку обёртки при смене словаря,
// даже если App когда-нибудь станет мемоизированным. App при этом остаётся
// тем же компонентом на той же позиции — состояние и черновики сохраняются.
const LanguageApp: React.FC=() => {
    useContext(LanguageContext);
    return <App />;
};

const LanguageRoot: React.FC=() => {
    const [language,setLanguage]=useState<LanguagePayload>(() => getLanguagePayload());

    useEffect(() => {
        const applyLanguage=(next: LanguagePayload) => {
            setLanguagePayload(next);
            // Копия объекта: React гарантированно перерисует подписчиков,
            // даже если код языка тот же (обновился только словарь).
            setLanguage({...getLanguagePayload()});
        };

        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                // isSETTINGS проверяет только тип payload: на всякий случай
                // не падаем на null/неполном объекте от старых сборок C++.
                const language=msg.payload ? msg.payload.language : undefined;
                if(language) applyLanguage(language);
                return;
            }
            if(isLANG_CHANGED(msg)) {
                // C++ присылает полный объект языка (включая available);
                // если старый payload без списка — сохраняем его из SETTINGS.
                const current=getLanguagePayload();
                applyLanguage({
                    code: msg.payload.code,
                    name: msg.payload.name,
                    available: msg.payload.available??current.available,
                    strings: msg.payload.strings,
                });
            }
        });
        sendMessage('GET_SETTINGS');
        return off;
    },[]);

    return (
        <LanguageContext.Provider value={language}>
            <ErrorBoundary>
                <LanguageApp />
            </ErrorBoundary>
        </LanguageContext.Provider>
    );
};

createRoot(rootEl).render(
    <React.StrictMode>
        <LanguageRoot />
    </React.StrictMode>
);
