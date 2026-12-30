// ipc.ts — обёртка над window.chrome.webview для C++ <-> JS.
// Сообщения — JSON-объекты { type: string; payload?: unknown }.

export type IpcMessage<T = unknown> = {
    type: string;
    payload?: T;
};

// window.chrome.webview появляется только внутри WebView2.
// В обычном браузере (npm run dev) его нет — эмулируем no-op,
// чтобы можно было отлаживать UI в браузере без C++.
type WebViewBridge = {
    postMessage: (msg: unknown) => void;
    addEventListener: (
        ev: 'message',
        cb: (e: { data: unknown }) => void
    ) => void;
    removeEventListener: (
        ev: 'message',
        cb: (e: { data: unknown }) => void
    ) => void;
};

type ChromeWebViewGlobal = {
    chrome?: {
        webview?: WebViewBridge;
    };
};

function getBridge(): WebViewBridge | null {
    const g = window as unknown as ChromeWebViewGlobal;
    return g.chrome?.webview ?? null;
}

// Несколько провайдеров на старте просят одни и те же настройки.
// Ответ C++ широковещательный, поэтому одинаковые запросы в пределах
// короткого окна можно схлопнуть в один (иначе 5-6 GET_SETTINGS подряд).
const lastSharedRequestAt: Record<string, number> = {};
function isDuplicateSharedRequest(type: string): boolean {
    if(type!=='GET_SETTINGS'&&type!=='GET_MARKDOWN_EXTRAS') return false;
    const now=performance.now();
    const prev=lastSharedRequestAt[type];
    if(prev!==undefined&&now-prev<80) return true;
    lastSharedRequestAt[type]=now;
    return false;
}

// Отправить сообщение в C++. Если мы в браузере (нет WebView2) —
// логируем в консоль (удобно при разработке через npm run dev).
export function sendMessage(type: string, payload?: unknown): void {
    if(payload===undefined&&isDuplicateSharedRequest(type)) return;
    const msg: IpcMessage = payload === undefined
        ? { type }
        : { type, payload };
    const bridge = getBridge();
    if (!bridge) {
        // eslint-disable-next-line no-console
        console.log('[ipc:dev] ->', msg);
        return;
    }
    bridge.postMessage(msg);
}

// Подписка на сообщения из C++. Возвращает функцию отписки.
export function onMessage(
    handler: (msg: IpcMessage) => void
): () => void {
    const bridge = getBridge();
    if (!bridge) {
        // eslint-disable-next-line no-console
        console.log('[ipc:dev] onMessage: WebView2 is unavailable; subscription is a no-op');
        return () => { };
    }
    const cb = (e: { data: unknown }) => {
        const data = e.data;
        if (data && typeof data === 'object' && 'type' in (data as object)) {
            handler(data as IpcMessage);
        } else {
            // eslint-disable-next-line no-console
            console.warn('[ipc] Invalid message:', data);
        }
    };
    bridge.addEventListener('message', cb);
    return () => {
        bridge.removeEventListener('message', cb);
    };
}
