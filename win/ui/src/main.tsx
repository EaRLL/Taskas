// main.tsx — точка входа React-приложения.
import React from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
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
                    <b>Ошибка интерфейса</b>
                    <div style={{marginTop: 6, fontSize: 13}}>
                        {err.message || String(err)}
                    </div>
                    <div style={{marginTop: 6, fontSize: 12, opacity: 0.8}}>
                        Данные не изменены. Перезагрузите интерфейс; если ошибка
                        повторяется — сообщите её текст разработчику.
                    </div>
                </div>
                <div style={{display: 'flex', gap: 8}}>
                    <button className="modal-btn primary" onClick={() => window.location.reload()}>
                        Перезагрузить
                    </button>
                </div>
            </div>
        );
    }
}

createRoot(rootEl).render(
    <React.StrictMode>
        <ErrorBoundary>
            <App />
        </ErrorBoundary>
    </React.StrictMode>
);
