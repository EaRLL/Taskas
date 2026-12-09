// Sha256.cpp — минимальная реализация SHA-256 (FIPS 180-4)
// + PBKDF2-HMAC-SHA256 через Windows CNG (bcrypt.dll).
#define NOMINMAX
#include "Sha256.h"
#include <windows.h>
#include <bcrypt.h>
#include <cstring>
#include <vector>

#pragma comment(lib, "bcrypt.lib")

namespace {

    inline uint32_t rotr(uint32_t x, int n) {
        return (x >> n) | (x << (32 - n));
    }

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

    const uint32_t K[64] = {
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,
        0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
        0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,
        0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,
        0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
        0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,
        0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,
        0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
        0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,
        0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,
        0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
        0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,
        0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
    };

} // namespace

std::string Sha256_Hex(const std::string& data) {
    uint32_t h[8] = {
        0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,
        0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19
    };

    // Padding
    std::string msg = data;
    uint64_t bitLen = (uint64_t)msg.size() * 8;
    msg.push_back((char)0x80);
    while (msg.size() % 64 != 56) msg.push_back((char)0x00);
    for (int i = 7; i >= 0; --i)
        msg.push_back((char)((bitLen >> (i * 8)) & 0xFF));

    // Process 512-bit chunks
    for (size_t off = 0; off < msg.size(); off += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = ((uint32_t)(uint8_t)msg[off + i * 4] << 24)
                | ((uint32_t)(uint8_t)msg[off + i * 4 + 1] << 16)
                | ((uint32_t)(uint8_t)msg[off + i * 4 + 2] << 8)
                | ((uint32_t)(uint8_t)msg[off + i * 4 + 3]);
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }

        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        uint32_t e = h[4], f = h[5], g = h[6], hh = h[7];

        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ (~e & g);
            uint32_t t1 = hh + S1 + ch + K[i] + w[i];
            uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t t2 = S0 + maj;

            hh = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }

        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }

    char out[65];
    for (int i = 0; i < 8; ++i)
        sprintf_s(out + i * 8, 9, "%08x", h[i]);
    out[64] = 0;
    return std::string(out, 64);
}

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