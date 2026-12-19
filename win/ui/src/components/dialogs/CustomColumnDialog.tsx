import React,{useState} from 'react';
import Modal from './Modal';
import {CUSTOM_COLUMN_COLORS,DEFAULT_CUSTOM_COLUMN_COLOR} from '../../lib/taskDisplay';
import {t} from '../../i18n';
import './custom-column-dialog.css';

interface Props {
    onClose: () => void;
    onAdd: (column: {query: string; color: string}) => void;
}

const CustomColumnDialog: React.FC<Props>=({onClose,onAdd}) => {
    const [query,setQuery]=useState('');
    const [color,setColor]=useState(DEFAULT_CUSTOM_COLUMN_COLOR);
    const [error,setError]=useState<string|null>(null);

    const handleSubmit=() => {
        const value=query.trim();
        if(!value) {
            setError(t('lng_custom_column_query_empty'));
            return;
        }
        onAdd({query: value,color});
        onClose();
    };

    return (
        <Modal
            title={t('lng_custom_column_title')}
            className="custom-column-modal"
            onClose={onClose}
            footer={
                <>
                    <button type="button" className="modal-btn" onClick={onClose}>
                        {t('lng_cancel')}
                    </button>
                    <button type="button" className="modal-btn primary" onClick={handleSubmit}>
                        {t('lng_ok')}
                    </button>
                </>
            }
        >
            <div className="modal-field">
                <label className="modal-label" htmlFor="taskas-custom-column-query">
                    {t('lng_custom_column_query')}
                </label>
                <input
                    id="taskas-custom-column-query"
                    className="modal-input"
                    value={query}
                    onChange={(e) => { setQuery(e.target.value); setError(null); }}
                    placeholder={t('lng_custom_column_query_placeholder')}
                    maxLength={200}
                    autoComplete="off"
                    spellCheck={false}
                />
                <div className="modal-hint">{t('lng_custom_column_query_hint')}</div>
                {error&&<div className="modal-error" role="alert">{error}</div>}
            </div>

            <div className="modal-field">
                <div className="modal-label">{t('lng_custom_column_color')}</div>
                <div className="custom-column-colors" role="group" aria-label={t('lng_custom_column_color')}>
                    {CUSTOM_COLUMN_COLORS.map((swatch) => (
                        <button
                            key={swatch}
                            type="button"
                            className={`custom-column-color${color===swatch? ' active':''}`}
                            style={{backgroundColor: swatch}}
                            aria-label={swatch}
                            aria-pressed={color===swatch}
                            data-color={swatch}
                            onClick={() => setColor(swatch)}
                        />
                    ))}
                </div>
            </div>
        </Modal>
    );
};

export default CustomColumnDialog;
