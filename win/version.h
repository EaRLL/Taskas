// version.h - application version.
// MAJOR is changed manually.
// BUILD is incremented automatically on each build
// (see the BumpVersion target in the .vcxproj).
#pragma once

#define APP_VERSION_MAJOR 5
#define APP_VERSION_BUILD 1014

#define APP_VERSION_WSTR_HELPER(x) L##x
#define APP_VERSION_WSTR(x) APP_VERSION_WSTR_HELPER(x)

// String of the form L"<major>.<build>" for display in C++ code.
#define APP_VERSION_STRING \
    APP_VERSION_WSTR(APP_VERSION_MAJOR) L"." APP_VERSION_WSTR(APP_VERSION_BUILD)

// Plain string for VERSIONINFO in version_res.h. rc.exe не склеивает
// соседние литералы, поэтому это значение ведёт BumpVersion вместе с BUILD.
#define APP_VERSION_STRING_RAW "5.1014"
