// Theme.h — глобальные переменные темы + константы раскладки.
#pragma once
#define NOMINMAX
#include <windows.h>

// =============================================================
// Глобальные переменные темы (заполняются ThemeStore::Load)
// =============================================================
namespace Theme {
    extern COLORREF AccentNormalBg;
    extern COLORREF AccentNormalBorder;
    extern COLORREF AccentNormalText;
    extern COLORREF AccentHoverBg;
    extern COLORREF AccentHoverBorder;
    extern COLORREF AccentHoverText;
    extern COLORREF AccentPressedBg;
    extern COLORREF AccentPressedBorder;

    extern COLORREF Bg;
    extern COLORREF Panel;
    extern COLORREF RowNormal;
    extern COLORREF RowHover;
    extern COLORREF RowRed;
    extern COLORREF RowRedHover;
    extern COLORREF RowDone;
    extern COLORREF RowDoneText;
    extern COLORREF Text;
    extern COLORREF TextHover;
    extern COLORREF TextDoneHover;
    extern COLORREF Accent;
    extern COLORREF Border;
    extern COLORREF CheckBg;
    extern COLORREF CheckBorder;
    extern COLORREF DueRed;
    extern COLORREF DueRedHover;
    extern COLORREF ImportantText;
    extern COLORREF ImportantTextHover;
    extern COLORREF ImportantTextDone;

    extern COLORREF EditBg;
    extern COLORREF EditText;
    extern COLORREF SubText;
    extern COLORREF Selected;

    extern COLORREF BtnNormalBg;
    extern COLORREF BtnNormalBorder;
    extern COLORREF BtnHoverBg;
    extern COLORREF BtnHoverBorder;
    extern COLORREF BtnPressedBg;
    extern COLORREF BtnPressedBorder;
    extern COLORREF BtnDisabledBg;
    extern COLORREF BtnDisabledBorder;
    extern COLORREF BtnDisabledText;
    extern COLORREF BtnNormalText;
    extern COLORREF BtnHoverText;

    extern COLORREF PriorityInfo;
    extern COLORREF PriorityUrgent;
    extern COLORREF PriorityHigh;
    extern COLORREF PriorityMedium;
    extern COLORREF PriorityLow;
    extern COLORREF PriorityMark;

    extern COLORREF StatusErrorText;

    extern COLORREF TabInactiveText;
    extern COLORREF PriorityBtnBg;
    extern COLORREF PriorityBtnBgHover;
    extern COLORREF PriorityNoneMark;
    extern COLORREF DarkModeBg;
    extern COLORREF CnfButtonBg;
    extern COLORREF EditCaret;

    extern COLORREF TitleBarBg;
    extern COLORREF TitleBarText;
    extern COLORREF TitleBarIconBg;
    extern COLORREF TitleBarBtnHover;
    extern COLORREF TitleBarBtnPressed;
    extern COLORREF TitleBarCloseHover;
    extern COLORREF TitleBarClosePressed;
    extern COLORREF TitleBarBtnGlyph;
    extern COLORREF TitleBarCloseGlyph;

    extern COLORREF ProgressBg;
    extern COLORREF ProgressTrack;
    extern COLORREF ProgressFill;
    extern COLORREF ProgressFillError;
    extern COLORREF IdFieldBg;
    extern COLORREF IdFieldBorder;
    extern COLORREF IdFieldText;
    extern COLORREF QrBg;
    extern COLORREF QrFg;

    extern COLORREF HashtagBg;
    extern COLORREF HashtagBgHover;
    extern COLORREF HashtagBorder;

    extern COLORREF LabelBg;
    extern COLORREF LabelBorder;
    extern COLORREF LabelText;
    extern COLORREF LabelBgHover;

    extern COLORREF ScrollTrack;
    extern COLORREF ScrollThumb;
    extern COLORREF ScrollThumbHover;
}

// =============================================================
// Константы раскладки строки задачи
// =============================================================
extern const int ROW_HEIGHT;
extern const int PRIORITY_LEFT;
extern const int PRIORITY_WIDTH;
extern const int CHECKBOX_SIZE;
extern const int CHECKBOX_LEFT;
extern const int TEXT_LEFT;
extern const int DUE_RIGHT_PAD;

// =============================================================
// Манифест полей темы (ранее — ThemeFields.h).
// Из него генерируются ApplyActive (ThemeStore), ColorsJson (IpcHandlers),
// CSS-переменные (NativeNoteWindow) и THEME-сообщение для React.
//
// При добавлении поля темы достаточно:
//   1) добавить extern COLORREF в Theme.h;
//   2) добавить определение в Theme.cpp;
//   3) добавить одну строку в kThemeFields[] в Theme.cpp.
// =============================================================
struct ThemeField {
    const wchar_t* name;     // имя поля (theme.<name>.json -> "colors")
    COLORREF* field;         // указатель на глобальную переменную Theme::*
    const wchar_t* cssVar;   // имя CSS-переменной (--taskas-*), либо nullptr
};

extern const ThemeField kThemeFields[];
extern const size_t     kThemeFieldCount;