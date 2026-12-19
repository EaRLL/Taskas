// CanvasStore.h — холсты: загрузка/сохранение локальной модели.
//
// Сами данные (Canvas) и надгробия объявлены в AppSync.h рядом с Task/Note,
// чтобы ServerSync и SqlStore видели единый тип без циклических include.
// Хранилище — таблица canvases в SQLite (SqlStore).
#pragma once

// Загрузить живые холсты и надгробия из SQLite в g_canvases/g_deletedCanvases.
bool CanvasStore_LoadLocal();
// Сохранить g_canvases и g_deletedCanvases в SQLite.
bool CanvasStore_SaveLocal();
