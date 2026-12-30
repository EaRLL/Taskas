# Windows unit tests (standalone)

Детерминированные тесты чистой логики без сервера, WebView2 и пользовательской БД.
Артефакты сборки выводятся в `%TEMP%`, в репозиторий не попадают.

| Файл | Что проверяет |
|---|---|
| `test_note_snapshot_merge.cpp` | `win/NoteSnapshotMerge.h` — полная сверка заметок после `reset_required`/форсированного полного pull: база — снимок сервера, поверх только настоящие dirty-операции (F1, F4) |
| `test_note_text_edit.cpp` | `win/NoteTextEdit.h` — правила «текст/заголовок изменились», presence пустого текста, снимок для отката при ошибке SQLite и повтор после отката (F3) |
| `test_pin_attempt_policy.cpp` | `win/tests/PinAttemptPolicy.h` — учёт неудачных попыток PIN: одна серия ввода = одна неудача, правильный PIN 5–8 цифр не засчитывается на промежуточном префиксе (RC-1/F5) |
| `test_snapshot_overlay_policy.cpp` | `win/SnapshotOverlayPolicy.h` + `NoteSnapshotMerge.h` — F-01: server_newer-id (tasks, notes/note_texts, dirty-надгробия) не перекрываются локальной dirty-версией при reset/needsFullRepull-сверке; неконфликтные части сохраняются; dirty остаётся до повторного push. W-1: исключения привязаны к поколению dirty (новая правка после конфликта/неудачной recovery не исключается и уходит push'ем). W1-R1: после успешной forced-recovery pull `g_serverConflictRetry` сбрасывается (следующий server_newer снова запускает recovery); при исчерпанном retry server_newer-конфликтные id/generation не подтверждаются, dirty остаётся и recovery повторяется |

## Запуск

Из `win/` в окружении x64 MSVC (`vcvars64.bat`):

```bat
set OUT=%TEMP%\taskas-win-tests
if not exist "%OUT%" mkdir "%OUT%"

cl /nologo /W4 /EHsc /std:c++17 /utf-8 /D_WINDOWS /D_UNICODE /DUNICODE ^
  /Fo"%OUT%\test_note_snapshot_merge.obj" /Fe"%OUT%\test_note_snapshot_merge.exe" ^
  tests\test_note_snapshot_merge.cpp
"%OUT%\test_note_snapshot_merge.exe"

cl /nologo /W4 /EHsc /std:c++17 /utf-8 /D_WINDOWS /D_UNICODE /DUNICODE ^
  /Fo"%OUT%\test_note_text_edit.obj" /Fe"%OUT%\test_note_text_edit.exe" ^
  tests\test_note_text_edit.cpp
"%OUT%\test_note_text_edit.exe"

cl /nologo /W4 /EHsc /std:c++17 /utf-8 /D_WINDOWS /D_UNICODE /DUNICODE ^
  /Fo"%OUT%\test_pin_attempt_policy.obj" /Fe"%OUT%\test_pin_attempt_policy.exe" ^
  tests\test_pin_attempt_policy.cpp
"%OUT%\test_pin_attempt_policy.exe"

cl /nologo /W4 /EHsc /std:c++17 /utf-8 /D_WINDOWS /D_UNICODE /DUNICODE ^
  /Fo"%OUT%\test_snapshot_overlay_policy.obj" /Fe"%OUT%\test_snapshot_overlay_policy.exe" ^
  tests\test_snapshot_overlay_policy.cpp
"%OUT%\test_snapshot_overlay_policy.exe"
```

Все exe печатают `checks=…, failed=0` и возвращают код 0 при успехе.
Это тесты алгоритмов; интеграция с обработчиками IPC и SQLite проверяется сборкой
клиента и ревью (живых прогонов с реальной БД/сервером в этапе 2 нет).
