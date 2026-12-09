// NoteNameDialog.tsx — диалог «Новая заметка» (порт NoteNameDlg из NotesPanel.cpp).
// На Этапе 7 только компонент; подключается на Этапе 8 (Заметки).
import React,{useState} from 'react';
import Modal from './Modal';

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
        const t=name.trim();
        if(!t) {
            setError('Имя не может быть пустым.');
            return;
        }
        if(t.length>NOTE_TITLE_MAX) {
            setError(`Имя слишком длинное (максимум ${NOTE_TITLE_MAX} символов).`);
            return;
        }
        if(/[\\/:*?"<>|]/.test(t)||t.includes('..')) {
            setError('Имя не должно содержать символы \\ / : * ? " < > | и «..».');
            return;
        }
        onConfirm(t);
        onClose();
    };

    return (
        <Modal
            title="Новая заметка"
            onClose={onClose}
            footer={
                <>
                    <button className="modal-btn" onClick={onClose}>Отмена</button>
                    <button className="modal-btn primary" onClick={handleOk}>Добавить</button>
                </>
            }
        >
            <div className="modal-field">
                <label className="modal-label" htmlFor="taskas-note-name">Имя заметки: </label>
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
