// UiHtml.cpp — см. UiHtml.h.
#define NOMINMAX
#include "UiHtml.h"
#include "Lang.h"

#include <windows.h>
#include <string>
#include <vector>
#include <algorithm>
#include <filesystem>
#include <fstream>
#include <sstream>

namespace {

    bool ReadWholeFileUtf8(const std::wstring& path, std::string& out,
        DWORD* outErr)
    {
        out.clear();
        HANDLE h = CreateFileW(path.c_str(), GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
            OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (h == INVALID_HANDLE_VALUE) {
            if (outErr) *outErr = GetLastError();
            return false;
        }
        LARGE_INTEGER li{};
        if (!GetFileSizeEx(h, &li) || li.QuadPart < 0 ||
            li.QuadPart > 64 * 1024 * 1024) {
            CloseHandle(h);
            if (outErr) *outErr = ERROR_FILE_TOO_LARGE;
            return false;
        }
        std::string buf;
        buf.resize((size_t)li.QuadPart);
        DWORD read = 0;
        if (li.QuadPart > 0) {
            if (!ReadFile(h, buf.data(), (DWORD)buf.size(), &read, nullptr) ||
                read != (DWORD)buf.size()) {
                DWORD e = GetLastError();
                CloseHandle(h);
                if (outErr) *outErr = e;
                return false;
            }
        }
        CloseHandle(h);
        out = std::move(buf);
        if (outErr) *outErr = 0;
        return true;
    }

    // Ищет в папке assets файл с расширением (предпочитая index.*).
    void FindAssets(const std::wstring& assetsDir, const std::wstring& ext,
        std::vector<std::wstring>& out)
    {
        out.clear();
        std::error_code ec;
        std::filesystem::path dir(assetsDir);
        if (!std::filesystem::exists(dir, ec)) return;

        std::wstring extLower = ext;
        if (!extLower.empty())
            CharLowerBuffW(&extLower[0], (DWORD)extLower.size());

        std::vector<std::filesystem::path> hits;
        for (const auto& e : std::filesystem::directory_iterator(dir, ec)) {
            if (ec) break;
            if (!e.is_regular_file(ec)) continue;
            std::wstring name = e.path().filename().wstring();
            if (name.find(L".map") != std::wstring::npos) continue;
            std::wstring ne = e.path().extension().wstring();
            if (!ne.empty()) CharLowerBuffW(&ne[0], (DWORD)ne.size());
            if (ne != extLower) continue;
            hits.push_back(e.path());
        }
        if (hits.empty()) return;

        std::wstring prefer = L"index" + extLower;
        for (const auto& p : hits) {
            std::wstring name = p.filename().wstring();
            std::wstring low = name;
            if (!low.empty()) CharLowerBuffW(&low[0], (DWORD)low.size());
            if (low == prefer) {
                out.push_back(p.wstring());
                break;
            }
        }
        std::sort(hits.begin(), hits.end());
        for (const auto& p : hits) {
            std::wstring other = p.wstring();
            if (std::find(out.begin(), out.end(), other) == out.end())
                out.push_back(other);
        }
    }

    std::string SafeInlineScript(std::string js) {
        size_t pos = 0;
        const std::string needle = "</script";
        const std::string repl = "<\\/script";
        while ((pos = js.find(needle, pos)) != std::string::npos) {
            js.replace(pos, needle.size(), repl);
            pos += repl.size();
        }
        return js;
    }

    bool ReplaceOnce(std::string& s, const std::string& from,
        const std::string& to)
    {
        size_t pos = s.find(from);
        if (pos == std::string::npos) return false;
        s.replace(pos, from.size(), to);
        return true;
    }

    // Вырезает из HTML теги <link> на ./assets/*.css и <script src="./assets/*.js">
    // (вместе с содержимым) — они будут встроены инлайном.
    std::string StripAssetTags(const std::string& html) {
        std::string out;
        out.reserve(html.size());
        size_t i = 0;
        while (i < html.size()) {
            size_t linkPos = html.find("<link", i);
            size_t scriptPos = html.find("<script", i);
            size_t next = std::min(
                linkPos == std::string::npos ? html.size() : linkPos,
                scriptPos == std::string::npos ? html.size() : scriptPos);
            if (next == html.size()) {
                out.append(html, i, html.size() - i);
                break;
            }
            out.append(html, i, next - i);
            if (next == linkPos) {
                size_t gt = html.find('>', next);
                if (gt == std::string::npos) {
                    out.append(html, next, html.size() - next);
                    break;
                }
                std::string tag = html.substr(next, gt - next + 1);
                bool isCss = tag.find("./assets/") != std::string::npos &&
                    tag.find(".css") != std::string::npos;
                if (!isCss) out += tag;
                i = gt + 1;
            }
            else {
                size_t gt = html.find('>', next);
                if (gt == std::string::npos) {
                    out.append(html, next, html.size() - next);
                    break;
                }
                std::string openTag = html.substr(next, gt - next + 1);
                bool isJs = openTag.find("./assets/") != std::string::npos &&
                    openTag.find(".js") != std::string::npos;
                if (isJs) {
                    size_t closePos = html.find("</script>", gt);
                    if (closePos == std::string::npos) { i = gt + 1; continue; }
                    i = closePos + 9;
                }
                else {
                    // Обычный (не asset) скрипт: копируем вместе с телом.
                    size_t closePos = html.find("</script>", gt);
                    if (closePos == std::string::npos) {
                        out.append(html, next, html.size() - next);
                        break;
                    }
                    out.append(html, next, (closePos + 9) - next);
                    i = closePos + 9;
                }
            }
        }
        return out;
    }

} // namespace

bool UiHtml::Build(const Options& opt, std::string& outHtml,
    std::wstring& outError)
{
    outHtml.clear();
    outError.clear();

    if (opt.indexHtmlPath.empty()) {
        outError = Tr(L"lng_path_ui_index_html_set");
        return false;
    }

    std::wstring dir = opt.indexHtmlPath;
    size_t slash = dir.find_last_of(L"\\/");
    if (slash != std::wstring::npos) dir = dir.substr(0, slash + 1);
    else dir.clear();
    const std::wstring assetsDir = dir + L"assets\\";

    std::string html;
    DWORD err = 0;
    if (!ReadWholeFileUtf8(opt.indexHtmlPath, html, &err)) {
        outError = Lang_Format(
            Tr(L"lng_failed_read_win32_error"),
            {{L"path", opt.indexHtmlPath}, {L"code", std::to_wstring(err)}});
        return false;
    }

    std::vector<std::wstring> cssFiles, jsFiles;
    FindAssets(assetsDir, L".css", cssFiles);
    if (cssFiles.empty()) {
        outError = Lang_Format(Tr(L"lng_no_css_files_folder"),
            {{L"path", assetsDir}});
        return false;
    }
    FindAssets(assetsDir, L".js", jsFiles);
    if (jsFiles.empty()) {
        outError = Lang_Format(Tr(L"lng_no_js_files_folder"),
            {{L"path", assetsDir}});
        return false;
    }

    std::string css, js;
    for (const auto& p : cssFiles) {
        std::string part;
        if (ReadWholeFileUtf8(p, part, &err)) css += part;
    }
    for (const auto& p : jsFiles) {
        std::string part;
        if (ReadWholeFileUtf8(p, part, &err)) js += "\n;\n" + part;
    }
    if (css.empty() || js.empty()) {
        outError = Lang_Format(Tr(L"lng_failed_read_assets_win32_error"),
            {{L"code", std::to_wstring(err)}});
        return false;
    }

    // 1. Вырезаем теги, которые тянут ./assets/... — встроим их ниже.
    html = StripAssetTags(html);

    // 2. Вставляем CSS в конец <head>: extraCss (если есть) → бандл → CSS темы,
    //    чтобы переменные темы гарантированно переопределяли базовые значения.
    std::string cssBlock;
    if (!opt.extraCss.empty())
        cssBlock += "<style>\n" + opt.extraCss + "\n</style>\n";
    cssBlock += "<style>\n" + css + "\n</style>\n";
    if (!opt.themeCss.empty())
        cssBlock += "<style id=\"taskas-theme\">\n" + opt.themeCss + "\n</style>\n";
    if (html.find("</head>") != std::string::npos) {
        ReplaceOnce(html, "</head>", cssBlock + "</head>");
    }
    else {
        ReplaceOnce(html, "<body", "<head>" + cssBlock + "</head>\n<body");
    }

    // 3. Заменяем <title>, если задан (значение уже экранировано и в UTF-8).
    if (!opt.htmlTitleUtf8.empty()) {
        std::string titleTag = "<title>" + opt.htmlTitleUtf8 + "</title>";
        size_t titleStart = html.find("<title>");
        size_t titleEnd = html.find("</title>");
        if (titleStart != std::string::npos && titleEnd != std::string::npos &&
            titleEnd > titleStart) {
            html.replace(titleStart, titleEnd - titleStart + 8, titleTag);
        }
    }

    // 4. Вставляем preBodyScript и сам бандл перед </body>.
    std::string scripts;
    if (!opt.preBodyScript.empty())
        scripts += "<script>" + opt.preBodyScript + "</script>\n";
    scripts += "<script>\n" + SafeInlineScript(js) + "\n</script>\n";

    if (html.find("</body>") == std::string::npos) {
        outError = Tr(L"lng_no_body_index_html");
        return false;
    }
    ReplaceOnce(html, "</body>", scripts + "</body>");

    if (html.size() > opt.maxChars) {
        // Внятная диагностика — какой размер, какой лимит и что делать.
        outError = Lang_Format(
            Tr(L"lng_assembled_html_exceeds_allowed_navigatetostring_size_b_limit"),
            {{L"actual", std::to_wstring(html.size())},
             {L"limit", std::to_wstring(opt.maxChars)}});
        return false;
    }

    outHtml = std::move(html);
    return true;
}

std::wstring UiHtml::BuildDiagnosticPage(const std::wstring& message) {
    auto esc = [](const std::wstring& s) {
        std::wstring out;
        for (wchar_t c : s) {
            switch (c) {
            case L'&': out += L"&amp;"; break;
            case L'<': out += L"&lt;"; break;
            case L'>': out += L"&gt;"; break;
            default: out += c; break;
            }
        }
        return out;
        };
    return L"<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
        L"<style>html,body{height:100%;margin:0;background:#1e1e1e;"
        L"color:#e6e6e6;font-family:'Segoe UI',sans-serif;font-size:14px;}"
        L".wrap{height:100%;display:flex;align-items:center;justify-content:center;"
        L"padding:24px;box-sizing:border-box;}"
        L".box{max-width:900px;white-space:pre-wrap;word-break:break-word;"
        L"background:#2d2d30;border:1px solid #3f3f46;border-radius:8px;padding:16px;}"
        L".t{color:#e05050;font-weight:600;margin-bottom:8px;}</style></head><body>"
        L"<div class=\"wrap\"><div class=\"box\">"
        L"<div class=\"t\">" + Tr(L"lng_taskas_ui_failed_load") + L"</div>" +
        esc(message) +
        L"</div></div></body></html>";
}