// ServerFiles.h — загрузка/скачивание ФАЙЛОВ «Обмена» через собственный
// сервер Taskas (taskas_server).
//
// Зачем: в режиме синхронизации «Сервер Taskas» вкладка «Обмен» должна работать
// с файлами на своём сервере.
//
// Контракт сервера (taskas_server/api, t25 — короткие коды файлов):
//   POST files_prepare.php (JSON) {sha256,size,name,mime}
//        -> {ok,dedup:true,file_id,code} |
//           {ok,dedup:false,upload_id,chunk_size,next_offset}
//   POST files_chunk.php?upload_id=<id>&offset=<n> (raw octet-stream)
//        -> {ok,received,offset,total}   (чанки строго последовательно)
//   POST files_commit.php (JSON) {upload_id} -> {ok,file_id,code,rev,dedup}
//   GET  files_get.php?code=0427 -> бинарный поток
//        (ETag = sha256 файла, Content-Length, Range, Content-Disposition)
//   POST files_delete.php (JSON) {"code":"0427"} -> soft-delete
//
// `code` — 4 цифры (0000..9999), ВЕДУЩИЕ НУЛИ ЗНАЧИМЫ ("0427" != 427).
// Решение владельца: файл адресуется ТОЛЬКО 4-значным кодом; 32-hex file_id
// больше не используется как пользовательский идентификатор (только для
// диагностики в логах). Если сервер не вернул `code` — это ошибка с просьбой
// обновить taskas_server, fallback на file_id НЕТ.
//
// Модуль самодостаточен: WinHTTP-часть лежит в ServerClient, здесь — только
// файловая логика (SHA-256/MD5 содержимого, чанки, прогресс, отмена).
#pragma once
#define NOMINMAX
#include <windows.h>
#include <atomic>
#include <cstdint>
#include <functional>
#include <string>

namespace taskas_server { struct Config; }

namespace ServerFiles {

    // Прогресс: (сколько отправлено/получено, всего). Возврат false — отмена.
    using ProgressFn = std::function<bool(uint64_t done, uint64_t total)>;

    // Выбор пути сохранения. Вызывается из фонового потока, но реализация
    // обязана показать диалог на UI-потоке (см. Ipc::RequestSavePathOnMainThread).
    // false — пользователь отменил диалог (это не ошибка).
    using PickSavePathFn = std::function<bool(
        const std::wstring& suggestedName, std::wstring& outPath)>;

    struct UploadResult {
        bool         ok = false;
        std::wstring error;
        // 4-значный код файла на сервере (short_code, t25) — единственный
        // пользовательский идентификатор (UI получает как opId).
        std::wstring code;
        // Внутренний file_id сервера — только для диагностики/логов, не для UI.
        std::wstring fileId;
        std::wstring contentMd5;  // MD5 содержимого файла
        std::wstring sha256;      // SHA-256 содержимого (hex)
        // Хеш ИМЕНИ (MD5 от remoteName). Нужен только для совместимости
        // контракта UI: имя файла на сервере (MD5 от remoteName).
        std::wstring nameMd5;
        std::wstring remoteName;  // имя файла на сервере (= originalName)
        std::wstring originalName;
        bool         canceled = false;
        bool         dedup = false;   // сервер уже имел такой файл (sha256)
    };

    struct DownloadResult {
        bool         ok = false;
        std::wstring error;
        // Код ошибки для UI (точные сообщения): серверный error.code
        // (file_not_found/codes_exhausted/quota_exceeded/payload_too_large/
        // storage_busy/hash_mismatch/size_mismatch/file_missing) либо
        // синтетический для локальных случаев: bad_code, not_configured,
        // endpoint_missing, http_<код>, hash_mismatch, size_mismatch.
        std::wstring errorCode;
        std::wstring savedPath;
        std::wstring originalName;
        bool         canceled = false;   // отмена диалога сохранения или скачивания
        // H1: скачанный файл сверен с ETag сервера (sha256). false — сервер
        // не прислал ETag/хeш не sha256 (сверка невозможна) либо не совпало
        // (тогда ok=false и error заполнен).
        bool         checksumVerified = false;
        // Пояснение, если сверка не выполнялась (ETag недоступен) — UI может
        // показать «целостность не проверена».
        std::wstring checksumNote;
    };

    // ---- Короткие коды файлов (t25) ----
    // 4 цифры ровно (0000..9999, ведущие нули значимы).
    bool IsShortCode(const std::wstring& value);
    // Нормализация пользовательского ввода: обрезает пробелы, "427" -> "0427",
    // мусор/длиннее 4 цифр -> пусто.
    std::wstring NormalizeFileCode(const std::wstring& raw);
    // Путь GET /api/files_get.php?code=<код>; пусто — код невалиден.
    std::wstring FilesGetPath(const std::wstring& code);
    // Тело files_delete.php {"code":"0427"}; пусто — код невалиден.
    

    // Настроен ли сервер Taskas (адрес + логин + пароль в настройках).
    bool IsConfigured();
    // Проверка готовности по снимку кредов (для фоновых потоков).
    bool IsConfigured(const taskas_server::Config& cfg);
    // Снимок кредов из настроек. Вызывать ТОЛЬКО на главном потоке (CPP-05),
    // затем передавать в фоновые UploadFile/DownloadById.
    taskas_server::Config ConfigFromSettings();

    // Стриминговый SHA-256 файла (CNG/BCrypt, без загрузки файла в память).
    // outHex — 64 hex-символа в нижнем регистре.
    bool ComputeSha256File(const std::wstring& path, std::string& outHex,
        std::wstring& outError);

    // H1 (t34): сверка SHA-256 файла с ETag сервера (sha256).
    // true — сверка выполнена и хеш совпал (outVerified = true) либо сверка
    // невозможна (ETag пуст/не sha256 — outVerified = false, файл не считаем
    // повреждённым). false — хеш НЕ совпал: файл повреждён, outError заполнен.
    bool VerifyFileSha256(const std::wstring& path, const std::wstring& etag,
        bool& outVerified, std::wstring& outError);

    // Загрузить файл на сервер Taskas через prepare -> chunk* -> commit.
    // cfg — снимок кредов (CPP-05), фон глобалы не читает.
    // Прогресс и отмена — через progress/cancelFlag (cancelFlag может быть
    // nullptr). При отмене: ok=false, canceled=true, error — «Загрузка
    // отменена пользователем» (UI трактует отмену нейтрально).
    // Без 4-значного кода в ответе сервера — ok=false с просьбой обновить
    // taskas_server (fallback на file_id отсутствует).
    UploadResult UploadFile(const taskas_server::Config& cfg,
        const std::wstring& localPath,
        const std::wstring& originalName,
        ProgressFn progress,
        std::atomic<bool>* cancelFlag);

    // Скачать файл по 4-значному коду: поток во временный .part → сверка
    // SHA-256 с ETag сервера (H1) → выбор пути на UI-потоке (pickPath) →
    // переименование. Имя файла берём из Content-Disposition (filename*/
    // filename) или X-File-Name; иначе fallback — код.
    DownloadResult DownloadById(const taskas_server::Config& cfg,
        const std::wstring& code,
        PickSavePathFn pickPath,
        ProgressFn progress,
        std::atomic<bool>* cancelFlag);

} // namespace ServerFiles
