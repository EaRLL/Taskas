// Sha256.cpp — PBKDF2-HMAC-SHA256 через Windows CNG (bcrypt.dll).
#define NOMINMAX
#include "Sha256.h"
#include <windows.h>
#include <bcrypt.h>
#include <vector>

#pragma comment(lib, "bcrypt.lib")

namespace {

    std::string ToHex(const unsigned char* p, size_t n) {
        static const char* kHex = "0123456789abcdef";
        std::string out;
        out.resize(n * 2);
        for (size_t i = 0; i < n; ++i) {
            out[i * 2] = kHex[p[i] >> 4];
            out[i * 2 + 1] = kHex[p[i] & 0x0F];
        }
        return out;
    }

    int HexNibble(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    bool FromHex(const std::string& s, std::vector<unsigned char>& out) {
        if (s.size() % 2 != 0) return false;
        out.resize(s.size() / 2);
        for (size_t i = 0; i < out.size(); ++i) {
            int hi = HexNibble(s[i * 2]);
            int lo = HexNibble(s[i * 2 + 1]);
            if (hi < 0 || lo < 0) return false;
            out[i] = (unsigned char)((hi << 4) | lo);
        }
        return true;
    }

} // namespace

std::string Sha256_MakeSaltHex() {
    unsigned char salt[16] = {};
    NTSTATUS st = BCryptGenRandom(nullptr, salt, sizeof(salt),
        BCRYPT_USE_SYSTEM_PREFERRED_RNG);
    if (st != 0) return "";
    return ToHex(salt, sizeof(salt));
}

std::string Sha256_Pbkdf2Hex(const std::string& password,
    const std::string& saltHex,
    unsigned iterations)
{
    std::vector<unsigned char> salt;
    if (!FromHex(saltHex, salt) || salt.empty()) return "";
    if (iterations == 0) return "";

    BCRYPT_ALG_HANDLE hAlg = nullptr;
    NTSTATUS st = BCryptOpenAlgorithmProvider(&hAlg, BCRYPT_SHA256_ALGORITHM,
        nullptr, BCRYPT_ALG_HANDLE_HMAC_FLAG);
    if (st != 0) return "";

    unsigned char derived[32] = {};
    st = BCryptDeriveKeyPBKDF2(hAlg,
        (PUCHAR)password.data(), (ULONG)password.size(),
        salt.data(), (ULONG)salt.size(),
        (ULONGLONG)iterations,
        derived, (ULONG)sizeof(derived), 0);
    BCryptCloseAlgorithmProvider(hAlg, 0);
    if (st != 0) return "";

    return ToHex(derived, sizeof(derived));
}

bool Sha256_ConstEqual(const std::string& a, const std::string& b) {
    size_t n = a.size() > b.size() ? a.size() : b.size();
    unsigned char diff = (unsigned char)(a.size() ^ b.size());
    for (size_t i = 0; i < n; ++i) {
        unsigned char ca = i < a.size() ? (unsigned char)a[i] : 0;
        unsigned char cb = i < b.size() ? (unsigned char)b[i] : 0;
        diff |= (unsigned char)(ca ^ cb);
    }
    return diff == 0;
}