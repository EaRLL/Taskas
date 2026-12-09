// UtfConv.h — UTF-8 <-> UTF-16 конвертация (header-only)
#pragma once
#define NOMINMAX
#include <windows.h>
#include <string>

// UTF-16 -> UTF-8
inline std::string W2U8(const std::wstring& w) {
    if (w.empty()) return {};
    int len = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(),
        nullptr, 0, nullptr, nullptr);
    if (len <= 0) return {};
    std::string s((size_t)len, 0);
    WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(),
        &s[0], len, nullptr, nullptr);
    return s;
}

// UTF-8 -> UTF-16
inline std::wstring U82W(const std::string& s) {
    if (s.empty()) return {};
    int len = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(),
        nullptr, 0);
    if (len <= 0) return {};
    std::wstring w((size_t)len, 0);
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), (int)s.size(), &w[0], len);
    return w;
}

// Короткие алиасы на случай, если где-то удобнее.
inline std::string Utf8FromW(const std::wstring& w) { return W2U8(w); }
inline std::wstring WFromUtf8(const std::string& s) { return U82W(s); }