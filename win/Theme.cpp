// Theme.cpp — единый файл темы: таблица полей + определения глобальных
// переменных. Ранее было три файла (ThemeFields.cpp, ThemeGlobals.cpp и
// ThemeFields.h) — они всегда менялись вместе, поэтому объединены.
#define NOMINMAX
#include <windows.h>
#include "Theme.h"

// =============================================================
// Константы раскладки
// =============================================================
extern const int ROW_HEIGHT = 36;
extern const int PRIORITY_LEFT = 10;
extern const int PRIORITY_WIDTH = 28;
extern const int CHECKBOX_SIZE = 18;
extern const int CHECKBOX_LEFT = PRIORITY_LEFT + PRIORITY_WIDTH + 8;
extern const int TEXT_LEFT = CHECKBOX_LEFT + CHECKBOX_SIZE + 12;
extern const int DUE_RIGHT_PAD = 16;

// =============================================================
// Глобальные переменные темы (нулевые до Load)
// =============================================================
namespace Theme {
    COLORREF AccentNormalBg = 0;
    COLORREF AccentNormalBorder = 0;
    COLORREF AccentNormalText = 0;
    COLORREF AccentHoverBg = 0;
    COLORREF AccentHoverBorder = 0;
    COLORREF AccentHoverText = 0;
    COLORREF AccentPressedBg = 0;
    COLORREF AccentPressedBorder = 0;

    COLORREF Bg = 0;
    COLORREF Panel = 0;
    COLORREF RowNormal = 0;
    COLORREF RowHover = 0;
    COLORREF RowRed = 0;
    COLORREF RowRedHover = 0;
    COLORREF RowDone = 0;
    COLORREF RowDoneText = 0;
    COLORREF Text = 0;
    COLORREF TextHover = 0;
    COLORREF TextDoneHover = 0;
    COLORREF Accent = 0;
    COLORREF Border = 0;
    COLORREF CheckBg = 0;
    COLORREF CheckBorder = 0;
    COLORREF DueRed = 0;
    COLORREF DueRedHover = 0;
    COLORREF ImportantText = 0;
    COLORREF ImportantTextHover = 0;
    COLORREF ImportantTextDone = 0;

    COLORREF EditBg = 0;
    COLORREF EditText = 0;
    COLORREF SubText = 0;
    COLORREF Selected = 0;

    COLORREF BtnNormalBg = 0;
    COLORREF BtnNormalBorder = 0;
    COLORREF BtnHoverBg = 0;
    COLORREF BtnHoverBorder = 0;
    COLORREF BtnPressedBg = 0;
    COLORREF BtnPressedBorder = 0;
    COLORREF BtnDisabledBg = 0;
    COLORREF BtnDisabledBorder = 0;
    COLORREF BtnDisabledText = 0;
    COLORREF BtnNormalText = 0;
    COLORREF BtnHoverText = 0;

    COLORREF PriorityInfo = 0;
    COLORREF PriorityUrgent = 0;
    COLORREF PriorityHigh = 0;
    COLORREF PriorityMedium = 0;
    COLORREF PriorityLow = 0;
    COLORREF PriorityMark = 0;

    COLORREF StatusErrorText = 0;

    COLORREF TabInactiveText = 0;
    COLORREF PriorityBtnBg = 0;
    COLORREF PriorityBtnBgHover = 0;
    COLORREF PriorityNoneMark = 0;
    COLORREF DarkModeBg = 0;
    COLORREF CnfButtonBg = 0;
    COLORREF EditCaret = 0;

    COLORREF TitleBarBg = 0;
    COLORREF TitleBarText = 0;
    COLORREF TitleBarIconBg = 0;
    COLORREF TitleBarBtnHover = 0;
    COLORREF TitleBarBtnPressed = 0;
    COLORREF TitleBarCloseHover = 0;
    COLORREF TitleBarClosePressed = 0;
    COLORREF TitleBarBtnGlyph = 0;
    COLORREF TitleBarCloseGlyph = 0;

    COLORREF ProgressBg = 0;
    COLORREF ProgressTrack = 0;
    COLORREF ProgressFill = 0;
    COLORREF ProgressFillError = 0;
    COLORREF IdFieldBg = 0;
    COLORREF IdFieldBorder = 0;
    COLORREF IdFieldText = 0;
    COLORREF QrBg = 0;
    COLORREF QrFg = 0;

    COLORREF HashtagBg = 0;
    COLORREF HashtagBgHover = 0;
    COLORREF HashtagBorder = 0;

    COLORREF LabelBg = 0;
    COLORREF LabelBorder = 0;
    COLORREF LabelText = 0;
    COLORREF LabelBgHover = 0;

    COLORREF ScrollTrack = 0;
    COLORREF ScrollThumb = 0;
    COLORREF ScrollThumbHover = 0;
}

const ThemeField kThemeFields[] = {
    // ---- База ----
    { L"Bg",                  &Theme::Bg,                  L"--taskas-bg" },
    { L"Panel",               &Theme::Panel,               L"--taskas-panel" },
    { L"Border",              &Theme::Border,              L"--taskas-border" },
    { L"Text",                &Theme::Text,                L"--taskas-text" },
    { L"SubText",             &Theme::SubText,             L"--taskas-text-dim" },
    { L"Accent",              &Theme::Accent,              L"--taskas-accent" },
    { L"StatusErrorText",     &Theme::StatusErrorText,     L"--taskas-error" },

    // ---- Строки задач ----
    { L"RowNormal",           &Theme::RowNormal,           L"--taskas-row-normal" },
    { L"RowHover",            &Theme::RowHover,            L"--taskas-row-hover" },
    { L"RowRed",              &Theme::RowRed,              L"--taskas-row-red" },
    { L"RowRedHover",         &Theme::RowRedHover,         L"--taskas-row-red-hover" },
    { L"RowDone",             &Theme::RowDone,             L"--taskas-row-done" },
    { L"RowDoneText",         &Theme::RowDoneText,         L"--taskas-text-done" },
    { L"TextHover",           &Theme::TextHover,           L"--taskas-text-hover" },
    { L"TextDoneHover",       &Theme::TextDoneHover,       L"--taskas-text-done-hover" },

    // ---- Чекбоксы / важность ----
    { L"CheckBg",             &Theme::CheckBg,             L"--taskas-check-bg" },
    { L"CheckBorder",         &Theme::CheckBorder,         L"--taskas-check-border" },
    { L"DueRed",              &Theme::DueRed,              L"--taskas-due-red" },
    { L"DueRedHover",         &Theme::DueRedHover,         L"--taskas-due-red-hover" },
    { L"ImportantText",       &Theme::ImportantText,       L"--taskas-important-text" },
    { L"ImportantTextHover",  &Theme::ImportantTextHover,  L"--taskas-important-text-hover" },
    { L"ImportantTextDone",   &Theme::ImportantTextDone,   L"--taskas-important-text-done" },

    // ---- Поля ввода ----
    { L"EditBg",              &Theme::EditBg,              L"--taskas-edit-bg" },
    { L"EditText",            &Theme::EditText,            L"--taskas-edit-text" },
    { L"EditCaret",           &Theme::EditCaret,           L"--taskas-edit-caret" },
    { L"Selected",            &Theme::Selected,            L"--taskas-selected" },

    // ---- Обычные кнопки ----
    { L"BtnNormalBg",         &Theme::BtnNormalBg,         L"--taskas-btn-normal-bg" },
    { L"BtnNormalBorder",     &Theme::BtnNormalBorder,     L"--taskas-btn-normal-border" },
    { L"BtnNormalText",       &Theme::BtnNormalText,       L"--taskas-btn-normal-text" },
    { L"BtnHoverBg",          &Theme::BtnHoverBg,          L"--taskas-btn-hover-bg" },
    { L"BtnHoverBorder",      &Theme::BtnHoverBorder,      L"--taskas-btn-hover-border" },
    { L"BtnHoverText",        &Theme::BtnHoverText,        L"--taskas-btn-hover-text" },
    { L"BtnPressedBg",        &Theme::BtnPressedBg,        L"--taskas-btn-pressed-bg" },
    { L"BtnPressedBorder",    &Theme::BtnPressedBorder,    L"--taskas-btn-pressed-border" },
    { L"BtnDisabledBg",       &Theme::BtnDisabledBg,       L"--taskas-btn-disabled-bg" },
    { L"BtnDisabledBorder",   &Theme::BtnDisabledBorder,   L"--taskas-btn-disabled-border" },
    { L"BtnDisabledText",     &Theme::BtnDisabledText,     L"--taskas-btn-disabled-text" },

    // ---- Акцентные кнопки ----
    { L"AccentNormalBg",      &Theme::AccentNormalBg,      L"--taskas-accent-normal-bg" },
    { L"AccentNormalBorder",  &Theme::AccentNormalBorder,  L"--taskas-accent-normal-border" },
    { L"AccentNormalText",    &Theme::AccentNormalText,    L"--taskas-accent-normal-text" },
    { L"AccentHoverBg",       &Theme::AccentHoverBg,       L"--taskas-accent-hover-bg" },
    { L"AccentHoverBorder",   &Theme::AccentHoverBorder,   L"--taskas-accent-hover-border" },
    { L"AccentHoverText",     &Theme::AccentHoverText,     L"--taskas-accent-hover-text" },
    { L"AccentPressedBg",     &Theme::AccentPressedBg,     L"--taskas-accent-pressed-bg" },
    { L"AccentPressedBorder", &Theme::AccentPressedBorder, L"--taskas-accent-pressed-border" },

    // ---- Приоритеты ----
    { L"PriorityInfo",        &Theme::PriorityInfo,        L"--taskas-priority-info" },
    { L"PriorityUrgent",      &Theme::PriorityUrgent,      L"--taskas-priority-urgent" },
    { L"PriorityHigh",        &Theme::PriorityHigh,        L"--taskas-priority-high" },
    { L"PriorityMedium",      &Theme::PriorityMedium,      L"--taskas-priority-medium" },
    { L"PriorityLow",         &Theme::PriorityLow,         L"--taskas-priority-low" },
    { L"PriorityMark",        &Theme::PriorityMark,        L"--taskas-priority-mark" },
    { L"PriorityBtnBg",       &Theme::PriorityBtnBg,       L"--taskas-priority-btn-bg" },
    { L"PriorityBtnBgHover",  &Theme::PriorityBtnBgHover,  L"--taskas-priority-btn-bg-hover" },
    { L"PriorityNoneMark",    &Theme::PriorityNoneMark,    L"--taskas-priority-none-mark" },

    // ---- TitleBar ----
    { L"TitleBarBg",          &Theme::TitleBarBg,          L"--taskas-titlebar-bg" },
    { L"TitleBarText",        &Theme::TitleBarText,        L"--taskas-titlebar-text" },
    { L"TitleBarIconBg",      &Theme::TitleBarIconBg,      L"--taskas-titlebar-icon-bg" },
    { L"TitleBarBtnHover",    &Theme::TitleBarBtnHover,    L"--taskas-titlebar-btn-hover" },
    { L"TitleBarBtnPressed",  &Theme::TitleBarBtnPressed,  L"--taskas-titlebar-btn-pressed" },
    { L"TitleBarCloseHover",  &Theme::TitleBarCloseHover,  L"--taskas-titlebar-close-hover" },
    { L"TitleBarClosePressed",&Theme::TitleBarClosePressed,L"--taskas-titlebar-close-pressed" },
    { L"TitleBarBtnGlyph",    &Theme::TitleBarBtnGlyph,    L"--taskas-titlebar-btn-glyph" },
    { L"TitleBarCloseGlyph",  &Theme::TitleBarCloseGlyph,  L"--taskas-titlebar-close-glyph" },

    // ---- Прогресс / ID-поле / QR ----
    { L"ProgressBg",          &Theme::ProgressBg,          L"--taskas-progress-bg" },
    { L"ProgressTrack",       &Theme::ProgressTrack,       L"--taskas-progress-track" },
    { L"ProgressFill",        &Theme::ProgressFill,        L"--taskas-progress-fill" },
    { L"ProgressFillError",   &Theme::ProgressFillError,   L"--taskas-progress-fill-error" },
    { L"IdFieldBg",           &Theme::IdFieldBg,           L"--taskas-idfield-bg" },
    { L"IdFieldBorder",       &Theme::IdFieldBorder,       L"--taskas-idfield-border" },
    { L"IdFieldText",         &Theme::IdFieldText,         L"--taskas-idfield-text" },
    { L"QrBg",                &Theme::QrBg,                L"--taskas-qr-bg" },
    { L"QrFg",                &Theme::QrFg,                L"--taskas-qr-fg" },

    // ---- Хештеги / метки ----
    { L"HashtagBg",           &Theme::HashtagBg,           L"--taskas-hashtag-bg" },
    { L"HashtagBgHover",      &Theme::HashtagBgHover,      L"--taskas-hashtag-bg-hover" },
    { L"HashtagBorder",       &Theme::HashtagBorder,       L"--taskas-hashtag-border" },
    { L"LabelBg",             &Theme::LabelBg,             L"--taskas-label-bg" },
    { L"LabelBgHover",        &Theme::LabelBgHover,        L"--taskas-label-bg-hover" },
    { L"LabelBorder",         &Theme::LabelBorder,         L"--taskas-label-border" },
    { L"LabelText",           &Theme::LabelText,           L"--taskas-label-text" },

    // ---- Скроллбар ----
    { L"ScrollTrack",         &Theme::ScrollTrack,         L"--taskas-scroll-track" },
    { L"ScrollThumb",         &Theme::ScrollThumb,         L"--taskas-scroll-thumb" },
    { L"ScrollThumbHover",    &Theme::ScrollThumbHover,    L"--taskas-scroll-thumb-hover" },

    // ---- Прочее (не в CSS, но нужно для legacy/окон) ----
    { L"TabInactiveText",     &Theme::TabInactiveText,     nullptr },
    { L"DarkModeBg",          &Theme::DarkModeBg,          nullptr },
    { L"CnfButtonBg",         &Theme::CnfButtonBg,         nullptr },
};

const size_t kThemeFieldCount = sizeof(kThemeFields) / sizeof(kThemeFields[0]);


