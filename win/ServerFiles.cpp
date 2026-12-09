// ServerFiles.cpp — файлы «Обмена» через собственный сервер Taskas.
//
// Схема загрузки (по контракту taskas_server/api):
//   1) streaming SHA-256 + MD5 файла (CNG, без чтения файла целиком в память);
//   2) files_prepare.php — если сервер уже имеет такой файл (dedup), готово;
//   3) files_chunk.php — файл отправляется чанками строго последовательно
//      (offset == уже принятый размер), с прогрессом и отменой;
//   4) files_commit.php — сервер проверяет sha256/size и фиксирует файл.
//
// Схема скачивания:
//   1) HEAD — узнаём имя файла из Content-Disposition/X-File-Name;
//   2) пользователь выбирает путь (диалог на UI-потоке). Отмена диалога
//      завершает операцию без GET;
//   3) только после выбора пути — поток в временный .part (не в память),
//      с прогрессом/отменой, проверка SHA-256, перенос в выбранный путь
//      и сверка размера.

#define NOMINMAX
#include "ServerFiles.h"

#include "AppSettings.h"
#include "HttpFileName.h"
#include "ServerClient.h"
#include "UtfConv.h"

#include <windows.h>
#include <bcrypt.h>

#include <algorithm>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#pragma comment(lib, "bcrypt.lib")

using json = nlohmann::json;

namespace ServerFiles {
namespace {

std::string HexLower(const BYTE* data, size_t len) {
    static const char* kDigits = "0123456789abcdef";
    std::string out;
    out.resize(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out[i * 2] = kDigits[data[i] >> 4];
        out[i * 2 + 1] = kDigits[data[i] & 0x0F];
    }
    return out;
}

// Простой percent-encoding для query-параметров (id/upload_id — обычно hex,
// но полагаться на это нельзя).
std::wstring UrlEncodeComponent(const std::wstring& text) {
    const std::string u8 = W2U8(text);
    static const char* kDigits = "0123456789ABCDEF";
    std::string out;
    out.reserve(u8.size());
    for (unsigned char c : u8) {
        const bool unreserved =
            (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
            (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~';
        if (unreserved) {
            out.push_back((char)c);
        }
        else {
            out.push_back('%');
            out.push_back(kDigits[c >> 4]);
            out.push_back(kDigits[c & 0x0F]);
        }
    }
    return U82W(out);
}

// =============================================================
// Хеши (CNG/BCrypt): SHA-256 для контракта сервера, MD5 — для UI.
// =============================================================
class Hasher {
public:
    explicit Hasher(LPCWSTR algId) {
        if (BCryptOpenAlgorithmProvider(&m_alg, algId, nullptr, 0) < 0) {
            m_alg = nullptr;
            return;
        }
        DWORD objSize = 0, cb = 0;
        if (BCryptGetProperty(m_alg, BCRYPT_OBJECT_LENGTH,
            (PUCHAR)&objSize, sizeof(objSize), &cb, 0) < 0 || objSize == 0) {
            return;
        }
        // Длина дайджеста зависит от алгоритма (SHA-256 — 32 Б, MD5 — 16 Б).
        DWORD digestLen = 0;
        if (BCryptGetProperty(m_alg, BCRYPT_HASH_LENGTH,
            (PUCHAR)&digestLen, sizeof(digestLen), &cb, 0) < 0 ||
            digestLen == 0 || digestLen > sizeof(m_digest)) {
            return;
        }
        m_digestLen = digestLen;
        m_obj.resize(objSize);
        if (BCryptCreateHash(m_alg, &m_hash, m_obj.data(), objSize,
            nullptr, 0, 0) < 0) {
            m_hash = nullptr;
        }
    }
    ~Hasher() {
        if (m_hash) BCryptDestroyHash(m_hash);
        if (m_alg) BCryptCloseAlgorithmProvider(m_alg, 0);
    }
    Hasher(const Hasher&) = delete;
    Hasher& operator=(const Hasher&) = delete;

    bool Ready() const { return m_hash != nullptr; }

    bool Add(const void* data, size_t len) {
        if (!m_hash) return false;
        if (len == 0) return true;
        return BCryptHashData(m_hash, (PUCHAR)data, (ULONG)len, 0) >= 0;
    }

    bool FinishHex(std::string& outHex) {
        if (!m_hash) return false;
        // BCryptFinishHash требует буфер РОВНО длины дайджеста этого
        // алгоритма (SHA-256 — 32 Б, MD5 — 16 Б), иначе STATUS_INVALID_PARAMETER.
        if (BCryptFinishHash(m_hash, m_digest, m_digestLen, 0) < 0)
            return false;
        outHex = HexLower(m_digest, m_digestLen);
        return true;
    }

private:
    BCRYPT_ALG_HANDLE  m_alg = nullptr;
    BCRYPT_HASH_HANDLE m_hash = nullptr;
    std::vector<BYTE>  m_obj;
    DWORD              m_digestLen = 0;
    BYTE               m_digest[64] = {};
};

// MD5 строки (для совместимости контракта UI: «md5» = хеш имени).
std::wstring Md5OfString(const std::wstring& text) {
    Hasher h(BCRYPT_MD5_ALGORITHM);
    std::string hex;
    if (!h.Ready()) return L"";
    const std::string u8 = W2U8(text);
    if (!h.Add(u8.data(), u8.size()) || !h.FinishHex(hex)) return L"";
    return U82W(hex);
}

// Один проход по файлу: SHA-256 (сервер) + MD5 (UI).
bool HashFileStreaming(const std::wstring& path, std::string& outSha256,
    std::wstring& outMd5, std::wstring& outError)
{
    outSha256.clear();
    outMd5.clear();
    outError.clear();

    HANDLE h = CreateFileW(path.c_str(), GENERIC_READ,
        FILE_SHARE_READ, nullptr, OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL | FILE_FLAG_SEQUENTIAL_SCAN, nullptr);
    if (h == INVALID_HANDLE_VALUE) {
        outError = L"Не удалось открыть файл: " + path;
        return false;
    }

    Hasher sha(BCRYPT_SHA256_ALGORITHM);
    Hasher md5(BCRYPT_MD5_ALGORITHM);
    if (!sha.Ready() || !md5.Ready()) {
        CloseHandle(h);
        outError = L"Не удалось инициализировать SHA-256/MD5 (CNG)";
        return false;
    }

    std::vector<BYTE> buf(1024 * 1024);
    for (;;) {
        DWORD read = 0;
        if (!ReadFile(h, buf.data(), (DWORD)buf.size(), &read, nullptr)) {
            CloseHandle(h);
            outError = L"Ошибка чтения файла: " + path;
            return false;
        }
        if (read == 0) break;
        if (!sha.Add(buf.data(), read) || !md5.Add(buf.data(), read)) {
            CloseHandle(h);
            outError = L"Ошибка вычисления хеша файла";
            return false;
        }
    }
    CloseHandle(h);

    std::string md5hex;
    if (!sha.FinishHex(outSha256) || !md5.FinishHex(md5hex)) {
        outError = L"Ошибка вычисления хеша файла";
        return false;
    }
    if (outSha256.size() != 64) {
        outError = L"Некорректная длина SHA-256";
        return false;
    }
    outMd5 = U82W(md5hex);
    return true;
}

// =============================================================
// Разбор ответов сервера и тексты ошибок
// =============================================================
bool JsonBool(const json& j, const char* key) {
    const auto it = j.find(key);
    return it != j.end() && it->is_boolean() && it->get<bool>();
}

std::wstring JsonString(const json& j, const char* key) {
    const auto it = j.find(key);
    if (it == j.end() || !it->is_string()) return L"";
    return U82W(it->get<std::string>());
}

int JsonInt(const json& j, const char* key, int fallback) {
    const auto it = j.find(key);
    if (it == j.end()) return fallback;
    if (it->is_number_integer()) return it->get<int>();
    if (it->is_number_unsigned()) return (int)it->get<unsigned long long>();
    return fallback;
}

unsigned long long JsonU64(const json& j, const char* key,
    unsigned long long fallback)
{
    const auto it = j.find(key);
    if (it == j.end()) return fallback;
    if (it->is_number_unsigned()) return it->get<unsigned long long>();
    if (it->is_number_integer()) {
        const long long v = it->get<long long>();
        return v < 0 ? fallback : (unsigned long long)v;
    }
    return fallback;
}

// Разбор тела ошибки сервера в (code, message).
// Сервер Taskas отдаёт {"error":{"code":"file_not_found","message":"..."}}, но
// старые/другие эндпоинты могут прислать плоские {"code","message","error"}.
void ParseErrorJson(const json& j, std::wstring& outCode,
    std::wstring& outMessage)
{
    outCode.clear();
    outMessage.clear();
    if (!j.is_object()) return;

    const auto itError = j.find("error");
    if (itError != j.end()) {
        if (itError->is_object()) {
            outCode = JsonString(*itError, "code");
            outMessage = JsonString(*itError, "message");
            if (outMessage.empty()) outMessage = JsonString(*itError, "error");
        }
        else if (itError->is_string()) {
            outMessage = U82W(itError->get<std::string>());
        }
    }
    if (outCode.empty()) outCode = JsonString(j, "code");
    if (outMessage.empty()) outMessage = JsonString(j, "message");
}

bool ParseErrorBody(const std::string& body, std::wstring& outCode,
    std::wstring& outMessage)
{
    outCode.clear();
    outMessage.clear();
    if (body.empty()) return false;
    json j;
    try { j = json::parse(body); }
    catch (...) { return false; }
    ParseErrorJson(j, outCode, outMessage);
    return !outCode.empty() || !outMessage.empty();
}

// Текст ошибки из JSON-ответа с "ok": false (тело уже разобрано).
std::wstring ServerJsonError(const json& j) {
    std::wstring code, message;
    ParseErrorJson(j, code, message);
    if (!message.empty()) return message;
    if (!code.empty()) return code;
    return L"неизвестная ошибка";
}

// Понятный русский текст ошибки файловой операции на сервере Taskas.
// operation — «загрузка»/«скачивание» (именительный падеж: «(скачивание)»),
// errorBody — тело HTTP-ответа: из него берём error.code, чтобы отличить
// «файл не найден» (404 + file_not_found) от «нет файлового эндпоинта»
// (404 без JSON, т.е. старая версия taskas_server).
// t34 (CPP-03): единый маппинг серверных кодов — квоту не путаем с «слишком
// большим файлом», codes_exhausted — «все коды заняты».
std::wstring FileErrorText(const taskas_server::HttpResult& hr,
    const wchar_t* operation, const std::string& errorBody)
{
    std::wstring code, message;
    ParseErrorBody(errorBody, code, message);

    // 0 — сетевая ошибка/таймаут: текст уже по-русски из ServerClient.
    if (hr.httpStatus == 0) {
        return hr.error.empty() ? std::wstring(L"Сервер Taskas недоступен") : hr.error;
    }

    // Серверные коды важнее HTTP-статуса (507 бывает и «квота», и «коды
    // кончились»; 400/409 — разные причины).
    if (code == L"file_not_found" || code == L"file_missing") {
        return L"Файл с таким кодом не найден на сервере Taskas "
            L"(возможно, удалён или код неверный)";
    }
    if (code == L"codes_exhausted") {
        return L"Все 4-значные коды заняты на сервере Taskas — повторите позже";
    }
    if (code == L"quota_exceeded") {
        return L"Превышена квота хранилища на сервере Taskas";
    }
    if (code == L"payload_too_large" || code == L"file_too_large") {
        return L"Файл больше лимита сервера Taskas";
    }
    if (code == L"size_mismatch") {
        return L"Размер файла не совпал с заявленным на сервере Taskas — "
            L"повторите загрузку";
    }
    if (code == L"hash_mismatch") {
        return L"Контрольная сумма файла не совпала на сервере Taskas — "
            L"повторите загрузку";
    }
    if (code == L"offset_mismatch" || code == L"chunk_offset_mismatch" ||
        code == L"invalid_chunk") {
        return L"Сервер Taskas отклонил часть файла (несовпадение смещения) — "
            L"повторите загрузку";
    }
    if (code == L"upload_not_found" || code == L"upload_expired") {
        return L"Сессия загрузки на сервере Taskas истекла — повторите загрузку";
    }
    if (code == L"storage_busy") {
        return L"Сервер Taskas занят обработкой файлов — повторите позже";
    }
    if (code == L"bad_request") {
        return L"Сервер Taskas отклонил запрос (400) — проверьте код файла";
    }
    if (code == L"unauthorized" || code == L"auth_required") {
        return L"Неверный логин или пароль сервера Taskas";
    }

    switch (hr.httpStatus) {
    case 401:
        return L"Неверный логин или пароль сервера Taskas";
    case 403:
        return L"Нет доступа к файлам на сервере Taskas";
    case 404:
        return L"На сервере Taskas не найден файловый эндпоинт — проверьте версию taskas_server";
    case 413:
        return L"Файл больше лимита сервера Taskas";
    case 507:
        return L"Превышена квота хранилища на сервере Taskas";
    default:
        break;
    }

    if (!message.empty())
        return std::wstring(L"Ошибка сервера Taskas (") + operation + L"): " + message;
    if (!hr.error.empty())
        return std::wstring(L"Ошибка сервера Taskas (") + operation + L"): " + hr.error;
    return std::wstring(L"Ошибка сервера Taskas (") + operation + L"), HTTP " +
        std::to_wstring(hr.httpStatus);
}

// Санитайзинг имени файла, пришедшего с сервера (заголовки разбирает
// ServerClient::DownloadFileToPath через httpfile::FileNameFromHeaders):
// только базовое имя, без запрещённых в Windows символов; пустое/непригодное
// заменяется fallback'ом (file_id). Реализация — HttpFileName.h (тестируемая).
std::wstring SanitizeFileName(const std::wstring& raw,
    const std::wstring& fallback)
{
    return httpfile::SanitizeWindowsFileName(raw, fallback);
}

// Временный .part-файл рядом с TEMP.
std::wstring MakeTempPartPath() {
    wchar_t tmp[MAX_PATH] = {};
    GetTempPathW(MAX_PATH, tmp);
    std::wstring path = tmp;
    if (!path.empty() && path.back() != L'\\') path += L'\\';
    path += L"Taskas_file_" +
        std::to_wstring(GetCurrentProcessId()) + L"_" +
        std::to_wstring(GetTickCount64()) + L".part";
    return path;
}

// =============================================================
// Разбор ответа сервера: код файла (t25)
// =============================================================
// `code` может прийти строкой ("0427") или числом (427) — нормализуем к
// 4 символам с ведущими нулями. Пусто — сервер старый/поля нет/мусор.
std::wstring ReadCodeFromResponse(const json& resp) {
    if (!resp.is_object()) return L"";
    const auto it = resp.find("code");
    if (it == resp.end() || it->is_null()) return L"";
    std::wstring value;
    if (it->is_string()) {
        value = U82W(it->get<std::string>());
    }
    else if (it->is_number_integer()) {
        value = std::to_wstring(it->get<long long>());
    }
    else if (it->is_number_unsigned()) {
        value = std::to_wstring(it->get<unsigned long long>());
    }
    else {
        return L"";
    }
    return NormalizeFileCode(value);
}

} // anonymous namespace

// =============================================================
// Публичный API
// =============================================================

// ---- Короткие коды файлов (t25) ----
bool IsShortCode(const std::wstring& value) {
    if (value.size() != 4) return false;
    for (wchar_t c : value) {
        if (c < L'0' || c > L'9') return false;
    }
    return true;
}

std::wstring NormalizeFileCode(const std::wstring& raw) {
    // Обрезаем пробелы/переводы строк: код приходит из поля ввода UI,
    // QR-строки или параметра IPC.
    const size_t begin = raw.find_first_not_of(L" \t\r\n");
    if (begin == std::wstring::npos) return L"";
    const size_t end = raw.find_last_not_of(L" \t\r\n");
    const std::wstring value = raw.substr(begin, end - begin + 1);
    if (IsShortCode(value)) return value;
    // Короткий числовой код без ведущих нулей ("427") — дополняем до 4 цифр:
    // иначе сервер ответит 400 (код должен быть ровно 4 цифры).
    if (!value.empty() && value.size() < 4) {
        bool digitsOnly = true;
        for (wchar_t c : value) {
            if (c < L'0' || c > L'9') { digitsOnly = false; break; }
        }
        if (digitsOnly) return std::wstring(4 - value.size(), L'0') + value;
    }
    return L"";
}

std::wstring FilesGetPath(const std::wstring& code) {
    // Решение владельца (t34): файл адресуется ТОЛЬКО 4-значным кодом.
    if (!IsShortCode(code)) return L"";
    return L"/api/files_get.php?code=" + UrlEncodeComponent(code);
}

bool IsConfigured(const taskas_server::Config& cfg) {
    return !cfg.baseUrl.empty() && !cfg.login.empty() && !cfg.password.empty();
}

taskas_server::Config ConfigFromSettings() {
    // CPP-05: вызывать только на главном потоке; фон получает снимок.
    taskas_server::Config cfg;
    cfg.baseUrl = g_serverUrl;
    cfg.login = g_serverLogin;
    cfg.password = g_serverPassword;
    return cfg;
}

bool ComputeSha256File(const std::wstring& path, std::string& outHex,
    std::wstring& outError)
{
    std::wstring md5;
    return HashFileStreaming(path, outHex, md5, outError);
}

bool VerifyFileSha256(const std::wstring& path, const std::wstring& etag,
    bool& outVerified, std::wstring& outError)
{
    outVerified = false;
    outError.clear();
    std::string actualSha;
    std::wstring shaError;
    const bool haveSha = ComputeSha256File(path, actualSha, shaError);
    const bool etagLooksSha256 = (etag.size() == 64);
    if (!haveSha || !etagLooksSha256) {
        // Сверка невозможна (сервер без ETag или ETag не sha256) — файл не
        // считаем повреждённым, но и «проверенным» не называем.
        OutputDebugStringW((L"[ServerFiles] checksum skipped (etag='" + etag +
            L"', sha=" + std::to_wstring((int)haveSha) + L")\n").c_str());
        return true;
    }
    const std::wstring actual = U82W(actualSha);
    if (CompareStringOrdinal(actual.c_str(), -1, etag.c_str(), -1, TRUE) ==
        CSTR_EQUAL) {
        outVerified = true;
        return true;
    }
    outError = L"Контрольная сумма не совпала — файл повреждён, "
        L"повторите загрузку";
    OutputDebugStringW((L"[ServerFiles] sha256 mismatch: actual=" + actual +
        L" etag=" + etag + L"\n").c_str());
    return false;
}

UploadResult UploadFile(const taskas_server::Config& cfg,
    const std::wstring& localPath,
    const std::wstring& originalName,
    ProgressFn progress,
    std::atomic<bool>* cancelFlag)
{
    UploadResult r;
    r.originalName = originalName;
    r.remoteName = originalName;

    if (!IsConfigured(cfg)) {
        r.error = L"Укажите адрес, логин и пароль сервера Taskas в настройках";
        return r;
    }
    if (cancelFlag && cancelFlag->load()) {
        r.canceled = true;
        r.error = L"Загрузка отменена пользователем";
        return r;
    }

    // Размер и хеши содержимого (один проход по файлу).
    HANDLE hSize = CreateFileW(localPath.c_str(), GENERIC_READ,
        FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hSize == INVALID_HANDLE_VALUE) {
        r.error = L"Не удалось открыть файл: " + localPath;
        return r;
    }
    LARGE_INTEGER li{};
    if (!GetFileSizeEx(hSize, &li) || li.QuadPart < 0) {
        CloseHandle(hSize);
        r.error = L"Не удалось определить размер файла";
        return r;
    }
    const uint64_t totalSize = (uint64_t)li.QuadPart;
    CloseHandle(hSize);

    std::string sha256;
    std::wstring hashError;
    if (!HashFileStreaming(localPath, sha256, r.contentMd5, hashError)) {
        r.error = hashError;
        return r;
    }
    r.sha256 = U82W(sha256);
    // md5 имени (для совместимости контракта UI, см. ServerFiles.h).
    r.nameMd5 = Md5OfString(originalName);

    // ---- 1. prepare ----
    json prepareReq;
    prepareReq["sha256"] = sha256;
    prepareReq["size"] = (unsigned long long)totalSize;
    prepareReq["name"] = W2U8(originalName);
    prepareReq["mime"] = "application/octet-stream";
    const std::string prepareBody = prepareReq.dump();

    taskas_server::HttpResult hr;
    if (!taskas_server::Request(cfg, L"POST", L"/api/files_prepare.php",
        &prepareBody, L"application/json; charset=UTF-8", hr, 60000)) {
        r.error = FileErrorText(hr, L"загрузка", hr.body);
        return r;
    }

    json prepareResp;
    try { prepareResp = json::parse(hr.body); }
    catch (...) {
        r.error = L"Сервер Taskas вернул некорректный ответ на files_prepare";
        return r;
    }
    if (prepareResp.is_object() && prepareResp.contains("ok") &&
        prepareResp["ok"].is_boolean() && !prepareResp["ok"].get<bool>()) {
        r.error = L"Сервер Taskas отклонил файл: " + ServerJsonError(prepareResp);
        return r;
    }

    // Сервер уже имеет такой файл (sha256) — загружать нечего.
    if (JsonBool(prepareResp, "dedup")) {
        const std::wstring fileId = JsonString(prepareResp, "file_id");
        r.fileId = fileId;
        // t25/t34: у существующего файла код уже назначен — забираем его.
        // Без кода работать нельзя (решение владельца: 32-hex ID не нужен).
        r.code = ReadCodeFromResponse(prepareResp);
        if (r.code.empty()) {
            r.error = L"Сервер Taskas не выдал 4-значный код файла "
                L"(dedup) — обновите taskas_server";
            return r;
        }
        r.ok = true;
        r.dedup = true;
        if (progress) progress(totalSize, totalSize);
        return r;
    }

    const std::wstring uploadId = JsonString(prepareResp, "upload_id");
    if (uploadId.empty()) {
        r.error = L"Сервер не выдал upload_id (files_prepare)";
        return r;
    }
    // chunk_size может отсутствовать/быть странным — держим в разумных рамках.
    uint64_t chunkSize = JsonU64(prepareResp, "chunk_size", 4ull * 1024 * 1024);
    if (chunkSize < 64 * 1024) chunkSize = 64 * 1024;
    if (chunkSize > 16ull * 1024 * 1024) chunkSize = 16ull * 1024 * 1024;
    uint64_t offset = JsonU64(prepareResp, "next_offset", 0);
    if (offset > totalSize) {
        r.error = L"Сервер вернул некорректный next_offset";
        return r;
    }

    // ---- 2. chunks (строго последовательно) ----
    HANDLE hFile = CreateFileW(localPath.c_str(), GENERIC_READ,
        FILE_SHARE_READ, nullptr, OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL | FILE_FLAG_SEQUENTIAL_SCAN, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) {
        r.error = L"Не удалось открыть файл для чтения: " + localPath;
        return r;
    }
    if (offset > 0) {
        LARGE_INTEGER pos{};
        pos.QuadPart = (LONGLONG)offset;
        if (!SetFilePointerEx(hFile, pos, nullptr, FILE_BEGIN)) {
            CloseHandle(hFile);
            r.error = L"Не удалось переместиться по файлу (докачка)";
            return r;
        }
    }

    std::vector<char> buf((size_t)chunkSize);
    while (offset < totalSize) {
        if (cancelFlag && cancelFlag->load()) {
            CloseHandle(hFile);
            r.canceled = true;
            r.error = L"Загрузка отменена пользователем";
            return r;
        }
        const uint64_t remaining = totalSize - offset;
        const DWORD want = (DWORD)std::min<uint64_t>(chunkSize, remaining);
        DWORD read = 0;
        if (!ReadFile(hFile, buf.data(), want, &read, nullptr) || read == 0) {
            CloseHandle(hFile);
            r.error = L"Ошибка чтения файла во время загрузки";
            return r;
        }

        const std::wstring chunkPath = L"/api/files_chunk.php?upload_id=" +
            UrlEncodeComponent(uploadId) + L"&offset=" + std::to_wstring(offset);
        const std::string chunkBody(buf.data(), read);
        taskas_server::HttpResult chunkHr;
        // Долгий таймаут: на медленном канале 4 МиБ могут идти дольше 30 с.
        if (!taskas_server::Request(cfg, L"POST", chunkPath, &chunkBody,
            L"application/octet-stream", chunkHr, 180000)) {
            CloseHandle(hFile);
            r.error = FileErrorText(chunkHr, L"загрузка", chunkHr.body);
            return r;
        }

        // Проверяем, что сервер принял ровно этот чанк и сдвинулся вперёд.
        uint64_t newOffset = offset + read;
        try {
            const json chunkResp = json::parse(chunkHr.body);
            if (chunkResp.is_object() && chunkResp.contains("ok") &&
                chunkResp["ok"].is_boolean() && !chunkResp["ok"].get<bool>()) {
                CloseHandle(hFile);
                r.error = L"Сервер Taskas не принял часть файла: " +
                    ServerJsonError(chunkResp);
                return r;
            }
            newOffset = JsonU64(chunkResp, "offset", newOffset);
        }
        catch (...) {
            // Не JSON — полагаемся на локальный счётчик, commit всё проверит.
        }
        if (newOffset != offset + read) {
            CloseHandle(hFile);
            r.error = L"Сервер принял часть файла не полностью (offset " +
                std::to_wstring(newOffset) + L", ожидалось " +
                std::to_wstring(offset + read) + L")";
            return r;
        }
        offset = newOffset;
        if (progress && !progress(offset, totalSize)) {
            CloseHandle(hFile);
            r.canceled = true;
            r.error = L"Загрузка отменена пользователем";
            return r;
        }
    }
    CloseHandle(hFile);

    // ---- 3. commit ----
    json commitReq;
    commitReq["upload_id"] = W2U8(uploadId);
    const std::string commitBody = commitReq.dump();
    taskas_server::HttpResult commitHr;
    if (!taskas_server::Request(cfg, L"POST", L"/api/files_commit.php",
        &commitBody, L"application/json; charset=UTF-8", commitHr, 120000)) {
        r.error = FileErrorText(commitHr, L"загрузка", commitHr.body);
        return r;
    }

    json commitResp;
    try { commitResp = json::parse(commitHr.body); }
    catch (...) {
        r.error = L"Сервер Taskas вернул некорректный ответ на files_commit";
        return r;
    }
    if (commitResp.is_object() && commitResp.contains("ok") &&
        commitResp["ok"].is_boolean() && !commitResp["ok"].get<bool>()) {
        r.error = L"Сервер Taskas не принял файл: " + ServerJsonError(commitResp);
        return r;
    }
    r.fileId = JsonString(commitResp, "file_id");
    r.dedup = JsonBool(commitResp, "dedup");
    // t25/t34: сервер назначает 4-значный код при commit. Без кода работать
    // нельзя (32-hex ID не используется) — просим обновить taskas_server.
    r.code = ReadCodeFromResponse(commitResp);
    if (r.code.empty()) {
        r.error = L"Сервер Taskas не выдал 4-значный код файла — обновите taskas_server";
        return r;
    }
    r.ok = true;
    return r;
}

DownloadResult DownloadById(const taskas_server::Config& cfg,
    const std::wstring& code,
    PickSavePathFn pickPath,
    ProgressFn progress,
    std::atomic<bool>* cancelFlag)
{
    DownloadResult r;
    // t34: файл адресуется ТОЛЬКО 4-значным кодом (32-hex ID убран).
    const std::wstring key = NormalizeFileCode(code);
    if (key.empty()) {
        r.error = L"Укажите 4-значный код файла (например, 0427)";
        r.errorCode = L"bad_code";
        return r;
    }
    if (!IsConfigured(cfg)) {
        r.error = L"Укажите адрес, логин и пароль сервера Taskas в настройках";
        r.errorCode = L"not_configured";
        return r;
    }
    if (cancelFlag && cancelFlag->load()) {
        r.canceled = true;
        r.error = L"Скачивание отменено пользователем";
        return r;
    }

    std::wstring serverName;
    std::wstring downloadError;
    std::string errorBody;
    std::wstring etag;
    int httpStatus = 0;
    uint64_t receivedBytes = 0;

    const std::wstring requestPath = FilesGetPath(key);
    if (requestPath.empty()) {
        r.error = L"Укажите 4-значный код файла (например, 0427)";
        r.errorCode = L"bad_code";
        return r;
    }

    // Сначала узнаём имя файла по HEAD — диалог сохранения должен открыться
    // ДО скачивания. Если пользователь отменит диалог, GET не запускаем.
    taskas_server::HttpResult head;
    if (!taskas_server::Request(cfg, L"HEAD", requestPath, nullptr, L"", head)) {
        r.error = head.error.empty() ? L"Сервер Taskas недоступен" : head.error;
        r.errorCode = head.timedOut ? L"timeout" : L"network_error";
        return r;
    }
    if (!head.ok) {
        r.error = FileErrorText(head, L"скачивание", head.body);
        std::wstring serverCode, serverMessage;
        if (ParseErrorBody(head.body, serverCode, serverMessage)) {
            r.errorCode = serverCode;
        }
        if (r.errorCode.empty() && head.httpStatus == 404) {
            r.errorCode = L"file_not_found";
        }
        if (r.errorCode.empty() && head.httpStatus > 0) {
            r.errorCode = L"http_" + std::to_wstring(head.httpStatus);
        }
        if (r.errorCode.empty()) r.errorCode = L"network_error";
        return r;
    }

    r.originalName = SanitizeFileName(head.fileName, key);

    // Место сохранения выбираем до первого байта тела файла.
    std::wstring savePath;
    if (!pickPath || !pickPath(r.originalName, savePath) || savePath.empty()) {
        // Отмена/закрытие диалога — не ошибка и не скачивание.
        r.ok = true;
        r.canceled = true;
        return r;
    }
    if (cancelFlag && cancelFlag->load()) {
        r.canceled = true;
        r.error = L"Скачивание отменено пользователем";
        return r;
    }

    const std::wstring partPath = MakeTempPartPath();
    const bool downloaded = taskas_server::DownloadFileToPath(cfg, requestPath,
        partPath, progress, cancelFlag, serverName, downloadError,
        &httpStatus, &receivedBytes, &errorBody, &etag);
    if (!downloaded) {
        DeleteFileW(partPath.c_str());
        if (cancelFlag && cancelFlag->load()) {
            r.canceled = true;
            r.error = L"Скачивание отменено пользователем";
            return r;
        }
        if (downloadError == L"Отменено пользователем") {
            r.canceled = true;
            r.error = L"Скачивание отменено пользователем";
            return r;
        }
        // Понятный текст по HTTP-статусу и error.code из тела ответа:
        // 404 + file_not_found — «файл с таким кодом не найден», 404 без
        // кода — «нет файлового эндпоинта (старая версия taskas_server)» и т.д.
        // errorCode для UI: серверный код, иначе синтетический.
        {
            std::wstring serverCode, serverMessage;
            ParseErrorBody(errorBody, serverCode, serverMessage);
            r.errorCode = serverCode;
        }
        if (httpStatus > 0) {
            taskas_server::HttpResult mapped;
            mapped.httpStatus = httpStatus;
            mapped.error = downloadError;
            r.error = FileErrorText(mapped, L"скачивание", errorBody);
            if (r.errorCode.empty()) {
                r.errorCode = (httpStatus == 404)
                    ? std::wstring(L"endpoint_missing")
                    : (L"http_" + std::to_wstring(httpStatus));
            }
            return r;
        }
        if (r.errorCode.empty()) r.errorCode = L"network_error";
        r.error = downloadError.empty()
            ? L"Сервер Taskas недоступен" : downloadError;
        return r;
    }

    // H1: сверка контрольной суммы скачанного файла с ETag сервера.
    // Сервер Taskas отдаёт в ETag sha256 файла. Проверяем ДО выбора пути, чтобы
    // пользователь не сохранял повреждённый файл; при несовпадении .part
    // удаляется и предлагается повторить загрузку.
    {
        bool verified = false;
        std::wstring checksumError;
        if (!VerifyFileSha256(partPath, etag, verified, checksumError)) {
            DeleteFileW(partPath.c_str());
            r.error = checksumError;
            r.errorCode = L"hash_mismatch";
            r.checksumVerified = false;
            return r;
        }
        r.checksumVerified = verified;
        if (!verified) {
            // ETag недоступен (сервер без ETag / не sha256) — не выдаём это
            // за проверенную целостность, но и файл не считаем битым.
            r.checksumNote = L"Сервер не прислал ETag (sha256) — "
                L"целостность файла не проверена";
        }
    }

    // .part -> выбранный до скачивания путь (в т.ч. между дисками).
    if (!MoveFileExW(partPath.c_str(), savePath.c_str(),
        MOVEFILE_REPLACE_EXISTING | MOVEFILE_COPY_ALLOWED)) {
        std::error_code ec;
        std::filesystem::copy_file(std::filesystem::path(partPath),
            std::filesystem::path(savePath),
            std::filesystem::copy_options::overwrite_existing, ec);
        DeleteFileW(partPath.c_str());
        if (ec) {
            r.error = L"Не удалось сохранить файл по выбранному пути";
            r.errorCode = L"save_failed";
            return r;
        }
    }

    // Сверка размера: сколько реально записано и сколько на диске.
    std::error_code szEc;
    const auto diskSize = std::filesystem::file_size(
        std::filesystem::path(savePath), szEc);
    if (szEc || diskSize != receivedBytes) {
        r.savedPath = savePath;
        r.error = L"Файл сохранён, но размер не совпал (получено " +
            std::to_wstring((unsigned long long)receivedBytes) + L" Б)";
        r.errorCode = L"size_mismatch";
        return r;
    }

    r.ok = true;
    r.savedPath = savePath;
    return r;
}

} // namespace ServerFiles
