// NoteNameDialog.tsx — диалог «Новая заметка».
import React,{useState} from 'react';
import Modal from './Modal';
import {t} from '../../i18n';

interface Props {
    onClose: () => void;
    onConfirm: (name: string) => void;
}

// Имя заметки уходит в C++ (NotesStore_IsValidId), но проверяем и в UI:
// длинные имена и символы пути не должны доходить до записи.
const NOTE_TITLE_MAX=120;

const NoteNameDialog: React.FC<Props>=({onClose,onConfirm}) => {
    const [name,setName]=useState('');
    const [error,setError]=useState<string|null>(null);

    const handleOk=() => {
        const trimmed=name.trim();
        if(!trimmed) {
            setError(t('lng_name_cannot_empty'));
            return;
        }
        if(trimmed.length>NOTE_TITLE_MAX) {
            setError(t('lng_name_too_long_maximum_characters',{max:NOTE_TITLE_MAX}));
            return;
        }
        if(/[\\/:*?"<>|]/.test(trimmed)||trimmed.includes('..')) {
            setError(t('lng_name_contain_characters'));
            return;
        }
        onConfirm(trimmed);
        onClose();
    };

    return (
        <Modal
            title={t('lng_new_note')}
            onClose={onClose}
            footer={
                <>
                    <button className="modal-btn" onClick={onClose}>{t('lng_cancel')}</button>
                    <button className="modal-btn primary" onClick={handleOk}>{t('lng_add')}</button>
                </>
            }
        >
            <div className="modal-field">
                <label className="modal-label" htmlFor="taskas-note-name">{t('lng_note_name')}</label>
                <input
                    id="taskas-note-name"
                    className="modal-input"
                    value={name}
                    maxLength={NOTE_TITLE_MAX}
                    autoComplete="off"
                    onChange={(e) => {setName(e.target.value); setError(null);}}
                    autoFocus
                    onKeyDown={(e) => {if(e.key==='Enter') handleOk();}}
                />
                {error&&<div className="modal-error" role="alert">{error}</div>}
            </div>
        </Modal>
    );
};

export default NoteNameDialog;
