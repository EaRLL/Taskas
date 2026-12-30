// test_pin_attempt_policy.cpp — RC-1: неудача PIN засчитывается только по
// завершившейся неуспешно серии, не на промежуточном префиксе правильного PIN.
#include "PinAttemptPolicy.h"
#include <cstdio>

static int g_checks = 0;
static int g_failed = 0;
#define CHECK(cond) do { ++g_checks; if (!(cond)) { ++g_failed; \
    std::printf("FAIL line %d: %s\n", __LINE__, #cond); } } while (0)

using PinAttemptPolicy::State;

// Ввод цифр без совпадения; возвращает число засчитанных неудач за серию.
static int TypeDigits(State& s, int fromLen, int toLen, bool canVerify = true) {
    int charged = 0;
    for (int len = fromLen; len <= toLen; ++len) {
        if (PinAttemptPolicy::OnDigit(s, len, canVerify)) ++charged;
    }
    return charged;
}

static void CorrectLongPinAfterFourFailuresDoesNotCharge() {
    State s;
    // Четыре неверные серии (подтверждение с несовпадением).
    for (int i = 0; i < 4; ++i) {
        TypeDigits(s, 1, 6);
        CHECK(PinAttemptPolicy::OnConfirmMismatch(s));
    }
    CHECK(s.failedAttempts == 4);
    CHECK(PinAttemptPolicy::DelayMs(s) == 0);
    // Правильные 8 цифр: на 1..7 совпадения ещё нет, но неудача не засчитывается.
    // На 8-й цифре был бы успех (OnDigit не вызывается).
    CHECK(TypeDigits(s, 1, 7) == 0);
    CHECK(s.failedAttempts == 4);
    CHECK(PinAttemptPolicy::DelayMs(s) == 0);
    PinAttemptPolicy::OnReset(s);
    CHECK(s.failedAttempts == 4);
}

static void CorrectFiveToSevenPinPrefixesDoNotCharge() {
    for (int pinLen = 5; pinLen <= 8; ++pinLen) {
        State s;
        for (int i = 0; i < 4; ++i) {
            TypeDigits(s, 1, 5);
            CHECK(PinAttemptPolicy::OnConfirmMismatch(s));
        }
        CHECK(s.failedAttempts == 4);
        // Правильный PIN длины pinLen: до pinLen-1 цифр совпадения нет.
        CHECK(TypeDigits(s, 1, pinLen - 1) == 0);
        CHECK(s.failedAttempts == 4);
        PinAttemptPolicy::OnReset(s);
    }
}

static void MaxLengthMismatchChargesOnceAndConfirmDoesNotDouble() {
    State s;
    for (int i = 0; i < 5; ++i) {
        TypeDigits(s, 1, 8);
        CHECK(!PinAttemptPolicy::OnConfirmMismatch(s)); // уже засчитано на 8-й цифре
    }
    // 5-я неудача: на 8-й цифре засчитана автоматически, подтверждение — нет.
    CHECK(s.failedAttempts == 5);
    CHECK(PinAttemptPolicy::DelayMs(s) == 2000);
    // Enter после автоматической зарядки не удваивает.
    CHECK(!PinAttemptPolicy::OnConfirmMismatch(s));
    CHECK(s.failedAttempts == 5);
}

static void ShortWrongSeriesChargedOnlyOnConfirm() {
    State s;
    CHECK(TypeDigits(s, 1, 5) == 0);
    CHECK(s.failedAttempts == 0);
    CHECK(PinAttemptPolicy::OnConfirmMismatch(s));
    CHECK(s.failedAttempts == 1);
}

static void BackspaceBelowMinChargesFinishedSeriesOnce() {
    State s;
    CHECK(TypeDigits(s, 1, 4) == 0);
    CHECK(s.failedAttempts == 0);
    CHECK(PinAttemptPolicy::OnBackspace(s, 3, true));  // 4 -> 3: серия провалена
    CHECK(s.failedAttempts == 1);
    CHECK(!PinAttemptPolicy::OnBackspace(s, 2, true));
    CHECK(!PinAttemptPolicy::OnBackspace(s, 1, true));
    CHECK(!PinAttemptPolicy::OnBackspace(s, 0, true));
    CHECK(s.failedAttempts == 1);
    // Новая серия: снова 4 цифры и Backspace — ещё одна неудача.
    CHECK(TypeDigits(s, 1, 4) == 0);
    CHECK(PinAttemptPolicy::OnBackspace(s, 3, true));
    CHECK(s.failedAttempts == 2);
}

static void BackspaceFromMaxDoesNotDoubleCharge() {
    State s;
    CHECK(TypeDigits(s, 1, 8) == 1);
    CHECK(s.failedAttempts == 1);
    CHECK(s.charged);
    // 8 -> 7 -> ... -> 3: пересечение PIN_MIN не заряжает повторно.
    for (int len = 7; len >= 0; --len) {
        CHECK(!PinAttemptPolicy::OnBackspace(s, len, true));
    }
    CHECK(s.failedAttempts == 1);
    CHECK(!s.charged);
}

static void DelayScheduleCapsAtThirtySeconds() {
    State s;
    for (int i = 0; i < 4; ++i) {
        TypeDigits(s, 1, 4);
        CHECK(PinAttemptPolicy::OnConfirmMismatch(s));
    }
    CHECK(PinAttemptPolicy::DelayMs(s) == 0);
    TypeDigits(s, 1, 4);
    CHECK(PinAttemptPolicy::OnConfirmMismatch(s));
    CHECK(PinAttemptPolicy::DelayMs(s) == 2000);
    for (int i = 0; i < 20; ++i) {
        TypeDigits(s, 1, 4);
        PinAttemptPolicy::OnConfirmMismatch(s);
    }
    CHECK(PinAttemptPolicy::DelayMs(s) == 30000);
}

int main() {
    CorrectLongPinAfterFourFailuresDoesNotCharge();
    CorrectFiveToSevenPinPrefixesDoNotCharge();
    MaxLengthMismatchChargesOnceAndConfirmDoesNotDouble();
    ShortWrongSeriesChargedOnlyOnConfirm();
    BackspaceBelowMinChargesFinishedSeriesOnce();
    BackspaceFromMaxDoesNotDoubleCharge();
    DelayScheduleCapsAtThirtySeconds();
    std::printf("PinAttemptPolicy: checks=%d, failed=%d\n", g_checks, g_failed);
    return g_failed == 0 ? 0 : 1;
}
