/*
 * hive_abi.h - contract between Hive (the host) and cells (emulator modules).
 *
 * Rules
 *  - One exported symbol per cell: hive_cell_entry(). Everything else goes through
 *    the hive_cell_api table, so a cell can build with -fvisibility=hidden.
 *  - One cell instance per process. Hive runs each cell in its own Android process.
 *  - HIVE_ABI_VERSION is a major version: the host rejects a cell whose abi_version
 *    differs. Compatible growth only appends fields at the END of a struct; readers
 *    use struct_size to know which fields are present.
 *  - Threads: the host calls the whole API from ONE emulation thread. Host callbacks
 *    (log, video_frame, audio_push) are invoked only from inside run_frame() on that
 *    same thread. A cell with internal threads must synchronise them before
 *    run_frame() returns.
 *  - Pointers passed across the boundary are valid only for the duration of the call
 *    unless stated otherwise. Strings are UTF-8, NUL terminated.
 *  - Members marked (optional) may be NULL; all others are required.
 *
 * Lifecycle
 *   hive_cell_entry -> init -> load -> [set_surface] -> run_frame ... -> unload
 *   -> (load again) ... -> shutdown
 *   save_state, load_state, reset, flush_saves, set_pad, set_option and
 *   set_paused are valid between load and unload.
 */
#ifndef HIVE_ABI_H
#define HIVE_ABI_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define HIVE_ABI_VERSION 1u

#define HIVE_CELL_ENTRY_SYMBOL "hive_cell_entry"

#if defined(_WIN32)
#define HIVE_EXPORT __declspec(dllexport)
#else
#define HIVE_EXPORT __attribute__((visibility("default")))
#endif

typedef enum hive_result {
    HIVE_OK = 0,
    HIVE_ERR_INVALID_ARG = -1,
    HIVE_ERR_STATE = -2,        /* call not valid in the current lifecycle state */
    HIVE_ERR_UNSUPPORTED = -3,
    HIVE_ERR_IO = -4,
    HIVE_ERR_CONTENT = -5,      /* content invalid or not recognised */
    HIVE_ERR_MISSING_FILE = -6, /* a required system file (BIOS) is missing */
    HIVE_ERR_INTERNAL = -7
} hive_result;

typedef enum hive_log_level {
    HIVE_LOG_DEBUG = 0,
    HIVE_LOG_INFO = 1,
    HIVE_LOG_WARN = 2,
    HIVE_LOG_ERROR = 3
} hive_log_level;

typedef enum hive_video_mode {
    HIVE_VIDEO_SOFTWARE = 0, /* cell hands frames to host->video_frame */
    HIVE_VIDEO_SURFACE = 1   /* cell renders by itself into the hive_surface */
} hive_video_mode;

typedef enum hive_pixel_format {
    HIVE_PIXEL_XRGB8888 = 0, /* 32 bit, little endian 0x00RRGGBB */
    HIVE_PIXEL_RGB565 = 1,
    HIVE_PIXEL_RGBX8888 = 2  /* 32 bit, bytes R,G,B,X in memory (Android RGBA order) */
} hive_pixel_format;

typedef enum hive_surface_type {
    HIVE_SURFACE_NONE = 0,                  /* surface lost: stop drawing */
    HIVE_SURFACE_ANDROID_NATIVE_WINDOW = 1, /* handle is an ANativeWindow* */
    HIVE_SURFACE_WIN32_HWND = 2             /* handle is an HWND */
} hive_surface_type;

typedef struct hive_surface {
    uint32_t struct_size;
    hive_surface_type type;
    void *handle;
    uint32_t width;  /* pixels */
    uint32_t height;
} hive_surface;

typedef struct hive_av_info {
    uint32_t struct_size;
    hive_video_mode video_mode;
    hive_pixel_format pixel_format; /* HIVE_VIDEO_SOFTWARE only */
    uint32_t base_width;
    uint32_t base_height;
    float aspect_ratio; /* 0 means base_width / base_height */
    double fps;
    double sample_rate; /* Hz; audio is always interleaved stereo int16 */
} hive_av_info;

/* Services the host gives to the cell. */
typedef struct hive_host {
    uint32_t struct_size;
    uint32_t abi_version;
    void *user; /* first argument of every callback below */
    void (*log)(void *user, hive_log_level level, const char *message);
    /* HIVE_VIDEO_SOFTWARE only. data is valid only during the call. */
    void (*video_frame)(void *user, const void *data, uint32_t width,
                        uint32_t height, size_t pitch_bytes);
    /* Interleaved stereo int16 PCM. The host buffers; it may drop on overrun. */
    void (*audio_push)(void *user, const int16_t *samples, size_t frames);
} hive_host;

typedef struct hive_init_params {
    uint32_t struct_size;
    const char *system_id; /* e.g. "gba": one cell can serve several systems */
    const char *system_dir; /* BIOS and system files, read only */
    const char *save_dir;   /* battery saves of the current game, read/write. Convention:
                               raw SRAM/Flash/EEPROM in <save_dir>/battery.sav */
    const char *cache_dir;  /* scratch space, may be wiped at any time */
    /* (appended: read it only if struct_size covers it, and treat NULL as "none")
     * Read/write folder shared by every game of this system, for data that belongs to the
     * player and not to one game (a PlayStation memory card). */
    const char *shared_dir;
} hive_init_params;

typedef struct hive_content {
    uint32_t struct_size;
    const char *path; /* may be NULL */
    int fd;           /* open read-only descriptor, -1 if none. The host owns it:
                         dup() it if you need it after load() returns. */
    const char *name; /* original file name with extension, to detect the format */
} hive_content;

/* Generic pad. Bits for hive_pad_state.buttons. */
#define HIVE_BTN_A      (1u << 0)
#define HIVE_BTN_B      (1u << 1)
#define HIVE_BTN_X      (1u << 2)
#define HIVE_BTN_Y      (1u << 3)
#define HIVE_BTN_L      (1u << 4)
#define HIVE_BTN_R      (1u << 5)
#define HIVE_BTN_ZL     (1u << 6)
#define HIVE_BTN_ZR     (1u << 7)
#define HIVE_BTN_START  (1u << 8)
#define HIVE_BTN_SELECT (1u << 9)
#define HIVE_BTN_UP     (1u << 10)
#define HIVE_BTN_DOWN   (1u << 11)
#define HIVE_BTN_LEFT   (1u << 12)
#define HIVE_BTN_RIGHT  (1u << 13)
#define HIVE_BTN_L3     (1u << 14)
#define HIVE_BTN_R3     (1u << 15)
#define HIVE_BTN_HOME   (1u << 16)

/* Axes: sticks -32768..32767, triggers 0..32767. */
typedef enum hive_axis {
    HIVE_AXIS_LX = 0,
    HIVE_AXIS_LY = 1,
    HIVE_AXIS_RX = 2,
    HIVE_AXIS_RY = 3,
    HIVE_AXIS_LT = 4,
    HIVE_AXIS_RT = 5,
    HIVE_AXIS_COUNT = 6
} hive_axis;

typedef struct hive_pad_state {
    uint32_t struct_size;
    uint32_t buttons;
    int16_t axes[HIVE_AXIS_COUNT];
} hive_pad_state;

/* Function table a cell returns from hive_cell_entry(). Member ORDER is part of the
 * ABI: tests/check.py pins it, so changing it forces a HIVE_ABI_VERSION bump. */
typedef struct hive_cell_api {
    uint32_t struct_size;
    uint32_t abi_version;
    const char *cell_id;      /* must equal manifest.id */
    const char *cell_version; /* must equal manifest.version */

    hive_result (*init)(const hive_host *host, const hive_init_params *params);
    hive_result (*load)(const hive_content *content);
    hive_result (*get_av_info)(hive_av_info *out); /* valid after load() */
    /* (optional) Required when video_mode is HIVE_VIDEO_SURFACE. Called whenever
     * the surface is created, resized or lost (type NONE). */
    hive_result (*set_surface)(const hive_surface *surface);
    hive_result (*run_frame)(void); /* advance one video frame and present it */
    void (*set_pad)(uint32_t port, const hive_pad_state *state); /* port 0..3 */
    hive_result (*save_state)(const char *path);
    hive_result (*load_state)(const char *path);
    /* (optional) A setting declared in the manifest's "options". Hive calls it for every saved value of the game's
     * system after load() and before the first run_frame() (changes made in Comb apply from the next launch; a host
     * may also call it mid-game). Values are strings (bool "0"/"1"). HIVE_ERR_UNSUPPORTED for a key the cell does
     * not know: the host ignores it. */
    hive_result (*set_option)(const char *key, const char *value);
    hive_result (*set_paused)(int paused); /* (optional) for cells with own threads */
    hive_result (*reset)(void);
    hive_result (*flush_saves)(void); /* write battery saves to save_dir now */
    void (*unload)(void);   /* flush saves and release the content */
    void (*shutdown)(void);
    /* (optional, appended after v1 shipped: a host reads it only when struct_size covers it) A pointer on the video
     * frame: a finger or mouse. x and y are 0..32767 across the frame the cell last presented (0,0 = top left), down
     * is 0/1. Cells with a touch screen (DS) use it; the host sends it only to cells that define it. */
    hive_result (*set_pointer)(int down, int x, int y);
    /* (optional, appended: same rule) Swap to the next disc of a multi-disc game (a playlist), wrapping around, as
     * if the player opened the lid and put it in. On success *index is the 0-based disc now inserted and *count the
     * number of discs. HIVE_ERR_UNSUPPORTED when the game has a single disc. Called by the host on the emulation
     * thread, between frames, when the player asks for it in the menu. */
    hive_result (*next_disc)(int *index, int *count);
} hive_cell_api;

/* The only symbol a cell exports. Returns NULL when host_abi_version is not the
 * cell's HIVE_ABI_VERSION. The returned table lives as long as the library. */
HIVE_EXPORT const hive_cell_api *hive_cell_entry(uint32_t host_abi_version);

typedef const hive_cell_api *(*hive_cell_entry_fn)(uint32_t host_abi_version);

#ifdef __cplusplus
}
#endif

#endif /* HIVE_ABI_H */
