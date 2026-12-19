// CanvasStore.cpp — холсты: память и слой SQLite.
#define NOMINMAX
#include "CanvasStore.h"
#include "AppSync.h"
#include "SqlStore.h"

std::vector<Canvas> g_canvases;
std::vector<Tombstone> g_deletedCanvases;

bool CanvasStore_LoadLocal() {
    g_canvases.clear();
    g_deletedCanvases.clear();
    if (!SqlStore::IsReady()) {
        OutputDebugStringW(L"[CanvasStore] Load: DB unavailable\n");
        return false;
    }
    if (!SqlStore::LoadCanvasesIntoMemory()) {
        OutputDebugStringW(L"[CanvasStore] Load: SQLite read error\n");
        return false;
    }
    return true;
}

bool CanvasStore_SaveLocal() {
    return SqlStore::SaveCanvases(g_canvases, g_deletedCanvases);
}
