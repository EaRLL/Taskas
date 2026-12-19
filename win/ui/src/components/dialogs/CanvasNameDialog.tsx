// CanvasNameDialog.tsx — имя нового холста.
import React,{useState} from 'react';
import Modal from './Modal';
import {t} from '../../i18n';

interface Props {
    onClose: () => void;
    onConfirm: (name: string) => void;
}

const CANVAS_TITLE_MAX=120;

const CanvasNameDialog: React.FC<Props>=({onClose,onConfirm}) => {
    const [name,setName]=useState('');
    const [error,setError]=useState<string|null>(null);

    const handleOk=() => {
        const trimmed=name.trim();
        if(!trimmed) {
            setError(t('lng_canvas_name_required'));
            return;
        }
        if(trimmed.length>CANVAS_TITLE_MAX) {
            setError(t('lng_name_too_long_maximum_characters',{max:CANVAS_TITLE_MAX}));
            return;
        }
        onConfirm(trimmed);
        onClose();
    };

    return (
        <Modal
            title={t('lng_new_canvas')}
            onClose={onClose}
            footer={
                <>
                    <button className="modal-btn" onClick={onClose}>{t('lng_cancel')}</button>
                    <button className="modal-btn primary" onClick={handleOk}>{t('lng_add')}</button>
                </>
            }
        >
            <div className="modal-field">
                <label className="modal-label" htmlFor="taskas-canvas-name">{t('lng_name')}</label>
                <input
                    id="taskas-canvas-name"
                    className="modal-input"
                    value={name}
                    maxLength={CANVAS_TITLE_MAX}
                    autoComplete="off"
                    placeholder={t('lng_canvas_name_placeholder')}
                    onChange={(e) => {setName(e.target.value); setError(null);}}
                    autoFocus
                    onKeyDown={(e) => {if(e.key==='Enter') handleOk();}}
                />
                {error&&<div className="modal-error" role="alert">{error}</div>}
            </div>
        </Modal>
    );
};

export default CanvasNameDialog;
