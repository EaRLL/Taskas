// PinAttemptPolicy.h — правило учёта неудачных попыток PIN.
//
// Одна серия ввода (от пустого поля до совпадения/подтверждения/очистки) —
// одна неудачная попытка. Промежуточные префиксы правильного длинного PIN
// (4..7 цифр) не засчитываются: неудача фиксируется только когда серия
// завершилась неуспешно:
//   * подтверждение (Enter/кнопка) с несовпадением;
//   * достижение PIN_MAX без совпадения;
//   * Backspace ниже PIN_MIN после того, как в серии уже было >= PIN_MIN цифр.
// Правильное совпадение на любой длине 4..8 не увеличивает счётчик.
#pragma once

namespace PinAttemptPolicy {

    constexpr int kPinMin = 4;
    constexpr int kPinMax = 8;

    struct State {
        int failedAttempts = 0;
        bool charged = false; // текущая серия уже засчитана как неудачная
        int length = 0;       // сколько цифр в текущей серии
    };

    inline int DelayMs(const State& s) {
        if (s.failedAttempts < 5) return 0;
        long long ms = 2000LL * (long long)(s.failedAttempts - 4);
        if (ms > 30000LL) ms = 30000LL;
        return (int)ms;
    }

    // Введена цифра; length — длина введённой строки после нажатия.
    // canVerify — есть ли действующий хэш/соль для автопроверки.
    // Возвращает true, если серия только что завершилась неудачно (PIN_MAX).
    inline bool OnDigit(State& s, int length, bool canVerify,
        int pinMax = kPinMax)
    {
        s.length = length;
        if (canVerify && length >= pinMax && !s.charged) {
            s.charged = true;
            ++s.failedAttempts;
            return true;
        }
        return false;
    }

    // Backspace; newLength — длина после удаления символа.
    // Возвращает true, если серия завершилась неудачно (ушли ниже PIN_MIN).
    inline bool OnBackspace(State& s, int newLength, bool canVerify,
        int pinMin = kPinMin)
    {
        bool failed = false;
        if (s.length >= pinMin && newLength < pinMin) {
            if (canVerify && !s.charged) {
                ++s.failedAttempts;
                failed = true;
            }
            s.charged = false; // следующая серия начинается с чистого листа
        }
        s.length = newLength;
        return failed;
    }

    // Явное подтверждение с несовпадением. Возвращает true, если это новая
    // неудачная попытка (серия ещё не была засчитана автоматически).
    inline bool OnConfirmMismatch(State& s) {
        bool failed = false;
        if (s.length >= kPinMin && !s.charged) {
            ++s.failedAttempts;
            failed = true;
        }
        s.charged = false;
        s.length = 0;
        return failed;
    }

    // Поле очищено/начата новая серия без неудачи (например, совпадение).
    inline void OnReset(State& s) {
        s.charged = false;
        s.length = 0;
    }

} // namespace PinAttemptPolicy
