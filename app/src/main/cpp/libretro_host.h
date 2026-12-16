/* libretro_host.h - lets Hive run a libretro core as if it were a cell. */
#ifndef HIVE_LIBRETRO_HOST_H
#define HIVE_LIBRETRO_HOST_H

#include "hive_abi.h"

/* True when the library exports the libretro API (retro_run) instead of hive_cell_entry. */
int hive_is_libretro(void *lib);

/* The hive_cell_api that drives the libretro core in [lib], or NULL when it lacks a function or speaks another
 * RETRO_API_VERSION. The table is valid until the library is closed; one core per process. */
const hive_cell_api *hive_libretro_open(void *lib);

#endif
