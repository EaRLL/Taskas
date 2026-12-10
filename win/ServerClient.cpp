// ServerClient.cpp — HTTP-клиент собственного сервера Taskas (taskas_server).
//
// Реализация на WinHTTP:
//   * одна общая сессия на процесс (ленивое создание, закрытие в Shutdown) —
//     WinHTTP переиспользует TCP/TLS-соединения внутри сессии (keep-alive);
//   * TLS включён для https, стандартная проверка сертификата;
//   * автоматическая распаковка gzip/deflate + Accept-Encoding;
//   * HTTP/2 — если ОС и SDK это умеют, иначе молча HTTP/1.1;
//   * таймауты: DNS 10 с, connect 10 с, send 30 с, receive 30 с.
#define NOMINMAX

#include "ServerClient.h"

#include "HttpFileName.h"
#include "Lang.h"

#include <windows.h>
#include <winhttp.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>

#include <nlohmann/json.hpp>

#pragma comment(lib, "winhttp.lib")

using json = nlohmann::json;

namespace taskas_server {
namespace {

// ============================================================
// UTF-8 <-> UTF-16 (свои конвертеры, без общих заголовков проекта)
// ============================================================

std::string W2U8(const std::wstring& w) {
    if (w.empty()) return {};
    const int len = WideCharToMultiByte(CP_UTF8, 0, w.c_str(),
        (int)w.size(), nullptr, 0, nullptr, nullptr);
    if (len <= 0) return {};
    std::string s((size_t)len, '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(),
        &s[0], len, nullptr, nullptr);
    return s;
}

std::wstring U82W(const std::string& s) {
    if (s.empty()) return {};
    const int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(),
        nullptr, 0);
    if (len <= 0) return {};
    std::wstring w((size_t)len, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), &w[0], len);
    return w;
}

// ============================================================
// base64 (для HTTP Basic auth)
// ============================================================

std::string Base64Encode(const std::string& data) {
    static const char kTable[] =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((data.size() + 2) / 3) * 4);

    size_t i = 0;
    while (i + 3 <= data.size()) {
        const uint32_t n = ((uint32_t)(unsigned char)data[i] << 16) |
            ((uint32_t)(unsigned char)data[i + 1] << 8) |
            (uint32_t)(unsigned char)data[i + 2];
        out.push_back(kTable[(n >> 18) & 0x3F]);
        out.push_back(kTable[(n >> 12) & 0x3F]);
        out.push_back(kTable[(n >> 6) & 0x3F]);
        out.push_back(kTable[n & 0x3F]);
        i += 3;
    }

    const size_t rest = data.size() - i;
    if (rest == 1) {
        const uint32_t n = (uint32_t)(unsigned char)data[i] << 16;
        out.push_back(kTable[(n >> 18) & 0x3F]);
        out.push_back(kTable[(n >> 12) & 0x3F]);
        out += "==";
    }
    else if (rest == 2) {
        const uint32_t n = ((uint32_t)(unsigned char)data[i] << 16) |
            ((uint32_t)(unsigned char)data[i + 1] << 8);
        out.push_back(kTable[(n >> 18) & 0x3F]);
        out.push_back(kTable[(n >> 12) & 0x3F]);
        out.push_back(kTable[(n >> 6) & 0x3F]);
        out.push_back('=');
    }
    return out;
}

// ============================================================
// Вспомогательные строковые функции (только ASCII)
// ============================================================

wchar_t AsciiLower(wchar_t c) {
    return (c >= L'A' && c <= L'Z') ? (wchar_t)(c - L'A' + L'a') : c;
}

wchar_t AsciiUpper(wchar_t c) {
    return (c >= L'a' && c <= L'z') ? (wchar_t)(c - L'a' + L'A') : c;
}

bool EqualsNoCase(const std::wstring& a, const std::wstring& b) {
    if (a.size() != b.size()) return false;
    for (size_t i = 0; i < a.size(); ++i) {
        if (AsciiLower(a[i]) != AsciiLower(b[i])) return false;
    }
    return true;
}

bool StartsWithNoCase(const std::wstring& s, const wchar_t* prefix) {
    for (size_t i = 0; prefix[i] != L'\0'; ++i) {
        if (i >= s.size()) return false;
        if (AsciiLower(s[i]) != AsciiLower(prefix[i])) return false;
    }
    return true;
}

std::wstring ToUpperAscii(std::wstring s) {
    for (wchar_t& c : s) c = AsciiUpper(c);
    return s;
}

// ============================================================
// Разбор URL: scheme://host[:port][/path][?query]
// ============================================================

struct ParsedUrl {
    bool https = true;
    std::wstring host;
    INTERNET_PORT port = 443;
    std::wstring path = L"/"; // путь + query, без фрагмента
};

bool ParseAbsoluteUrl(const std::wstring& url, ParsedUrl& out,
    std::wstring& outError)
{
    const size_t schemeEnd = url.find(L"://");
    if (schemeEnd == std::wstring::npos || schemeEnd == 0) {
        outError = Tr(L"lng_invalid_url_missing_http_https_scheme");
        return false;
    }

    std::wstring scheme = url.substr(0, schemeEnd);
    for (wchar_t& c : scheme) c = AsciiLower(c);

    bool https = false;
    if (scheme == L"https") {
        https = true;
    }
    else if (scheme == L"http") {
        https = false;
    }
    else {
        outError = Lang_Format(Tr(L"lng_unsupported_url_scheme_2"),
            {{L"scheme", scheme}});
        return false;
    }

    const size_t authorityStart = schemeEnd + 3;
    const size_t authorityEnd = url.find_first_of(L"/?#", authorityStart);
    std::wstring authority = url.substr(authorityStart,
        authorityEnd == std::wstring::npos
            ? std::wstring::npos
            : authorityEnd - authorityStart);
    if (authority.empty()) {
        outError = Tr(L"lng_invalid_url_no_host_specified");
        return false;
    }
    // Креденшелы в URL не поддерживаем: они должны быть в Config.login/password.
    if (authority.find(L'@') != std::wstring::npos) {
        outError = Tr(L"lng_url_contain_login_password_use_login_password_fields");
        return false;
    }

    std::wstring host;
    std::wstring portText;
    if (authority[0] == L'[') {
        // IPv6-литерал в скобках.
        const size_t closeBracket = authority.find(L']');
        if (closeBracket == std::wstring::npos) {
            outError = Tr(L"lng_invalid_url_unclosed_ipv6_address_bracket");
            return false;
        }
        host = authority.substr(1, closeBracket - 1);
        if (closeBracket + 1 < authority.size()) {
            if (authority[closeBracket + 1] != L':') {
                outError = Tr(L"lng_invalid_url_expected_port_ipv6_address");
                return false;
            }
            portText = authority.substr(closeBracket + 2);
        }
    }
    else {
        const size_t colon = authority.rfind(L':');
        if (colon != std::wstring::npos) {
            host = authority.substr(0, colon);
            portText = authority.substr(colon + 1);
        }
        else {
            host = authority;
        }
    }
    if (host.empty()) {
        outError = Tr(L"lng_invalid_url_empty_host");
        return false;
    }

    INTERNET_PORT port = https ? 443 : 80;
    if (!portText.empty()) {
        unsigned long p = 0;
        for (wchar_t c : portText) {
            if (c < L'0' || c > L'9') {
                outError = Tr(L"lng_invalid_port_url");
                return false;
            }
            p = p * 10 + (unsigned long)(c - L'0');
            if (p > 65535) {
                outError = Tr(L"lng_invalid_port_url");
                return false;
            }
        }
        port = (INTERNET_PORT)p;
    }

    std::wstring path = (authorityEnd == std::wstring::npos)
        ? L"/"
        : url.substr(authorityEnd);
    const size_t fragment = path.find(L'#');
    if (fragment != std::wstring::npos) path.resize(fragment);
    if (path.empty()) {
        path = L"/";
    }
    else if (path[0] != L'/') {
        path.insert(path.begin(), L'/'); // URL вида "host?query=1"
    }

    out.https = https;
    out.host = std::move(host);
    out.port = port;
    out.path = std::move(path);
    return true;
}

// Минимальное экранирование пути: не-ASCII, пробелы и управляющие символы
// превращаем в %XX (UTF-8). Уже готовые "%XX" не трогаем, чтобы не задвоить.
std::wstring PercentEncodePath(const std::wstring& path) {
    std::wstring out;
    out.reserve(path.size() + 16);
    for (size_t i = 0; i < path.size();) {
        const wchar_t c = path[i];
        if (c == L'%' || (c > 0x20 && c < 0x7F)) {
            out.push_back(c);
            ++i;
            continue;
        }
        int units = 1;
        if (c >= 0xD800 && c <= 0xDBFF && i + 1 < path.size()) units = 2;
        char utf8[8] = {};
        const int n = WideCharToMultiByte(CP_UTF8, 0, path.c_str() + i, units,
            utf8, (int)sizeof(utf8), nullptr, nullptr);
        if (n <= 0) {
            out.push_back(c);
            i += (size_t)units;
            continue;
        }
        for (int k = 0; k < n; ++k) {
            wchar_t hex[4] = {};
            swprintf_s(hex, L"%%%02X", (unsigned char)utf8[k]);
            out.append(hex);
        }
        i += (size_t)units;
    }
    return out;
}

// ============================================================
// Тексты ошибок (русские, для UI)
// ============================================================

std::wstring WinHttpErrorText(DWORD code) {
    switch (code) {
    case ERROR_WINHTTP_CANNOT_CONNECT:
        return Tr(L"lng_server_unavailable_failed_establish_connection");
    case ERROR_WINHTTP_TIMEOUT:
        return Tr(L"lng_server_respond_time_timeout");
    case ERROR_WINHTTP_NAME_NOT_RESOLVED:
        return Tr(L"lng_failed_resolve_server_dns_name");
    case ERROR_WINHTTP_SECURE_FAILURE:
        return Tr(L"lng_tls_error_server_certificate_failed_verification");
    case ERROR_WINHTTP_CONNECTION_ERROR:
        return Tr(L"lng_connection_server_interrupted");
    case ERROR_WINHTTP_INVALID_URL:
        return Tr(L"lng_invalid_request_url");
    case ERROR_WINHTTP_UNRECOGNIZED_SCHEME:
        return Tr(L"lng_unsupported_url_scheme");
    case ERROR_WINHTTP_INVALID_SERVER_RESPONSE:
        return Tr(L"lng_server_returned_invalid_http_response");
    case ERROR_WINHTTP_HEADER_NOT_FOUND:
        return Tr(L"lng_server_response_missing_expected_header");
    case ERROR_WINHTTP_RESEND_REQUEST:
        return Tr(L"lng_request_retried");
    case ERROR_WINHTTP_CLIENT_AUTH_CERT_NEEDED:
        return Tr(L"lng_server_requires_client_certificate");
    case ERROR_WINHTTP_OPERATION_CANCELLED:
        return Tr(L"lng_request_cancelled");
    default:
        break;
    }
    return Lang_Format(Tr(L"lng_winhttp_network_error_code"),
        {{L"code", std::to_wstring((unsigned long)code)}});
}

// Обрезает серверный текст до разумной длины и убирает переводы строк.
std::wstring TruncateForUi(const std::wstring& text, size_t maxLen) {
    std::wstring s;
    s.reserve(std::min(text.size(), maxLen) + 1);
    for (wchar_t c : text) {
        if (s.size() >= maxLen) {
            s += L"...";
            break;
        }
        if (c == L'\r' || c == L'\n' || c == L'\t') {
            s.push_back(L' ');
            continue;
        }
        s.push_back(c);
    }
    return s;
}

// Пытается вытащить осмысленный текст ошибки из JSON-тела (только для UI).
std::wstring ExtractServerError(const std::string& body) {
    size_t first = 0;
    while (first < body.size() &&
        (body[first] == ' ' || body[first] == '\t' ||
         body[first] == '\r' || body[first] == '\n')) {
        ++first;
    }
    if (first >= body.size() || (body[first] != '{' && body[first] != '[')) {
        return {};
    }

    try {
        const json j = json::parse(body);
        if (!j.is_object()) return {};

        for (const char* key : { "error", "message", "error_message" }) {
            const auto it = j.find(key);
            if (it != j.end() && it->is_string()) {
                return TruncateForUi(U82W(it->get<std::string>()), 300);
            }
        }
        const auto itError = j.find("error");
        if (itError != j.end() && itError->is_object()) {
            const auto itMessage = itError->find("message");
            if (itMessage != itError->end() && itMessage->is_string()) {
                return TruncateForUi(U82W(itMessage->get<std::string>()), 300);
            }
        }
    }
    catch (...) {
        // Не JSON — серверный текст не показываем (чтобы не тащить HTML в UI).
    }
    return {};
}

std::wstring StatusErrorText(int status, const std::string& body,
    const std::wstring& requestPath)
{
    std::wstring msg;
    switch (status) {
    case 301: case 302: case 303: case 307: case 308:
        msg = Lang_Format(
            Tr(L"lng_server_redirected_request_http_check_baseurl"),
            {{L"status", std::to_wstring(status)}});
        break;
    case 400:
        msg = Tr(L"lng_bad_request_400");
        break;
    case 401:
        msg = Tr(L"lng_invalid_login_password_401");
        break;
    case 403:
        msg = Tr(L"lng_access_denied_403");
        break;
    case 404:
        msg = Tr(L"lng_server_find_endpoint_404");
        break;
    case 405:
        msg = Tr(L"lng_method_supported_server_405");
        break;
    case 408:
        msg = Tr(L"lng_server_timed_out_waiting_request_408");
        break;
    case 413:
        msg = Tr(L"lng_request_body_too_large_413");
        break;
    case 429:
        msg = Tr(L"lng_too_many_requests_try_later_429");
        break;
    case 500:
        msg = Tr(L"lng_internal_server_error_500");
        break;
    case 502:
        msg = Tr(L"lng_bad_gateway_server_side_502");
        break;
    case 503:
        msg = Tr(L"lng_server_temporarily_unavailable_503");
        break;
    case 504:
        msg = Tr(L"lng_server_gateway_respond_time_504");
        break;
    default:
        if (status >= 500) {
            msg = Lang_Format(Tr(L"lng_server_error_http"),
                {{L"status", std::to_wstring(status)}});
        }
        else if (status >= 400) {
            msg = Lang_Format(Tr(L"lng_request_error_http"),
                {{L"status", std::to_wstring(status)}});
        }
        else {
            msg = Lang_Format(Tr(L"lng_unexpected_http_status"),
                {{L"status", std::to_wstring(status)}});
        }
        break;
    }

    // Для 404 путь полезен при отладке интеграции; креденшелов в нём нет.
    if (status == 404 && !requestPath.empty()) {
        msg += L": " + TruncateForUi(requestPath, 200);
    }
    // Текст сервера не примешиваем к 401, чтобы не путать пользователя.
    if (status != 401) {
        const std::wstring serverText = ExtractServerError(body);
        if (!serverText.empty()) msg += L"; " + serverText;
    }
    return msg;
}

void DebugLog(const std::wstring& text) {
    OutputDebugStringW(text.c_str());
}

std::wstring DebugUrl(const ParsedUrl& target) {
    std::wstring url = target.https ? L"https://" : L"http://";
    url += target.host;
    const bool defaultPort = (target.https && target.port == 443) ||
        (!target.https && target.port == 80);
    if (!defaultPort) {
        url += L":";
        url += std::to_wstring((unsigned)target.port);
    }
    url += target.path;
    return url;
}

// ============================================================
// Общая WinHTTP-сессия (ленивая инициализация, одна на процесс)
// ============================================================

struct WinHttpSession {
    HINTERNET handle = nullptr;

    explicit WinHttpSession(HINTERNET h) : handle(h) {}
    ~WinHttpSession() {
        if (handle) WinHttpCloseHandle(handle);
    }
    WinHttpSession(const WinHttpSession&) = delete;
    WinHttpSession& operator=(const WinHttpSession&) = delete;
};

std::mutex g_sessionMutex;
// shared_ptr: Shutdown может сбросить сессию, пока запрос ещё выполняется —
// дескриптор закроется только после завершения запроса.
std::shared_ptr<WinHttpSession> g_session;

std::shared_ptr<WinHttpSession> GetSession(std::wstring& outError) {
    std::lock_guard<std::mutex> lock(g_sessionMutex);
    if (g_session) return g_session;

    HINTERNET h = WinHttpOpen(L"Taskas/1.0 (Taskas Server; Windows)",
        WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
        WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, 0);
    if (!h) {
        outError = Lang_Format(Tr(L"lng_failed_initialize_winhttp"),
            {{L"error", WinHttpErrorText(GetLastError())}});
        return nullptr;
    }

    // DNS 10 с, connect 10 с, send 30 с, receive 30 с.
    WinHttpSetTimeouts(h, 10000, 10000, 30000, 30000);

    // Автоматическая распаковка gzip/deflate (Windows 8.1+; на старых ОС
    // вызов просто вернёт ошибку, которую мы игнорируем).
#ifdef WINHTTP_OPTION_DECOMPRESSION
    DWORD decompress = WINHTTP_DECOMPRESSION_FLAG_ALL;
    WinHttpSetOption(h, WINHTTP_OPTION_DECOMPRESSION, &decompress,
        (DWORD)sizeof(decompress));
#endif

    g_session = std::make_shared<WinHttpSession>(h);
    return g_session;
}

// ============================================================
// RAII-обёртка над HINTERNET (запрос/соединение)
// ============================================================

class WinHttpHandle {
public:
    WinHttpHandle() = default;
    explicit WinHttpHandle(HINTERNET h) : m_handle(h) {}
    ~WinHttpHandle() { Reset(); }

    WinHttpHandle(const WinHttpHandle&) = delete;
    WinHttpHandle& operator=(const WinHttpHandle&) = delete;

    WinHttpHandle(WinHttpHandle&& other) noexcept : m_handle(other.m_handle) {
        other.m_handle = nullptr;
    }
    WinHttpHandle& operator=(WinHttpHandle&& other) noexcept {
        if (this != &other) {
            Reset();
            m_handle = other.m_handle;
            other.m_handle = nullptr;
        }
        return *this;
    }

    HINTERNET get() const { return m_handle; }
    explicit operator bool() const { return m_handle != nullptr; }

    void Reset(HINTERNET h = nullptr) {
        if (m_handle) WinHttpCloseHandle(m_handle);
        m_handle = h;
    }

private:
    HINTERNET m_handle = nullptr;
};

// ============================================================
// Вспомогательные HTTP-операции
// ============================================================

bool AddRequestHeader(HINTERNET request, const std::wstring& header,
    std::wstring& outError)
{
    if (!WinHttpAddRequestHeaders(request, header.c_str(),
        (DWORD)header.size(),
        WINHTTP_ADDREQ_FLAG_ADD | WINHTTP_ADDREQ_FLAG_REPLACE)) {
        outError = Lang_Format(Tr(L"lng_failed_add_http_header"),
            {{L"error", WinHttpErrorText(GetLastError())}});
        return false;
    }
    return true;
}

// Читает всё тело ответа. При ошибке чтения возвращает false и код WinHTTP,
// уже прочитанная часть остаётся в outBody (не обрезаем молча до нуля).
bool ReadResponseBody(HINTERNET request, std::string& outBody,
    DWORD& outWinHttpError)
{
    outBody.clear();
    outWinHttpError = 0;
    // Ограничение размера ответа. Битый/огромный ответ (HTML от прокси,
    // ошибочно отданный файл) иначе уходит в std::string + nlohmann::json,
    // который ест в 5-10 раз больше памяти (риск OOM). Лимит с запасом
    // относительно post_max_size=40M на сервере.
    const size_t kMaxBody = 64u * 1024u * 1024u;
    for (;;) {
        DWORD available = 0;
        if (!WinHttpQueryDataAvailable(request, &available)) {
            outWinHttpError = GetLastError();
            return false;
        }
        if (available == 0) return true; // тело закончилось

        if (outBody.size() + available > kMaxBody) {
            OutputDebugStringW(L"[ServerClient] server response too large\n");
            outWinHttpError = ERROR_FILE_TOO_LARGE;
            return false;
        }

        const size_t oldSize = outBody.size();
        outBody.resize(oldSize + available);

        DWORD read = 0;
        if (!WinHttpReadData(request, &outBody[oldSize], available, &read)) {
            outWinHttpError = GetLastError();
            outBody.resize(oldSize);
            return false;
        }
        outBody.resize(oldSize + read);
        if (read == 0) return true;
    }
}

// ============================================================
// Заголовки ответа и имя файла (для потокового скачивания «Обмена»)
// ============================================================

// Значение произвольного заголовка ответа (WINHTTP_QUERY_CUSTOM).
bool QueryHeaderString(HINTERNET request, const wchar_t* headerName,
    std::wstring& out)
{
    out.clear();
    DWORD size = 0;
    WinHttpQueryHeaders(request, WINHTTP_QUERY_CUSTOM, headerName,
        nullptr, &size, WINHTTP_NO_HEADER_INDEX);
    if (GetLastError() != ERROR_INSUFFICIENT_BUFFER || size == 0) return false;
    std::wstring buf(size / sizeof(wchar_t) + 2, L'\0');
    size = (DWORD)(buf.size() * sizeof(wchar_t));
    if (!WinHttpQueryHeaders(request, WINHTTP_QUERY_CUSTOM, headerName,
        &buf[0], &size, WINHTTP_NO_HEADER_INDEX)) {
        return false;
    }
    buf.resize(wcslen(buf.c_str()));
    out = buf;
    return !out.empty();
}

// Числовое значение заголовка как 64-битное. WinHTTP_QUERY_FLAG_NUMBER отдаёт
// только DWORD, поэтому Content-Length больше 4 ГиБ терял старшие биты;
// читаем строку и разбираем в uint64_t.
bool QueryHeaderU64(HINTERNET request, const wchar_t* headerName,
    unsigned long long& out)
{
    out = 0;
    std::wstring text;
    if (!QueryHeaderString(request, headerName, text)) return false;
    const size_t b = text.find_first_not_of(L" \t\r\n");
    if (b == std::wstring::npos) return false;
    const size_t e = text.find_last_not_of(L" \t\r\n");
    const std::wstring value = text.substr(b, e - b + 1);
    if (value.empty()) return false;
    for (wchar_t c : value) {
        if (c < L'0' || c > L'9') return false;
    }
    try {
        out = std::stoull(value);
    }
    catch (...) {
        out = 0;
        return false;
    }
    return true;
}

// Имя файла из заголовков: разбор и приоритет — в HttpFileName.h
// (filename*= → X-File-Name → filename="..."; percent-decode UTF-8).
std::wstring FileNameFromHeaders(const std::wstring& disposition,
    const std::wstring& xFileName)
{
    return httpfile::FileNameFromHeaders(disposition, xFileName);
}

// Собирает полный адрес запроса: baseUrl + path (или абсолютный path).
// outAuthAllowed == false, если абсолютный URL ведёт на другой хост — тогда
// Authorization не отправляем.
bool ResolveTarget(const std::wstring& baseUrl, const std::wstring& requestPath,
    ParsedUrl& outTarget, bool& outAuthAllowed, std::wstring& outError)
{
    outAuthAllowed = true;

    if (StartsWithNoCase(requestPath, L"http://") ||
        StartsWithNoCase(requestPath, L"https://")) {
        if (!ParseAbsoluteUrl(requestPath, outTarget, outError)) return false;
        outTarget.path = PercentEncodePath(outTarget.path);

        ParsedUrl base;
        if (!ParseAbsoluteUrl(baseUrl, base, outError)) return false;
        outAuthAllowed = EqualsNoCase(base.host, outTarget.host) &&
            base.port == outTarget.port && base.https == outTarget.https;
        return true;
    }

    ParsedUrl base;
    if (!ParseAbsoluteUrl(baseUrl, base, outError)) return false;

    std::wstring basePath = base.path;
    if (basePath == L"/") basePath.clear();
    while (!basePath.empty() && basePath.back() == L'/') basePath.pop_back();

    std::wstring path = requestPath;
    if (path.empty()) path = L"/";
    if (path[0] != L'/') path.insert(path.begin(), L'/');

    std::wstring fullPath = basePath + path;
    const size_t fragment = fullPath.find(L'#');
    if (fragment != std::wstring::npos) fullPath.resize(fragment);

    outTarget.https = base.https;
    outTarget.host = base.host;
    outTarget.port = base.port;
    outTarget.path = PercentEncodePath(fullPath);
    return true;
}

// Поля JSON: строка или число -> wstring. Используется для user_id/login.
std::wstring JsonScalarToW(const json& value) {
    if (value.is_string()) return U82W(value.get<std::string>());
    if (value.is_number_unsigned()) {
        return std::to_wstring(value.get<unsigned long long>());
    }
    if (value.is_number_integer()) {
        return std::to_wstring(value.get<long long>());
    }
    return {};
}

std::wstring TakeJsonScalar(const json& object, const char* key) {
    if (!object.is_object()) return {};
    const auto it = object.find(key);
    if (it == object.end() || it->is_null()) return {};
    return JsonScalarToW(*it);
}

} // anonymous namespace

// ============================================================
// Публичный API
// ============================================================

std::string BuildBasicAuth(const std::wstring& login,
    const std::wstring& password)
{
    std::wstring pair = login;
    pair += L':';
    pair += password;
    return Base64Encode(W2U8(pair));
}

void Shutdown() {
    std::shared_ptr<WinHttpSession> session;
    {
        std::lock_guard<std::mutex> lock(g_sessionMutex);
        session = std::move(g_session);
        g_session.reset();
    }
    // session уничтожится здесь; если запрос ещё работает, дескриптор
    // закроется после его завершения.
}

bool Request(const Config& cfg, const std::wstring& method,
    const std::wstring& path, const std::string* body,
    const std::wstring& contentType, HttpResult& out,
    int receiveTimeoutMs)
{
    out = HttpResult{};

    if (cfg.baseUrl.empty()) {
        out.error = Tr(L"lng_server_address_baseurl_set");
        return false;
    }
    if (method.empty()) {
        out.error = Tr(L"lng_http_method_set");
        return false;
    }
    if (path.empty()) {
        out.error = Tr(L"lng_request_path_set");
        return false;
    }
    if (body && body->size() > 0xFFFFFFFFull) {
        out.error = Tr(L"lng_request_body_too_large");
        return false;
    }

    ParsedUrl target;
    bool authAllowed = true;
    if (!ResolveTarget(cfg.baseUrl, path, target, authAllowed, out.error)) {
        return false;
    }

    std::wstring sessionError;
    const std::shared_ptr<WinHttpSession> session = GetSession(sessionError);
    if (!session) {
        out.error = sessionError;
        return false;
    }

    // Долгие операции (синхронизация) могут отвечать дольше стандартных 30 с:
    // увеличиваем таймауты на общей сессии. Параллельные запросы это лишь
    // «подстрахует» — уменьшать таймауты мы никогда не будем.
    if (receiveTimeoutMs > 0) {
        WinHttpSetTimeouts(session->handle, 15000, 15000, 60000,
            receiveTimeoutMs);
    }

    const std::wstring httpMethod = ToUpperAscii(method);
    DebugLog(L"[taskas_server] " + httpMethod + L" " + DebugUrl(target) + L"\n");

    // 1. Соединение. WinHTTP переиспользует TCP/TLS-соединение из кеша общей
    //    сессии, поэтому keep-alive работает, хотя WinHttpConnect вызывается
    //    на каждый запрос.
    WinHttpHandle connection(
        WinHttpConnect(session->handle, target.host.c_str(), target.port, 0));
    if (!connection) {
        out.error = WinHttpErrorText(GetLastError());
        return false;
    }

    // 2. Запрос.
    const DWORD requestFlags = target.https ? WINHTTP_FLAG_SECURE : 0;
    WinHttpHandle request(WinHttpOpenRequest(connection.get(),
        httpMethod.c_str(), target.path.c_str(), nullptr,
        WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, requestFlags));
    if (!request) {
        out.error = Lang_Format(Tr(L"lng_failed_create_http_request"),
            {{L"error", WinHttpErrorText(GetLastError())}});
        return false;
    }

    // HTTP/2 — только если SDK/ОС это умеют; на старых системах тихо
    // остаёмся на HTTP/1.1 (ошибку вызова игнорируем).
#if defined(WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL) && defined(WINHTTP_PROTOCOL_FLAG_HTTP2)
    {
        DWORD protocol = WINHTTP_PROTOCOL_FLAG_HTTP2;
        WinHttpSetOption(request.get(), WINHTTP_OPTION_ENABLE_HTTP_PROTOCOL,
            &protocol, (DWORD)sizeof(protocol));
    }
#endif

    // Декомпрессия gzip/deflate: дублируем на уровне запроса на случай, если
    // сессия её не унаследовала (на старых ОС вызов вернёт ошибку — игнорируем).
#ifdef WINHTTP_OPTION_DECOMPRESSION
    {
        DWORD decompress = WINHTTP_DECOMPRESSION_FLAG_ALL;
        WinHttpSetOption(request.get(), WINHTTP_OPTION_DECOMPRESSION,
            &decompress, (DWORD)sizeof(decompress));
    }
#endif

    // 3. Заголовки. Каждый добавляем отдельно: REPLACE допускает только один
    //    заголовок в буфере, зато корректно заменяет автоматические заголовки
    //    WinHTTP (например, Accept-Encoding).
    if (authAllowed && (!cfg.login.empty() || !cfg.password.empty())) {
        const std::string basic = BuildBasicAuth(cfg.login, cfg.password);
        if (!AddRequestHeader(request.get(),
            L"Authorization: Basic " + U82W(basic), out.error)) {
            return false;
        }
    }
    if (!contentType.empty()) {
        if (!AddRequestHeader(request.get(), L"Content-Type: " + contentType,
            out.error)) {
            return false;
        }
    }
    if (!AddRequestHeader(request.get(), L"Accept: application/json",
        out.error)) {
        return false;
    }
    // Сервер за nginx: просим сжатие, WinHTTP сам разожмёт ответ.
    if (!AddRequestHeader(request.get(), L"Accept-Encoding: gzip, deflate",
        out.error)) {
        return false;
    }

    // 4. Отправка.
    const bool hasBody = body != nullptr && !body->empty();
    const DWORD bodySize = hasBody ? (DWORD)body->size() : 0;
    const BOOL sent = hasBody
        ? WinHttpSendRequest(request.get(), WINHTTP_NO_ADDITIONAL_HEADERS, 0,
            const_cast<char*>(body->data()), bodySize, bodySize, 0)
        : WinHttpSendRequest(request.get(), WINHTTP_NO_ADDITIONAL_HEADERS, 0,
            WINHTTP_NO_REQUEST_DATA, 0, 0, 0);
    if (!sent) {
        const DWORD code = GetLastError();
        out.timedOut = (code == ERROR_WINHTTP_TIMEOUT);
        out.error = WinHttpErrorText(code);
        DebugLog(L"[taskas_server] " + httpMethod + L" " + DebugUrl(target) +
            L" send failed: " + out.error + L"\n");
        return false;
    }

    if (!WinHttpReceiveResponse(request.get(), nullptr)) {
        const DWORD code = GetLastError();
        out.timedOut = (code == ERROR_WINHTTP_TIMEOUT);
        out.error = WinHttpErrorText(code);
        DebugLog(L"[taskas_server] " + httpMethod + L" " + DebugUrl(target) +
            L" receive failed: " + out.error + L"\n");
        return false;
    }

    // 5. HTTP-статус.
    DWORD status = 0;
    DWORD statusSize = (DWORD)sizeof(status);
    if (!WinHttpQueryHeaders(request.get(),
        WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
        WINHTTP_HEADER_NAME_BY_INDEX, &status, &statusSize,
        WINHTTP_NO_HEADER_INDEX)) {
        out.error = Lang_Format(Tr(L"lng_failed_get_http_response_status"),
            {{L"error", WinHttpErrorText(GetLastError())}});
        return false;
    }
    out.httpStatus = (int)status;

    // Метаданные файла: нужны HEAD-запросу до диалога сохранения.
    {
        std::wstring disposition, xFileName;
        QueryHeaderString(request.get(), L"Content-Disposition", disposition);
        QueryHeaderString(request.get(), L"X-File-Name", xFileName);
        out.fileName = FileNameFromHeaders(disposition, xFileName);
    }

    // 6. Тело ответа.
    const bool isHead = EqualsNoCase(httpMethod, L"HEAD");
    const bool noBodyExpected = isHead || status == 204 || status == 304;
    std::string responseBody;
    if (!noBodyExpected) {
        DWORD readError = 0;
        if (!ReadResponseBody(request.get(), responseBody, readError)) {
            out.body = std::move(responseBody);
            out.error = Lang_Format(Tr(L"lng_failed_read_response_body"),
                {{L"error", WinHttpErrorText(readError)}});
            DebugLog(L"[taskas_server] " + httpMethod + L" " + DebugUrl(target) +
                L" body read failed\n");
            return false;
        }

        // Проверка полноты по Content-Length. Если ответ сжат (nginx), длина в
        // заголовке — это размер сжатых данных, а WinHTTP уже разжал тело,
        // поэтому в таком случае проверку пропускаем. Длину читаем 64-битно.
        unsigned long long declaredLength = 0;
        const bool hasDeclaredLength =
            QueryHeaderU64(request.get(), L"Content-Length", declaredLength);

        wchar_t contentEncoding[64] = {};
        DWORD contentEncodingSize = (DWORD)sizeof(contentEncoding);
        const bool hasContentEncoding = WinHttpQueryHeaders(request.get(),
            WINHTTP_QUERY_CONTENT_ENCODING,
            WINHTTP_HEADER_NAME_BY_INDEX, contentEncoding,
            &contentEncodingSize, WINHTTP_NO_HEADER_INDEX) != FALSE;

        if (hasDeclaredLength && !hasContentEncoding && declaredLength > 0 &&
            (unsigned long long)responseBody.size() != declaredLength) {
            out.body = std::move(responseBody);
            out.error = Lang_Format(
                Tr(L"lng_server_response_received_incompletely_bytes"),
                {{L"done", std::to_wstring((unsigned long long)responseBody.size())},
                 {L"total", std::to_wstring(declaredLength)}});
            return false;
        }
    }
    out.body = std::move(responseBody);

    // 7. Успех/ошибка.
    if (status >= 200 && status < 300) {
        out.ok = true;
        out.error.clear();
        return true;
    }

    out.ok = false;
    out.error = StatusErrorText((int)status, out.body, target.path);
    DebugLog(L"[taskas_server] " + httpMethod + L" " + DebugUrl(target) +
        L" -> HTTP " + std::to_wstring(status) + L": " + out.error + L"\n");
    return false;
}

// ============================================================
// Потоковое скачивание бинарного файла (файловые эндпоинты «Обмена»)
// ============================================================
bool DownloadFileToPath(const Config& cfg, const std::wstring& path,
    const std::wstring& destPath,
    const std::function<bool(uint64_t done, uint64_t total)>& progress,
    const std::atomic<bool>* cancel,
    std::wstring& outFileName, std::wstring& outError,
    int* outHttpStatus, uint64_t* outBytes, std::string* outErrorBody,
    std::wstring* outETag)
{
    outFileName.clear();
    outError.clear();
    if (outHttpStatus) *outHttpStatus = 0;
    if (outBytes) *outBytes = 0;
    if (outErrorBody) outErrorBody->clear();
    if (outETag) outETag->clear();

    if (cfg.baseUrl.empty()) {
        outError = Tr(L"lng_server_address_baseurl_set");
        return false;
    }
    if (path.empty()) {
        outError = Tr(L"lng_request_path_set");
        return false;
    }

    ParsedUrl target;
    bool authAllowed = true;
    if (!ResolveTarget(cfg.baseUrl, path, target, authAllowed, outError))
        return false;

    std::wstring sessionError;
    const std::shared_ptr<WinHttpSession> session = GetSession(sessionError);
    if (!session) {
        outError = sessionError;
        return false;
    }

    WinHttpHandle connection(WinHttpConnect(session->handle,
        target.host.c_str(), target.port, 0));
    if (!connection) {
        outError = WinHttpErrorText(GetLastError());
        return false;
    }

    const DWORD requestFlags = target.https ? WINHTTP_FLAG_SECURE : 0;
    WinHttpHandle request(WinHttpOpenRequest(connection.get(), L"GET",
        target.path.c_str(), nullptr, WINHTTP_NO_REFERER,
        WINHTTP_DEFAULT_ACCEPT_TYPES, requestFlags));
    if (!request) {
        outError = Lang_Format(Tr(L"lng_failed_create_http_request"),
            {{L"error", WinHttpErrorText(GetLastError())}});
        return false;
    }

    DebugLog(L"[taskas_server] GET(files) " + DebugUrl(target) + L"\n");

    if (authAllowed && (!cfg.login.empty() || !cfg.password.empty())) {
        const std::string basic = BuildBasicAuth(cfg.login, cfg.password);
        if (!AddRequestHeader(request.get(),
            L"Authorization: Basic " + U82W(basic), outError)) {
            return false;
        }
    }
    // Accept-Encoding НЕ просим: иначе Content-Length относится к сжатому
    // потоку и прогресс/сверка размера врут. Файлы и так уже сжаты.
    if (!AddRequestHeader(request.get(), L"Accept: */*", outError)) return false;

    if (!WinHttpSendRequest(request.get(), WINHTTP_NO_ADDITIONAL_HEADERS, 0,
        WINHTTP_NO_REQUEST_DATA, 0, 0, 0)) {
        const DWORD code = GetLastError();
        outError = WinHttpErrorText(code);
        return false;
    }
    if (!WinHttpReceiveResponse(request.get(), nullptr)) {
        outError = WinHttpErrorText(GetLastError());
        return false;
    }

    DWORD status = 0, statusSize = (DWORD)sizeof(status);
    if (!WinHttpQueryHeaders(request.get(),
        WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
        WINHTTP_HEADER_NAME_BY_INDEX, &status, &statusSize,
        WINHTTP_NO_HEADER_INDEX)) {
        outError = Lang_Format(Tr(L"lng_failed_get_http_response_status"),
            {{L"error", WinHttpErrorText(GetLastError())}});
        return false;
    }
    if (outHttpStatus) *outHttpStatus = (int)status;

    // Имя файла из заголовков (files_get.php: filename*= → X-File-Name →
    // filename="..."; разбор и percent-decode — в HttpFileName.h).
    {
        std::wstring disposition, xFileName;
        QueryHeaderString(request.get(), L"Content-Disposition", disposition);
        QueryHeaderString(request.get(), L"X-File-Name", xFileName);
        outFileName = FileNameFromHeaders(disposition, xFileName);
    }

    // ETag: сервер Taskas отдаёт здесь sha256 файла (обычно в кавычках,
    // возможен weak-вариант W/"..."). Нужен вызывающему для сверки хеша.
    if (outETag) {
        std::wstring etag;
        if (QueryHeaderString(request.get(), L"ETag", etag)) {
            *outETag = httpfile::NormalizeETag(etag);
        }
    }

    if (status < 200 || status >= 300) {
        std::string errorBody;
        DWORD readError = 0;
        ReadResponseBody(request.get(), errorBody, readError);
        // Тело ошибки (JSON с error.code) отдаём вызывающему: по нему он
        // отличит "file_not_found" от "эндпоинта нет" (старый taskas_server).
        if (outErrorBody) *outErrorBody = errorBody;
        outError = StatusErrorText((int)status, errorBody, target.path);
        DebugLog(L"[taskas_server] GET(files) -> HTTP " +
            std::to_wstring(status) + L"\n");
        return false;
    }

    // Размер файла читаем 64-битно (Content-Length может быть > 4 ГиБ):
    // он нужен прогрессу и финальной сверке done == total.
    uint64_t total = 0;
    {
        unsigned long long declared = 0;
        if (QueryHeaderU64(request.get(), L"Content-Length", declared)) {
            total = (uint64_t)declared;
        }
    }

    const std::wstring destW = destPath;
    std::ofstream out(std::filesystem::path(destW),
        std::ios::binary | std::ios::trunc);
    if (!out) {
        outError = Tr(L"lng_failed_create_file_saving");
        return false;
    }

    uint64_t done = 0;
    std::vector<char> buf(256 * 1024);
    for (;;) {
        if (cancel && cancel->load()) {
            out.close();
            DeleteFileW(destW.c_str());
            outError = Tr(L"lng_cancelled_user");
            return false;
        }
        DWORD available = 0;
        if (!WinHttpQueryDataAvailable(request.get(), &available)) {
            out.close();
            DeleteFileW(destW.c_str());
            outError = Lang_Format(Tr(L"lng_failed_read_data"),
                {{L"error", WinHttpErrorText(GetLastError())}});
            return false;
        }
        if (available == 0) break;

        DWORD want = (DWORD)std::min<size_t>((size_t)available, buf.size());
        DWORD read = 0;
        if (!WinHttpReadData(request.get(), buf.data(), want, &read)) {
            out.close();
            DeleteFileW(destW.c_str());
            outError = Lang_Format(Tr(L"lng_failed_read_data"),
                {{L"error", WinHttpErrorText(GetLastError())}});
            return false;
        }
        if (read == 0) break;
        out.write(buf.data(), (std::streamsize)read);
        if (!out) {
            out.close();
            DeleteFileW(destW.c_str());
            outError = Tr(L"lng_error_writing_file_disk");
            return false;
        }
        done += read;
        if (progress && !progress(done, total)) {
            out.close();
            DeleteFileW(destW.c_str());
            outError = Tr(L"lng_cancelled_user");
            return false;
        }
    }
    out.close();

    // Обрыв потока: не выдаём усечённый файл за успешное скачивание.
    if (total > 0 && done != total) {
        DeleteFileW(destW.c_str());
        outError = Lang_Format(Tr(L"lng_file_received_incompletely_bytes"),
            {{L"done", std::to_wstring((unsigned long long)done)},
             {L"total", std::to_wstring((unsigned long long)total)}});
        return false;
    }
    if (outBytes) *outBytes = done;
    return true;
}

bool Ping(const Config& cfg, HttpResult& out) {
    out = HttpResult{};
    // ping.php — без авторизации.
    Config anonymousCfg = cfg;
    anonymousCfg.login.clear();
    anonymousCfg.password.clear();

    if (!Request(anonymousCfg, L"GET", L"/api/ping.php", nullptr, L"", out)) {
        if (out.error.empty()) out.error = Tr(L"lng_server_unavailable");
        return false;
    }

    // HTTP 2xx уже говорит о доступности. Если сервер явно прислал
    // "ok": false — считаем это ошибкой.
    if (!out.body.empty()) {
        try {
            const json response = json::parse(out.body);
            if (response.is_object()) {
                const auto it = response.find("ok");
                if (it != response.end() && it->is_boolean() &&
                    !it->get<bool>()) {
                    out.ok = false;
                    out.error = ExtractServerError(out.body);
                    if (out.error.empty()) {
                        out.error = Tr(L"lng_server_reported_error_ping");
                    }
                    return false;
                }
            }
        }
        catch (...) {
            // Не JSON — для проверки доступности это не критично.
        }
    }
    return true;
}

bool Login(const Config& cfg, std::wstring& outUserId,
    std::wstring& outLogin, std::wstring& outError, int* outHttpStatus)
{
    outUserId.clear();
    outLogin.clear();
    outError.clear();
    if (outHttpStatus) *outHttpStatus = 0;

    if (cfg.login.empty()) {
        outError = Tr(L"lng_login_set");
        return false;
    }
    if (cfg.password.empty()) {
        outError = Tr(L"lng_password_set");
        return false;
    }

    json requestBody;
    requestBody["login"] = W2U8(cfg.login);
    requestBody["password"] = W2U8(cfg.password);
    const std::string bodyText = requestBody.dump();

    HttpResult result;
    const bool requestOk = Request(cfg, L"POST", L"/api/login.php", &bodyText,
        L"application/json", result);
    if (outHttpStatus) *outHttpStatus = result.httpStatus;
    if (!requestOk) {
        outError = result.error.empty()
            ? Tr(L"lng_failed_log_server")
            : result.error;
        return false;
    }
    if (result.body.empty()) {
        outError = Tr(L"lng_server_returned_empty_response_api_login_php");
        return false;
    }

    json response;
    try {
        response = json::parse(result.body);
    }
    catch (...) {
        outError = Tr(L"lng_server_returned_invalid_json_api_login_php");
        return false;
    }
    if (!response.is_object()) {
        outError = Tr(L"lng_server_returned_unexpected_response_api_login_php");
        return false;
    }

    bool serverOk = true;
    const auto itOk = response.find("ok");
    if (itOk != response.end()) {
        if (itOk->is_boolean()) {
            serverOk = itOk->get<bool>();
        }
        else if (itOk->is_number_integer()) {
            serverOk = itOk->get<long long>() != 0;
        }
    }
    if (!serverOk) {
        outError = ExtractServerError(result.body);
        if (outError.empty()) outError = Tr(L"lng_invalid_login_password");
        return false;
    }

    const json* userObject = nullptr;
    const auto itUser = response.find("user");
    if (itUser != response.end() && itUser->is_object()) {
        userObject = &(*itUser);
    }

    outUserId = TakeJsonScalar(response, "user_id");
    if (outUserId.empty()) outUserId = TakeJsonScalar(response, "id");
    if (outUserId.empty() && userObject) {
        outUserId = TakeJsonScalar(*userObject, "user_id");
        if (outUserId.empty()) outUserId = TakeJsonScalar(*userObject, "id");
    }

    outLogin = TakeJsonScalar(response, "login");
    if (outLogin.empty() && userObject) {
        outLogin = TakeJsonScalar(*userObject, "login");
    }
    if (outLogin.empty()) outLogin = cfg.login;

    if (outUserId.empty()) {
        DebugLog(L"[taskas_server] login: server did not return user_id\n");
    }
    return true;
}

bool Sync(const Config& cfg, const std::string& requestJson,
    std::string& responseJson, std::wstring& outError)
{
    responseJson.clear();
    outError.clear();

    // Синхронизация обрабатывается дольше обычных запросов (транзакция в БД,
    // много элементов), поэтому даём ей 120 с и одну повторную попытку:
    // первый запрос может застать «холодный» PHP-FPM/MySQL.
    constexpr int kSyncTimeoutMs = 120000;
    const ULONGLONG started = GetTickCount64();

    HttpResult result;
    bool ok = Request(cfg, L"POST", L"/api/sync.php", &requestJson,
        L"application/json", result, kSyncTimeoutMs);
    if (!ok && result.timedOut) {
        DebugLog(L"[taskas_server] sync timeout, retry once\n");
        std::this_thread::sleep_for(std::chrono::milliseconds(1000));
        HttpResult retry;
        if (Request(cfg, L"POST", L"/api/sync.php", &requestJson,
            L"application/json", retry, kSyncTimeoutMs)) {
            result = std::move(retry);
            ok = true;
        }
        else if (!retry.timedOut) {
            result = std::move(retry);
        }
    }

    if (!ok) {
        if (result.timedOut) {
            outError = Lang_Format(
                Tr(L"lng_server_respond_time_120_s_timeout_check_api"),
                {{L"url", cfg.baseUrl}});
        }
        else {
            outError = result.error.empty()
                ? Tr(L"lng_server_sync_error")
                : result.error;
        }
        DebugLog(L"[taskas_server] sync failed after " +
            std::to_wstring((unsigned long long)(GetTickCount64() - started)) +
            L" ms: " + outError + L"\n");
        return false;
    }
    if (result.body.empty()) {
        outError = Tr(L"lng_server_returned_empty_response_api_sync_php");
        return false;
    }

    DebugLog(L"[taskas_server] sync ok in " +
        std::to_wstring((unsigned long long)(GetTickCount64() - started)) +
        L" ms, response " +
        std::to_wstring((unsigned long long)result.body.size()) + L" bytes\n");

    responseJson = std::move(result.body);
    return true;
}

} // namespace taskas_server
