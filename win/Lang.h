// Lang.h — локализация Windows-клиента Taskas.
//
// Словари лежат рядом с .exe: ExeDir()\data\lng\<code>.json (UTF-8):
//   {"code":"ru","name":"Русский","strings":{"Исходная строка":"Перевод"}}
// Ключ словаря — точная исходная (русская) строка, которую использует код.
// Если файла/ключа нет — возвращается исходная строка, приложение работает
// без словарей (fallback: выбранный язык → ru → исходные строки).
//
// Все функции вызываются из UI-потока (как и остальные настройки).
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>
#include <utility>
#include <vector>

struct LangInfo {
    std::wstring code;
    std::wstring name;
};

// Перечитать data\lng и загрузить preferredCode. При отсутствии файла —
// fallback на ru, затем на пустой словарь (исходные строки). true — загружен
// именно preferredCode; false — сработал fallback (причина в err).
bool Lang_Load(const std::wstring& preferredCode, std::wstring& err);

// Переключить язык. Пустой/неизвестный код — fallback на ru.
bool Lang_Set(const std::wstring& code, std::wstring& err);

// Служебный язык "\debug" (не сохраняется в настройках): Lang_Tr возвращает
// переданный lng_* ключ как есть, Lang_Format — тоже без подстановки.
bool Lang_IsDebug();
void Lang_SetDebug(bool on);

std::wstring Lang_CurrentCode();
std::wstring Lang_CurrentName();
std::vector<LangInfo> Lang_Available();

// Перевод исходной строки; нет ключа — сама строка.
std::wstring Lang_Tr(const std::wstring& source);

// То же + подстановка {name} из vars (плейсхолдеры в переводе сохраняются).
std::wstring Lang_Format(const std::wstring& source,
    const std::vector<std::pair<std::wstring, std::wstring>>& vars);

// JSON-объект для SETTINGS/LANG_CHANGED:
// {"code":...,"name":...,"available":[{"code","name"}],"strings":{...}}.
std::string Lang_BuildPayloadJson();

// Обёртка для строковых литералов в коде (этап оборачивания строк — отдельно).
inline std::wstring Tr(const wchar_t* s) {
    return Lang_Tr(s ? std::wstring(s) : std::wstring());
}
