import React,{useEffect,useRef,useState} from 'react';
import QRCode from 'qrcode';
import {useShare} from '../store/share';
import {isCOPY_QR_IMAGE_RESULT,isSETTINGS} from '../ipc/types';
import {onMessage,sendMessage} from '../ipc';
import Modal from './dialogs/Modal';
import './share.css';

// Во ВСЕХ режимах «Обмен» использует один короткий код — 4 цифры
// (t25/t26: сервер Taskas отдаёт код как opId).
// Раньше в серверном режиме был 32-hex file_id, из-за чего формат поля
// «Скачать» зависел от режима; теперь код единый.
const CODE_LENGTH=4;

// t26/t34: единственный пользовательский идентификатор — 4-значный код.
// 32-hex file_id в UI не показываем и QR с ним не строим.
function isShortCode(value: string|undefined|null): boolean {
    return !!value&&/^\d{4}$/.test(value);
}

// t34: машинные коды ошибок сервера важнее текста C++ (который может
// описывать 507 как «квоту» и т.п.). Если поля нет — показываем текст C++.
function fileErrorText(error: string|undefined, errorCode: string|undefined): string {
    switch(errorCode) {
        case 'codes_exhausted':
            return 'Закончились свободные 4-значные коды на сервере Taskas. '
                +'Удалите ненужные файлы, чтобы освободить код.';
        case 'storage_busy':
            return 'Хранилище сервера Taskas временно занято — повторите попытку позже.';
        case 'quota_exceeded':
            return 'Превышен лимит хранилища на сервере Taskas — удалите ненужные файлы.';
        case 'file_too_large':
        case 'payload_too_large':
            return 'Файл превышает допустимый размер для сервера Taskas.';
        case 'file_not_found':
            return 'Файл с таким кодом не найден на сервере Taskas '
                +'(возможно, удалён или код неверный).';
        case 'file_missing':
            return 'Содержимое файла потеряно на сервере Taskas — загрузите файл заново.';
        case 'hash_mismatch':
        case 'size_mismatch':
            return 'Файл изменился во время загрузки на сервер Taskas — повторите загрузку.';
        default:
            return error&&error.trim()!==''? error:'Неизвестная ошибка «Обмена».';
    }
}

// Куда реально уходят файлы «Обмена» (см. t14/t25):
//   server — собственный сервер Taskas;
//   offline — обмена нет: доступен только при настроенном сервере;
//   unknown — SETTINGS ещё не пришли, показываем нейтральные тексты.
type ShareMode='server'|'offline'|'unknown';

interface ShareTexts {
    uploadTitle: string;
    downloadTitle: string;
}

const SHARE_TEXTS: Record<ShareMode,ShareTexts>={
    server: {
        uploadTitle: 'Загрузить файл на сервер Taskas',
        downloadTitle: 'Скачать файл с сервера Taskas по коду',
    },
    offline: {
        uploadTitle: 'Загрузить файл',
        downloadTitle: 'Скачать файл по коду',
    },
    unknown: {
        uploadTitle: 'Загрузить файл',
        downloadTitle: 'Скачать файл по коду',
    },
};

function formatBytes(n: number): string {
    if(!Number.isFinite(n)||n<0) return '?';
    if(n<1024) return `${n} Б`;
    if(n<1024*1024) return `${(n/1024).toFixed(1)} КБ`;
    return `${(n/1024/1024).toFixed(2)} МБ`;
}

const SharePanel: React.FC=() => {
    const {
        phase,picked,progress,uploadResult,downloadResult,error,cancelling,cancelled,
        uploadModalDismissed,pickFile,upload,download,cancel,reset,dismissUploadModal,
    }=useShare();

    const [downloadCode,setDownloadCode]=useState('');
    const [codeTouched,setCodeTouched]=useState(false);
    const codeRefs=useRef<Array<HTMLInputElement|null>>([]);
    // Режим синхронизации определяет, куда уходят файлы, поэтому тексты и
    // подсказки зависят от него. Минимальный путь: SharePanel монтируется
    // при открытии вкладки и сама запрашивает GET_SETTINGS (отдельного
    // settings-стора в UI нет), дальше обновляемся по каждому SETTINGS.
    const [syncMode,setSyncMode]=useState<number|null>(null);
    useEffect(() => {
        const off=onMessage((msg) => {
            if(isSETTINGS(msg)) {
                setSyncMode(msg.payload.system?.sync ?? null);
            }
        });
        sendMessage('GET_SETTINGS');
        return off;
    },[]);

    const showUploadSuccess=!!uploadResult&&uploadResult.ok&&
        isShortCode(uploadResult.opId)&&!uploadModalDismissed;

    const busy=phase==='uploading'||phase==='downloading';
    const progressPct=(() => {
        if(!progress||progress.total<=0) return 0;
        return Math.min(100,Math.round((progress.done/progress.total)*100));
    })();

    const mode: ShareMode=
        syncMode===2? 'server':
        syncMode===0? 'offline':'unknown';
    const texts=SHARE_TEXTS[mode];

    // Оффлайн: «Обмен» полностью заблокирован (H3/UI-01) — и в UI, и в C++.
    const exchangeBlocked=mode==='offline';

    const uploadCodeValid=!!uploadResult&&uploadResult.ok&&isShortCode(uploadResult.opId);
    const uploadCodeMissing=!!uploadResult&&uploadResult.ok&&!uploadCodeValid;

    const codeComplete=downloadCode.length===CODE_LENGTH;
    // Ошибку показываем сразу при неполном вводе (и после ухода из поля,
    // если оно осталось пустым), а не только по клику на недоступную кнопку.
    const codeInvalid=!codeComplete&&(downloadCode.length>0||codeTouched);
    const downloadEnabled=codeComplete&&!busy&&!exchangeBlocked;

    const submitDownload=() => {
        if(exchangeBlocked||busy) return;
        if(!codeComplete) {
            setCodeTouched(true);
            return;
        }
        download(downloadCode);
    };

    const handlePick=() => {
        if(exchangeBlocked||busy) return;
        pickFile();
    };

    const handleUpload=() => {
        if(exchangeBlocked||busy) return;
        upload();
    };

    const setCodeAt=(idx: number,value: string) => {
        const clean=value.replace(/\D/g,'');
        if(clean.length>1) {
            const next=(downloadCode.slice(0,idx)+clean).replace(/\D/g,'').slice(0,CODE_LENGTH);
            setDownloadCode(next);
            setCodeTouched(true);
            codeRefs.current[Math.min(next.length,CODE_LENGTH-1)]?.focus();
            return;
        }
        const chars=Array.from({length:CODE_LENGTH},(_,i) => downloadCode[i]??'');
        chars[idx]=clean.slice(-1);
        const next=chars.join('').slice(0,CODE_LENGTH);
        setDownloadCode(next);
        setCodeTouched(true);
        if(clean&&idx<CODE_LENGTH-1) codeRefs.current[idx+1]?.focus();
    };

    const handleCodeKeyDown=(idx: number,e: React.KeyboardEvent<HTMLInputElement>) => {
        if(e.key==='Enter') {
            e.preventDefault();
            submitDownload();
            return;
        }
        if(e.key==='Backspace'&&!downloadCode[idx]&&idx>0) {
            codeRefs.current[idx-1]?.focus();
        }
    };

    const disabledReason=exchangeBlocked? 'Обмен недоступен в оффлайн-режиме':undefined;

    return (
        <>
        <div className="share-panel" data-sync-mode={mode}>
            {mode==='offline'&&(
                <div className="share-warning" role="note">
                    <div>
                        <b>Обмен недоступен в оффлайн-режиме.</b> Файлы можно передавать
                        только через сервер Taskas — переключите режим
                        синхронизации в настройках (вкладка «Общие»).
                    </div>
                </div>
            )}

            <div className="share-section">
                <h2 className="share-section-title">{texts.uploadTitle}</h2>
                <div className="share-section-subtitle">
                    Передавайте файлы безопасно и быстро
                </div>
                <div
                    className={`share-dropzone${picked&&picked.ok? ' has-file':''}`}
                    role="button"
                    tabIndex={exchangeBlocked||busy? -1:0}
                    title={disabledReason??'Выбрать файл'}
                    aria-disabled={exchangeBlocked||busy}
                    onClick={handlePick}
                    onKeyDown={(e) => {
                        if(e.key==='Enter'||e.key===' ') {
                            e.preventDefault();
                            handlePick();
                        }
                    }}
                    onDragOver={(e) => { e.preventDefault(); }}
                    onDrop={(e) => {
                        e.preventDefault();
                        // WebView2 не отдаёт полный путь файла из HTML drop —
                        // открываем системный выбор файла (без ложной загрузки).
                        handlePick();
                    }}
                >
                    <div className="share-dropzone-icon" aria-hidden="true">
                        <svg width="34" height="34" viewBox="0 0 24 24" fill="none"
                            stroke="currentColor" strokeWidth="1.7"
                            strokeLinecap="round" strokeLinejoin="round">
                            <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"></path>
                            <polyline points="14 2 14 8 20 8"></polyline>
                            <line x1="12" y1="18" x2="12" y2="12"></line>
                            <polyline points="9 15 12 12 15 15"></polyline>
                        </svg>
                    </div>
                    <div className="share-dropzone-title">
                        {picked&&picked.ok? picked.name:'Перетащите файл сюда'}
                    </div>
                    <div className="share-dropzone-hint">
                        {picked&&picked.ok? 'Нажмите, чтобы выбрать другой файл':'или выберите файл на компьютере'}
                    </div>
                </div>

                <div className="share-row share-upload-row">
                    <button
                        className="share-btn primary"
                        onClick={handleUpload}
                        disabled={!picked||!picked.ok||busy||exchangeBlocked}
                        title={disabledReason}
                    >
                        + Загрузить
                    </button>
                </div>

                {phase==='uploading'&&(
                    <>
                        <div
                            className="share-progress"
                            role="progressbar"
                            aria-label="Загрузка файла"
                            aria-valuemin={0}
                            aria-valuemax={100}
                            aria-valuenow={progressPct}
                        >
                            <div className="share-progress-fill" style={{width: `${progressPct}%`}} />
                        </div>
                        <div className="share-progress-text" aria-live="polite">
                            {progress? `${progressPct}% (${formatBytes(progress.done)} / ${formatBytes(progress.total)})` : 'Подготовка...'}
                        </div>
                        <div className="share-row" style={{marginTop: 8}}>
                            <button className="share-btn" onClick={cancel} disabled={cancelling}>Отменить</button>
                        </div>
                    </>
                )}

                {cancelled&&(
                    <div className="share-info" role="status">Отменено</div>
                )}

                {uploadCodeMissing&&(
                    <div className="share-warning" role="alert">
                        <div>
                            <b>Сервер не вернул 4-значный код.</b> Файл загружен, но
                            передать его по коду сейчас нельзя — обновите сервер Taskas
                            (нужна поддержка коротких кодов) и повторите загрузку.
                        </div>
                        {uploadResult&&uploadResult.error&&(
                            <div>{uploadResult.error}</div>
                        )}
                    </div>
                )}
                {uploadResult&&!uploadResult.ok&&(
                    <div className="share-error" role="alert">
                        Ошибка загрузки: {fileErrorText(uploadResult.error,uploadResult.errorCode)}
                    </div>
                )}
            </div>

            <div className="share-section">
                <h2 className="share-section-title">{texts.downloadTitle}</h2>
                <div className="share-section-subtitle">
                    Файл доступен по 4-значному коду
                </div>
                <div className="share-code-boxes" aria-invalid={codeInvalid||undefined}>
                    {Array.from({length: CODE_LENGTH},(_,i) => (
                        <input
                            key={i}
                            ref={(el) => { codeRefs.current[i]=el; }}
                            className="share-code-input"
                            type="text"
                            inputMode="numeric"
                            pattern="[0-9]"
                            maxLength={1}
                            placeholder="0"
                            autoComplete="off"
                            spellCheck={false}
                            aria-label={`Цифра ${i+1} из ${CODE_LENGTH}`}
                            aria-invalid={codeInvalid||undefined}
                            value={downloadCode[i]??''}
                            onChange={(e) => setCodeAt(i,e.target.value)}
                            onKeyDown={(e) => handleCodeKeyDown(i,e)}
                            onBlur={() => setCodeTouched(true)}
                            disabled={busy||exchangeBlocked}
                            title={disabledReason}
                        />
                    ))}
                </div>
                <div className="share-download-actions">
                    <button
                        className="share-btn primary"
                        onClick={submitDownload}
                        disabled={!downloadEnabled}
                        title={disabledReason}
                    >
                        Скачать
                    </button>
                </div>
                <div className="share-hint" id="taskas-share-code-hint">
                    Код можно запросить у отправителя
                </div>
                {codeInvalid&&(
                    <div className="share-error" role="alert">
                        Введите 4-значный код
                    </div>
                )}

                {phase==='downloading'&&(
                    <>
                        <div
                            className="share-progress"
                            role="progressbar"
                            aria-label="Скачивание файла"
                            aria-valuemin={0}
                            aria-valuemax={100}
                            aria-valuenow={progressPct}
                        >
                            <div className="share-progress-fill" style={{width: `${progressPct}%`}} />
                        </div>
                        <div className="share-progress-text" aria-live="polite">
                            {progress? `${progressPct}% (${formatBytes(progress.done)} / ${formatBytes(progress.total)})` : 'Подготовка...'}
                        </div>
                        <div className="share-row" style={{marginTop: 8}}>
                            <button className="share-btn" onClick={cancel} disabled={cancelling}>Отменить</button>
                        </div>
                    </>
                )}

                {downloadResult&&downloadResult.ok&&(
                    <div className="share-success" role="status">
                        {downloadResult.canceled? (
                            <div>Отменено</div>
                        ):(
                            <>
                                <div>{downloadResult.savedPath? `Сохранено: ${downloadResult.savedPath}`:'Отменено'}</div>
                                {downloadResult.checksumVerified===true&&(
                                    <div className="share-checksum">Целостность подтверждена.</div>
                                )}
                                {downloadResult.checksumVerified===false&&(
                                    <div className="share-warning" role="alert">
                                        Целостность не подтверждена: контрольная сумма не совпала.
                                        Файл мог измениться — использовать его не рекомендуется.
                                    </div>
                                )}
                                {downloadResult.checksumVerified===undefined&&(
                                    <div className="share-hint">
                                        Целостность не проверена (сервер/клиент не передал результат
                                        сверки контрольной суммы).
                                    </div>
                                )}
                            </>
                        )}
                    </div>
                )}
                {downloadResult&&!downloadResult.ok&&(
                    <div className="share-error" role="alert">
                        Ошибка скачивания: {fileErrorText(downloadResult.error,downloadResult.errorCode)}
                        {downloadResult.savedPath&&(
                            <div className="share-hint">
                                {downloadResult.checksumVerified===false
                                    ? 'Контрольная сумма не совпала: файл сохранён как '
                                    : 'Файл сохранён как '}
                                <code>{downloadResult.savedPath}</code>
                                {downloadResult.checksumVerified===false
                                    ? ' — использовать его не рекомендуется.'
                                    : ', но операция завершилась ошибкой.'}
                            </div>
                        )}
                    </div>
                )}
            </div>

            {error&&(
                <div className="share-error" role="alert" style={{marginTop: 8}}>
                    {error}
                    <button className="share-btn" style={{marginLeft: 8}} onClick={reset}>Сбросить</button>
                </div>
            )}
        </div>
        {showUploadSuccess&&uploadResult&&uploadResult.ok&&(
            <UploadSuccessModal
                fileName={uploadResult.originalName||picked?.name||'Файл'}
                code={uploadResult.opId}
                contentMd5={uploadResult.contentMd5}
                onClose={dismissUploadModal}
            />
        )}
    </>
    );
};

// Рисуем «Ночь» вручную: органические модули + квадратные глаза + знак Taskas.
// Матрица — настоящий QR с коррекцией H; 400px — ровно x2 от прежних 200px.
function drawUploadQr(canvas: HTMLCanvasElement,payload: string) {
    const cssSize=400;
    const dpr=Math.max(1,Math.min(3,window.devicePixelRatio||1));
    canvas.width=Math.round(cssSize*dpr);
    canvas.height=Math.round(cssSize*dpr);
    canvas.style.width=`${cssSize}px`;
    canvas.style.height=`${cssSize}px`;
    const ctx=canvas.getContext('2d');
    if(!ctx) return;
    ctx.setTransform(dpr,0,0,dpr,0,0);
    ctx.clearRect(0,0,cssSize,cssSize);

    const light='#F9F7F0';
    const dark='#123D33';
    const accent='#3D8B70';
    ctx.fillStyle=light;
    ctx.fillRect(0,0,cssSize,cssSize);

    const qr=QRCode.create(payload,{errorCorrectionLevel:'H'});
    const n=qr.modules.size;
    const quiet=4;
    const module=Math.floor(cssSize/(n+quiet*2));
    const qrSize=module*(n+quiet*2);
    const base=(cssSize-qrSize)/2;
    const qx=base+quiet*module;
    const qy=qx;

    const roundRect=(x: number,y: number,w: number,h: number,r: number) => {
        const rr=Math.min(r,w/2,h/2);
        ctx.beginPath();
        ctx.moveTo(x+rr,y);
        ctx.arcTo(x+w,y,x+w,y+h,rr);
        ctx.arcTo(x+w,y+h,x,y+h,rr);
        ctx.arcTo(x,y+h,x,y,rr);
        ctx.arcTo(x,y,x+w,y,rr);
        ctx.closePath();
    };

    const finders=[[0,0],[n-7,0],[0,n-7]] as const;
    const inFinder=(col: number,row: number) => finders.some(([fx,fy]) =>
        col>=fx&&col<fx+7&&row>=fy&&row<fy+7);

    // Данные: соседние блоки слегка перекрываются, получаются живые «капли».
    ctx.fillStyle=dark;
    for(let row=0;row<n;row++) {
        for(let col=0;col<n;col++) {
            if(qr.modules.get(row,col)!==1||inFinder(col,row)) continue;
            const grow=module*0.075;
            roundRect(
                qx+col*module-grow,
                qy+row*module-grow,
                module+grow*2,
                module+grow*2,
                module*0.54
            );
            ctx.fill();
        }
    }

    // Квадратные скруглённые глаза — как в референсе «Ночь».
    for(const [fx,fy] of finders) {
        const x=qx+fx*module;
        const y=qy+fy*module;
        ctx.fillStyle=dark;
        roundRect(x,y,module*7,module*7,module*1.15);
        ctx.fill();
        ctx.fillStyle=light;
        roundRect(x+module,y+module,module*5,module*5,module*0.75);
        ctx.fill();
        ctx.fillStyle=dark;
        roundRect(x+module*2,y+module*2,module*3,module*3,module*0.48);
        ctx.fill();
    }

    // Центральный знак Taskas.
    const cx=qx+n*module/2;
    const cy=qy+n*module/2;
    ctx.fillStyle=light;
    ctx.beginPath();
    ctx.arc(cx,cy,module*4.4,0,Math.PI*2);
    ctx.fill();
    ctx.fillStyle=accent;
    ctx.beginPath();
    ctx.arc(cx,cy,module*3.5,0,Math.PI*2);
    ctx.fill();
    ctx.strokeStyle='#F6FFF9';
    ctx.lineWidth=Math.max(3,module*0.5);
    ctx.lineCap='round';
    ctx.lineJoin='round';
    ctx.beginPath();
    ctx.moveTo(cx-module*1.45,cy+module*0.05);
    ctx.lineTo(cx-module*0.35,cy+module*1.15);
    ctx.lineTo(cx+module*1.5,cy-module*1.15);
    ctx.stroke();
    ctx.fillStyle='#F6FFF9';
    ctx.beginPath();
    ctx.arc(cx+module*1.35,cy-module*1.55,module*0.22,0,Math.PI*2);
    ctx.fill();
}

interface UploadSuccessProps {
    fileName: string;
    code: string;
    contentMd5?: string;
    onClose: () => void;
}

const UploadSuccessModal: React.FC<UploadSuccessProps>=({fileName,code,contentMd5,onClose}) => {
    const canvasRef=useRef<HTMLCanvasElement|null>(null);
    const [copyState,setCopyState]=useState<'idle'|'copying'|'ok'|'error'>('idle');
    const resetTimerRef=useRef<number|null>(null);
    const payload=contentMd5
        ? `TASKAS|id=${code}|md5=${contentMd5}`
        : `TASKAS|id=${code}`;

    useEffect(() => {
        if(canvasRef.current) drawUploadQr(canvasRef.current,payload);
        setCopyState('idle');
    },[payload]);

    useEffect(() => () => {
        if(resetTimerRef.current!==null) window.clearTimeout(resetTimerRef.current);
    },[]);

    useEffect(() => {
        // WebView2 с NavigateToString не даёт Clipboard API для картинок —
        // копирование выполняет C++ и присылает результат.
        const off=onMessage((msg) => {
            if(!isCOPY_QR_IMAGE_RESULT(msg)) return;
            setCopyState(msg.payload.ok?'ok':'error');
            if(resetTimerRef.current!==null) window.clearTimeout(resetTimerRef.current);
            resetTimerRef.current=window.setTimeout(() => setCopyState('idle'),2200);
        });
        return off;
    },[]);

    const copyQrImage=() => {
        const canvas=canvasRef.current;
        if(!canvas) return;
        setCopyState('copying');
        sendMessage('COPY_QR_IMAGE',{dataUrl: canvas.toDataURL('image/png')});
    };

    const copyHint=copyState==='copying'
        ? 'Копирую QR-код…'
        : copyState==='ok'
            ? 'QR-код скопирован в буфер обмена'
            : copyState==='error'
                ? 'Не удалось скопировать QR-код'
                : 'Скопировать в буфер при нажатии на QR-код';

    return (
        <Modal
            title={fileName}
            onClose={onClose}
            className="share-upload-modal"
            footer={<button className="modal-btn primary" onClick={onClose}>Готово</button>}
        >
            <div className="share-upload-modal-body">
                <button
                    type="button"
                    className="share-upload-qr-shell"
                    onClick={copyQrImage}
                    title="Скопировать QR-код как картинку"
                    aria-label="Скопировать QR-код в буфер обмена как картинку"
                >
                    <canvas
                        ref={canvasRef}
                        className="share-upload-qr"
                        data-qr-payload={payload}
                        role="img"
                        aria-label="QR-код для передачи файла"
                    />
                </button>
                <div
                    className={`share-upload-qr-hint${copyState==='error'?' is-error':''}`}
                    aria-live="polite"
                >
                    {copyHint}
                </div>
                <div className="share-upload-code" aria-label={`Код передачи ${code}`}>
                    {code.split('').map((digit,i) => <span key={i}>{digit}</span>)}
                </div>
            </div>
        </Modal>
    );
};

export default SharePanel;
