// ThemeStore.cpp — CSS-темы.
//
// Формат: themes/<name>.css
//   /* @name: Light */
//   :root { --taskas-bg: #F6F3ED; --taskas-text: #2B2A27; ... }
//
// Для native-части переменные --taskas-* сопоставляются с полями kThemeFields
// (Theme.cpp) и превращаются в COLORREF. Полный текст CSS сохраняется и
// вставляется в WebView как единственный источник стиля темы.
#define NOMINMAX
#include <windows.h>
#include <fstream>
#include <filesystem>
#include <sstream>
#include <algorithm>
#include <cwctype>
#include <cstdio>
#include "AppSettings.h"   // AppPaths, g_currentThemeSetting
#include "Theme.h"
#include "ThemeStore.h"
#include "UtfConv.h"

extern bool         AppSettings_Save();
extern std::wstring g_currentThemeSetting;

namespace fs = std::filesystem;

namespace ThemeStore {

    static std::vector<ThemeEntry>   g_themes;
    static std::vector<std::wstring> g_names;
    static std::wstring              g_currentTheme = L"Light";
    static ThemeEntry                g_active;
    static std::string               g_emptyCss;

    // =============================================================
    // Пути / чтение файлов
    // =============================================================
    static std::wstring ThemesDir() {
        return AppPaths::ThemesDir();
    }

    static bool ReadWholeFile(const std::wstring& path, std::string& out) {
        std::ifstream f(fs::path(path), std::ios::binary);
        if (!f) return false;
        std::ostringstream ss;
        ss << f.rdbuf();
        out = ss.str();
        return true;
    }

    static std::wstring Trim(std::wstring s) {
        size_t a = 0, b = s.size();
        while (a < b && iswspace(s[a])) ++a;
        while (b > a && iswspace(s[b - 1])) --b;
        return s.substr(a, b - a);
    }

    // =============================================================
    // Парсер цвета: #RGB / #RRGGBB / #RRGGBBAA / rgb() / rgba()
    // =============================================================
    static bool HexNibble(wchar_t c, int& out) {
        if (c >= L'0' && c <= L'9') { out = c - L'0'; return true; }
        if (c >= L'a' && c <= L'f') { out = 10 + c - L'a'; return true; }
        if (c >= L'A' && c <= L'F') { out = 10 + c - L'A'; return true; }
        return false;
    }

    bool ParseColorString(const std::wstring& in, COLORREF& out) {
        std::wstring s = Trim(in);
        if (s.empty()) return false;

        if (s[0] == L'#') {
            std::wstring h = s.substr(1);
            if (h.size() == 3) {
                int r, g, b;
                if (!HexNibble(h[0], r) || !HexNibble(h[1], g) || !HexNibble(h[2], b))
                    return false;
                out = RGB(r * 17, g * 17, b * 17);
                return true;
            }
            if (h.size() == 6 || h.size() == 8) {
                int v[6];
                for (int i = 0; i < 6; ++i) {
                    if (!HexNibble(h[(size_t)i], v[i])) return false;
                }
                out = RGB(v[0] * 16 + v[1], v[2] * 16 + v[3], v[4] * 16 + v[5]);
                return true;
            }
            return false;
        }

        if (s.rfind(L"rgb", 0) == 0) {
            size_t lp = s.find(L'(');
            size_t rp = s.find(L')', lp == std::wstring::npos ? 0 : lp);
            if (lp == std::wstring::npos || rp == std::wstring::npos) return false;
            std::wstring body = s.substr(lp + 1, rp - lp - 1);
            for (auto& ch : body) if (ch == L',' || ch == L'/') ch = L' ';
            std::wistringstream is(body);
            int r = 0, g = 0, b = 0;
            if (!(is >> r >> g >> b)) return false;
            auto clamp = [](int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); };
            out = RGB(clamp(r), clamp(g), clamp(b));
            return true;
        }

        return false;
    }

    std::wstring FormatColor(COLORREF c) {
        wchar_t buf[16];
        swprintf_s(buf, L"%02X%02X%02X",
            GetRValue(c), GetGValue(c), GetBValue(c));
        return buf;
    }

    // =============================================================
    // Парсер CSS
    // =============================================================
    static std::wstring ExtractThemeName(const std::wstring& css) {
        size_t p = css.find(L"@name");
        if (p == std::wstring::npos) return L"";
        p += 5;
        if (p < css.size() && css[p] == L':') ++p;
        while (p < css.size() && iswspace(css[p])) ++p;
        size_t e = p;
        while (e < css.size() && css[e] != L'\n' && css[e] != L'\r' &&
               css[e] != L'*' && css[e] != L';') {
            ++e;
        }
        return Trim(css.substr(p, e - p));
    }

    // Убирает /* ... */ (для разбора объявлений, но не для cssText).
    static std::wstring StripComments(const std::wstring& s) {
        std::wstring out;
        out.reserve(s.size());
        size_t i = 0;
        while (i < s.size()) {
            if (i + 1 < s.size() && s[i] == L'/' && s[i + 1] == L'*') {
                size_t e = s.find(L"*/", i + 2);
                if (e == std::wstring::npos) break;
                i = e + 2;
                continue;
            }
            out += s[i++];
        }
        return out;
    }

    static void ParseDeclarations(const std::wstring& css,
        std::map<std::wstring, std::wstring>& vars)
    {
        std::wstring s = StripComments(css);
        size_t p = 0;
        while ((p = s.find(L"--", p)) != std::wstring::npos) {
            size_t nameStart = p;
            p += 2;
            size_t nameEnd = p;
            while (nameEnd < s.size() &&
                   (iswalnum(s[nameEnd]) || s[nameEnd] == L'-' || s[nameEnd] == L'_'))
                ++nameEnd;
            if (nameEnd >= s.size() || s[nameEnd] != L':') {
                p = nameEnd;
                continue;
            }
            std::wstring name = s.substr(nameStart, nameEnd - nameStart);
            size_t valueStart = nameEnd + 1;
            size_t valueEnd = valueStart;
            while (valueEnd < s.size() && s[valueEnd] != L';' && s[valueEnd] != L'}')
                ++valueEnd;
            if (valueEnd >= s.size()) break;
            vars[name] = Trim(s.substr(valueStart, valueEnd - valueStart));
            p = valueEnd + 1;
        }
    }

    // Сопоставить CSS-переменные с полями kThemeFields.
    static bool BuildColorsFromCss(const std::wstring& css, ThemeEntry& t) {
        std::map<std::wstring, std::wstring> vars;
        ParseDeclarations(css, vars);
        for (size_t i = 0; i < kThemeFieldCount; ++i) {
            const ThemeField& f = kThemeFields[i];
            if (!f.cssVar) continue;
            auto it = vars.find(f.cssVar);
            if (it == vars.end()) continue;
            COLORREF c = 0;
            if (!ParseColorString(it->second, c)) {
                OutputDebugStringW((L"[ThemeStore] bad color for " + std::wstring(f.cssVar) + L"\n").c_str());
                continue;
            }
            t.colors[f.name] = c;
        }
        return true;
    }

    // Собрать :root{...} из прочитанных полей (fallback, если CSS пуст).
    static std::string CssFromColors(const ThemeEntry& t) {
        std::wstring s = L":root{";
        for (size_t i = 0; i < kThemeFieldCount; ++i) {
            const ThemeField& f = kThemeFields[i];
            if (!f.cssVar) continue;
            auto it = t.colors.find(f.name);
            if (it == t.colors.end()) continue;
            s += f.cssVar;
            s += L":#";
            s += FormatColor(it->second);
            s += L";";
        }
        s += L"}";
        return W2U8(s);
    }

    static bool ParseThemeFile(const fs::path& path, ThemeEntry& out,
        std::wstring& outError)
    {
        std::string utf8;
        if (!ReadWholeFile(path.wstring(), utf8)) {
            outError = L"failed to read " + path.wstring();
            return false;
        }
        std::wstring css = U82W(utf8);
        out.file = path.wstring();
        out.cssText = utf8;
        out.name = ExtractThemeName(css);
        if (out.name.empty()) out.name = path.stem().wstring();
        BuildColorsFromCss(css, out);
        return true;
    }

    static void ApplyActive() {
        // Сброс в 0 не делаем: если поле отсутствует в теме, оставляем значение
        // из предыдущей (в CSS-темах Light/Dark все native-поля присутствуют).
        for (size_t i = 0; i < kThemeFieldCount; ++i) {
            const ThemeField& f = kThemeFields[i];
            auto it = g_active.colors.find(f.name);
            if (it != g_active.colors.end()) *f.field = it->second;
        }
    }

    // =============================================================
    // Сканирование
    // =============================================================
    std::vector<std::wstring> ScanThemes(std::wstring& outError) {
        g_themes.clear();
        g_names.clear();
        outError.clear();

        std::error_code ec;
        fs::path dir(ThemesDir());
        if (!fs::exists(dir, ec)) {
            outError = L"themes folder not found: " + dir.wstring();
            return g_names;
        }

        for (const auto& e : fs::directory_iterator(dir, ec)) {
            if (ec) break;
            if (!e.is_regular_file(ec)) continue;
            fs::path p = e.path();
            std::wstring ext = p.extension().wstring();
            std::transform(ext.begin(), ext.end(), ext.begin(),
                [](wchar_t c) { return (wchar_t)towlower(c); });
            if (ext != L".css") continue;
            std::wstring stem = p.stem().wstring();
            if (!stem.empty() && stem[0] == L'_') continue;

            ThemeEntry t;
            std::wstring err;
            if (!ParseThemeFile(p, t, err)) {
                if (!outError.empty()) outError += L"; ";
                outError += err;
                continue;
            }
            g_themes.push_back(std::move(t));
        }

        for (const auto& t : g_themes) g_names.push_back(t.name);

        // Порядок: Light, Dark, затем остальные.
        auto rank = [](const std::wstring& n) {
            if (n == L"Light") return 0;
            if (n == L"Dark") return 1;
            return 2;
        };
        std::sort(g_themes.begin(), g_themes.end(),
            [&](const ThemeEntry& a, const ThemeEntry& b) {
                int ra = rank(a.name), rb = rank(b.name);
                if (ra != rb) return ra < rb;
                return a.name < b.name;
            });
        g_names.clear();
        for (const auto& t : g_themes) g_names.push_back(t.name);
        return g_names;
    }

    static const ThemeEntry* FindTheme(const std::wstring& name) {
        for (const auto& t : g_themes)
            if (t.name == name) return &t;
        return nullptr;
    }

    static bool ResolveActive(const std::wstring& want) {
        const ThemeEntry* t = FindTheme(want);
        if (!t && FindTheme(L"Light")) t = FindTheme(L"Light");
        if (!t && !g_themes.empty()) t = &g_themes.front();
        if (!t) return false;
        g_active = *t;
        if (g_active.cssText.empty()) g_active.cssText = CssFromColors(g_active);
        g_currentTheme = g_active.name;
        ApplyActive();
        return true;
    }

    bool Load(const std::wstring& preferredName, std::wstring& outError) {
        ScanThemes(outError);
        if (g_themes.empty()) {
            if (outError.empty()) outError = L"no *.css themes in themes folder";
            return false;
        }

        std::wstring name = preferredName;
        if (name.empty()) name = g_currentTheme;
        if (!FindTheme(name)) {
            if (FindTheme(L"Light")) name = L"Light";
            else if (!g_themes.empty()) name = g_themes.front().name;
        }
        if (!ResolveActive(name)) {
            outError = L"failed to apply theme";
            return false;
        }
        return true;
    }

    bool ReloadAndApply(const std::wstring& preferredName, std::wstring& outError) {
        return Load(preferredName, outError);
    }

    const std::vector<std::wstring>& ThemeNames() {
        return g_names;
    }

    const std::wstring& CurrentThemeName() {
        return g_currentTheme;
    }

    const std::string& CurrentCss() {
        return g_active.cssText.empty() ? g_emptyCss : g_active.cssText;
    }

    bool SetCurrentTheme(const std::wstring& name) {
        if (!FindTheme(name)) return false;
        if (!ResolveActive(name)) return false;
        g_currentThemeSetting = name;
        AppSettings_Save();
        return true;
    }

} // namespace ThemeStore
