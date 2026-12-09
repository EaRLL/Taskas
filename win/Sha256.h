// Sha256.h
#pragma once
#include <string>
#include <cstdint>

std::string Sha256_Hex(const std::string& data);

// =============================================================
// PBKDF2-HMAC-SHA256 (для PIN).
// Реализация через CNG (bcrypt.dll), не требует сторонних библиотек.
// =============================================================

// Детерминированный хэш PIN: PBKDF2-HMAC-SHA256.
// password   — UTF-8 строка (цифры PIN),
// saltHex    — 32 hex-символа (16 байт соли),
// iterations — число итераций (рекомендуется 100000).
// Возвращает 64 hex-символа или пустую строку при ошибке CNG.
std::string Sha256_Pbkdf2Hex(const std::string& password,
    const std::string& saltHex,
    unsigned iterations);

// Случайная соль 16 байт в виде 32 hex-символов (BCryptGenRandom).
std::string Sha256_MakeSaltHex();

// Сравнение хэшей за константное время (защита от timing-атак).
bool Sha256_ConstEqual(const std::string& a, const std::string& b);
