// ServerClient.h — HTTP-клиент собственного сервера Taskas (taskas_server).
//
// Сервер: PHP+MySQL, адрес задаётся клиентом; API — JSON поверх HTTP Basic auth.
// Модуль автономный: Windows SDK + стандартная библиотека + nlohmann/json.
// Никаких зависимостей от AppSettings/AppSync и прочих заголовков проекта.
//
// JSON клиент целиком не разбирает (это делает вызывающий код): Ping и Login
// смотрят только служебные поля ("ok", "user_id", "login"), тело синхронизации
// передаётся как сырая строка.
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>

namespace taskas_server {

// Настройки подключения.
// baseUrl — например, "https://example.com/taskas" (слэш в конце не обязателен).
struct Config {
    std::wstring baseUrl;
    std::wstring login;
    std::wstring password;
};

// Результат универсального HTTP-вызова.
struct HttpResult {
    bool ok = false;         // true только при HTTP-статусе 2xx
    int  httpStatus = 0;     // 0 — сетевая ошибка (ответ не получен)
    bool timedOut = false;   // true, если WinHTTP прервал запрос по таймауту
    std::string body;        // сырое тело ответа (не обрезается)
    std::wstring error;      // русский текст ошибки для UI; пуст при ok == true
    // Метаданные файла (нужны HEAD перед выбором места сохранения):
    std::wstring fileName;   // Content-Disposition / X-File-Name
    std::wstring etag;       // ETag ответа
    uint64_t contentLength = 0;
    bool hasContentLength = false;
};

// base64(UTF-8("login:password")) — готовое значение для "Authorization: Basic".
// Пароль нигде не логируется.
std::string BuildBasicAuth(const std::wstring& login, const std::wstring& password);

// GET /api/ping.php — без авторизации.
// true, если сервер ответил 2xx (если в JSON есть "ok": false — false).
bool Ping(const Config& cfg, HttpResult& out);

// POST /api/login.php, тело {"login","password"} — проверка пары.
// При успехе заполняет outUserId (user_id/id) и outLogin.
// outHttpStatus (необязательный) — HTTP-статус ответа (0 при сетевой ошибке):
// нужен «Проверить подключение», чтобы отличить 401 от недоступности сети.
bool Login(const Config& cfg, std::wstring& outUserId, std::wstring& outLogin,
    std::wstring& outError, int* outHttpStatus = nullptr);

// POST /api/sync.php — главный вызов синхронизации.
// requestJson — готовое тело запроса, responseJson — сырое тело ответа.
// Возвращает true при HTTP 2xx; логика "ok": false внутри JSON — на стороне
// вызывающего кода.
bool Sync(const Config& cfg, const std::string& requestJson,
    std::string& responseJson, std::wstring& outError);

// Универсальный вызов (нужен для файловых эндпоинтов, например
// "/api/files_get.php?code=0427"). path может содержать query string и
// percent-encoded данные; допускается и абсолютный URL на тот же хост.
// method — "GET"/"POST"/... (регистр не важен), body — nullptr или пустая
// строка означает "без тела", contentType — например "application/json"
// (пустая строка — заголовок Content-Type не отправляется).
// Authorization добавляется, только если cfg.login/cfg.password не пусты,
// и только для того же хоста, что и baseUrl (чтобы не утекали креденшелы).
// receivedTimeoutMs > 0 — свой таймаут ожидания ответа (мс) для долгих
// операций (синхронизация может обрабатываться дольше 30 с).
bool Request(const Config& cfg, const std::wstring& method, const std::wstring& path,
    const std::string* body, const std::wstring& contentType, HttpResult& out,
    int receiveTimeoutMs = 0);

// Потоковое скачивание бинарного файла в destPath (GET path).
// Тело НЕ загружается в память — файловые эндпоинты «Обмена» могут быть
// десятки мегабайт. Используется для /api/files_get.php.
// progress — обратный вызов (получено, всего); total == 0, если сервер не
// прислал Content-Length. Возврат false из progress или cancel->load() == true
// прерывает скачивание (outError = "Отменено пользователем").
// outFileName — имя из заголовков: Content-Disposition (filename*=… или
// filename="…") либо X-File-Name; пусто, если сервер имя не прислал.
// outBytes — сколько байт реально записано (для сверки размера).
// outErrorBody — тело HTTP-ответа при ошибке (JSON с error.code, например
// "file_not_found"): вызывающему нужен код, чтобы отличить «файла нет» от
// «эндпоинта нет» (старая версия сервера).
// outETag — значение заголовка ETag (сервер Taskas отдаёт в нём sha256 файла,
// обычно в кавычках): нужно для сверки контрольной суммы после скачивания.
bool DownloadFileToPath(const Config& cfg, const std::wstring& path,
    const std::wstring& destPath,
    const std::function<bool(uint64_t done, uint64_t total)>& progress,
    const std::atomic<bool>* cancel,
    std::wstring& outFileName, std::wstring& outError,
    int* outHttpStatus = nullptr, uint64_t* outBytes = nullptr,
    std::string* outErrorBody = nullptr, std::wstring* outETag = nullptr);

// Освободить общую WinHTTP-сессию. Вызывать при выходе из приложения, после
// того как рабочие потоки синхронизации закончили работу (запросы, ещё
// выполняющиеся в этот момент, доживут: сессия закроется после них).
void Shutdown();

} // namespace taskas_server
