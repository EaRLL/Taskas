// HttpFileName.h — имя файла из заголовков HTTP-ответа (header-only).
//
// Сервер Taskas (files_get.php, t15) отдаёт имя двумя способами:
//   Content-Disposition: attachment; filename="<ASCII-транслит>"; filename*=UTF-8''<pct-UTF8>
//   X-File-Name: <percent-encoded UTF-8>   (rawurlencode: '+' — это плюс, а не пробел)
//
// Приоритет разбора:
//   1) Content-Disposition, параметр filename*= (RFC 5987) — настоящее имя;
//   2) X-File-Name (percent-encoded UTF-8) — тоже настоящее имя;
//   3) Content-Disposition, filename="..." — обычно ASCII-транслит (запасной);
//   4) пусто — вызывающий подставляет fallback (например, 4-значный код файла).
//
// Percent-декодирование обязано:
//   * работать с многобайтным UTF-8 (байты складываются, затем U82W);
//   * НЕ превращать '+' в пробел (это не form-encoding).
//
// Header-only специально: парсер тестируется отдельным exe без сборки
// всего проекта (см. release-audit/files-server.md).
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>

#include "UtfConv.h"

namespace httpfile {

    inline std::wstring ToLowerAscii(const std::wstring& text) {
        std::wstring out = text;
        for (wchar_t& c : out) {
            if (c >= L'A' && c <= L'Z') c = (wchar_t)(c - L'A' + L'a');
        }
        return out;
    }

    inline std::wstring TrimQuotes(std::wstring value) {
        if (value.size() >= 2 && value.front() == L'"' && value.back() == L'"')
            return value.substr(1, value.size() - 2);
        return value;
    }

    // Процентное декодирование в UTF-16. '+' остаётся '+'.
    // Некорректные/неполные %XX остаются как есть. Если после декодирования
    // байты не являются валидным UTF-8 (MultiByteToWideChar подставляет
    // U+FFFD) — вернётся пустая строка: вызывающий попробует следующий
    // источник имени, а не сохранит мусор из «кракозябр».
    inline std::wstring PercentDecodeUtf8(const std::wstring& encoded) {
        const std::string bytes = W2U8(encoded);   // percent-encoded — всегда ASCII
        auto hexValue = [](char c) -> int {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return c - 'a' + 10;
            if (c >= 'A' && c <= 'F') return c - 'A' + 10;
            return -1;
            };
        std::string out;
        out.reserve(bytes.size());
        for (size_t i = 0; i < bytes.size(); ++i) {
            if (bytes[i] == '%' && i + 2 < bytes.size()) {
                const int hi = hexValue(bytes[i + 1]);
                const int lo = hexValue(bytes[i + 2]);
                if (hi >= 0 && lo >= 0) {
                    out.push_back((char)((hi << 4) | lo));
                    i += 2;
                    continue;
                }
            }
            out.push_back(bytes[i]);
        }
        std::wstring decoded = U82W(out);
        if (decoded.find(L'\uFFFD') != std::wstring::npos) return {};
        return decoded;
    }

    // Значение параметра из Content-Disposition: всё до ';', без кавычек.
    inline std::wstring DispositionParam(const std::wstring& disposition,
        size_t valueStart)
    {
        std::wstring value = disposition.substr(valueStart);
        const size_t semi = value.find(L';');
        if (semi != std::wstring::npos) value.resize(semi);
        value = TrimQuotes(value);
        while (!value.empty() && (value.back() == L' ' || value.back() == L'\t' ||
            value.back() == L'\r' || value.back() == L'\n')) {
            value.pop_back();
        }
        return value;
    }

    // Нормализация ETag: обрезает пробелы, снимает weak-префикс W/ и кавычки.
    // Сервер Taskas отдаёт в ETag sha256 файла (обычно "<sha256>").
    inline std::wstring NormalizeETag(const std::wstring& raw) {
        const size_t begin = raw.find_first_not_of(L" \t\r\n");
        if (begin == std::wstring::npos) return {};
        const size_t end = raw.find_last_not_of(L" \t\r\n");
        std::wstring value = raw.substr(begin, end - begin + 1);
        if (value.size() > 2 && (value[0] == L'W' || value[0] == L'w') &&
            value[1] == L'/') {
            value = value.substr(2);
        }
        if (value.size() >= 2 && value.front() == L'"' && value.back() == L'"')
            value = value.substr(1, value.size() - 2);
        return value;
    }

    // Имя файла из заголовков ответа (см. приоритет в шапке файла).
    // Пустой результат означает «сервер имя не прислал».
    inline std::wstring FileNameFromHeaders(const std::wstring& disposition,
        const std::wstring& xFileName)
    {
        const std::wstring lower = ToLowerAscii(disposition);

        // 1) filename*= (RFC 5987): charset'language'percent-encoded
        const size_t starPos = lower.find(L"filename*=");
        if (starPos != std::wstring::npos) {
            std::wstring value = DispositionParam(disposition, starPos + 10);
            const size_t q1 = value.find(L'\'');
            if (q1 != std::wstring::npos) {
                const size_t q2 = value.find(L'\'', q1 + 1);
                value = (q2 != std::wstring::npos)
                    ? value.substr(q2 + 1)
                    : value.substr(q1 + 1);
            }
            const std::wstring decoded = PercentDecodeUtf8(value);
            if (!decoded.empty()) return decoded;
        }

        // 2) X-File-Name (percent-encoded UTF-8). Может быть и «как есть».
        if (!xFileName.empty()) {
            const std::wstring raw = TrimQuotes(xFileName);
            if (!raw.empty()) {
                const std::wstring decoded = PercentDecodeUtf8(raw);
                if (!decoded.empty()) return decoded;
            }
        }

        // 3) filename="..." — обычно ASCII-транслит.
        const size_t plainPos = lower.find(L"filename=");
        if (plainPos != std::wstring::npos) {
            const std::wstring value = DispositionParam(disposition, plainPos + 9);
            if (!value.empty()) return value;
        }
        return {};
    }

    // Имя, пригодное для сохранения в Windows: только базовое имя, без
    // <>:"/\|?*  и управляющих символов, без хвостовых точек/пробелов.
    // Пустое/непригодное заменяется fallback'ом (например, 4-значным кодом).
    inline std::wstring SanitizeWindowsFileName(const std::wstring& raw,
        const std::wstring& fallback)
    {
        std::wstring name = raw;
        const size_t slash = name.find_last_of(L"\\/");
        if (slash != std::wstring::npos) name = name.substr(slash + 1);
        for (wchar_t& c : name) {
            switch (c) {
            case L'\\': case L'/': case L':': case L'*': case L'?':
            case L'"': case L'<': case L'>': case L'|':
                c = L'_';
                break;
            default:
                if (c < 0x20) c = L'_';   // CR/LF/TAB и прочие управляющие
                break;
            }
        }
        while (!name.empty() && (name.back() == L'.' || name.back() == L' '))
            name.pop_back();
        if (name.empty() || name == L"." || name == L"..") name = fallback;
        return name;
    }

} // namespace httpfile
