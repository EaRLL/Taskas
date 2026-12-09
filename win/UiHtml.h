// UiHtml.h — сборка «одностраничного» HTML для NavigateToString.
//
// Модуль общий для главного окна (UiHost) и окон заметок (NativeNoteWindow).
//
// Задача: прочитать собранный Vite-бандл (index.html + assets/*.css|*.js),
// вырезать ссылки на ./assets/... и встроить CSS/JS прямо в HTML, потому что
// страница открывается через NavigateToString (about:blank) и относительные
// пути там не резолвятся.
#pragma once
#include <string>

namespace UiHtml {

    struct Options {
        // Полный путь к собранному ui/index.html.
        std::wstring indexHtmlPath;

        // Дополнительный CSS, вставляемый ПЕРЕД CSS-бандлом.
        std::string extraCss;

        // CSS активной темы (themes/*.css). Вставляется ПОСЛЕ бандла,
        // чтобы :root темы переопределял базовые значения.
        std::string themeCss;

        // Скрипт, вставляемый в <body> ДО бандла (например, id заметки).
        std::string preBodyScript;

        // Если не пусто — заменяет <title>. Значение должно быть уже
        // экранировано для HTML и закодировано в UTF-8.
        std::string htmlTitleUtf8;

        // Максимальный размер результата в байтах (ограничение NavigateToString).
        // WebView2 имеет ЖЁСТКИЙ лимит на строку NavigateToString около 2 МБ,
        // поэтому выше поднимать нельзя: сборка пройдёт, а окно окажется пустым.
        // 1.9 МБ — это ~35 % запаса над фактическим бандлом (~1.4 МБ).
        size_t maxChars = 1'900'000;
    };

    // Собирает готовый HTML. При ошибке возвращает false и заполняет outError
    // (текст для лога и диагностической страницы).
    bool Build(const Options& opt, std::string& outHtml, std::wstring& outError);

    // Простая страница с сообщением об ошибке — чтобы вместо пустого окна
    // пользователь видел, что именно не загрузилось.
    std::wstring BuildDiagnosticPage(const std::wstring& message);

} // namespace UiHtml
