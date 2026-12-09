// ThemeStore.h — загрузка/сканирование тем из themes/*.css.
//
// Тема — это CSS-файл. Цвета читаются из переменных --taskas-* и
// используются как native-цветами (COLORREF), так и WebView (CSS-текст
// вставляется в HTML). Только Light и Dark.
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <vector>
#include <map>

struct ThemeEntry {
    std::wstring name;                        // отображаемое имя из /* @name: ... */
    std::wstring file;                        // полный путь к .css
    std::map<std::wstring, COLORREF> colors;  // поля kThemeFields, прочитанные из CSS
    std::string  cssText;                     // исходный CSS темы (для WebView)
};

namespace ThemeStore {
    // Полная перезагрузка: сканирует themes/*.css, применяет preferredName
    // (или текущую, или Light).
    bool Load(const std::wstring& preferredName, std::wstring& outError);

    // Перечитывает themes/ и применяет preferredName.
    bool ReloadAndApply(const std::wstring& preferredName, std::wstring& outError);

    // Сканирует themes/*.css без применения. Возвращает список имён.
    std::vector<std::wstring> ScanThemes(std::wstring& outError);

    // Список имён (из последнего ScanThemes).
    const std::vector<std::wstring>& ThemeNames();

    // Имя текущей темы.
    const std::wstring& CurrentThemeName();

    // CSS текущей темы для вставки в WebView.
    const std::string& CurrentCss();

    // Переключить текущую тему (перечитывает файл, если он есть).
    bool SetCurrentTheme(const std::wstring& name);

    // Утилиты цвета.
    bool ParseColorString(const std::wstring& s, COLORREF& out);
    std::wstring FormatColor(COLORREF c);
}
