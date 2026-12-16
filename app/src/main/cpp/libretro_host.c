/*
 * libretro_host.c - presents a libretro core as a hive_cell_api, so the rest of Hive (the run loop, states, pad,
 * discs, saves) does not know the difference. The host side of libretro: the environment callback, video, audio
 * and input callbacks, battery saves and states.
 *
 * Scope: software-rendered cores (no RETRO_ENVIRONMENT_SET_HW_RENDER yet), core options through the legacy
 * SET_VARIABLES, one core per process, everything on the single emulation thread (libretro callbacks only run
 * inside retro_* calls made from it).
 */
#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "hive_abi.h"
#include "libretro.h"
#include "libretro_host.h"

#define LOG(prio, ...) __android_log_print(prio, "hive", __VA_ARGS__)
#define ENV(x) ((x) & 0xFFFF) /* the command number without the EXPERIMENTAL / PRIVATE flags */
#define MAX_VARS 256
#define PAD_PORTS 4
#define AUDIO_CHUNK 4096 /* frames: for cores that push one sample at a time */

typedef struct {
    char *key;
    char *value;    /* what the player chose, or the default declared by the core */
} var_t;

static struct {
    void *lib;
    /* the core's entry points */
    unsigned (*api_version)(void);
    void (*init)(void), (*deinit)(void), (*reset)(void), (*run)(void), (*unload_game)(void);
    void (*get_system_info)(struct retro_system_info *);
    void (*get_system_av_info)(struct retro_system_av_info *);
    void (*set_environment)(retro_environment_t);
    void (*set_video_refresh)(retro_video_refresh_t);
    void (*set_audio_sample)(retro_audio_sample_t);
    void (*set_audio_sample_batch)(retro_audio_sample_batch_t);
    void (*set_input_poll)(retro_input_poll_t);
    void (*set_input_state)(retro_input_state_t);
    void (*set_controller_port_device)(unsigned, unsigned);
    size_t (*serialize_size)(void);
    bool (*serialize)(void *, size_t);
    bool (*unserialize)(const void *, size_t);
    bool (*load_game)(const struct retro_game_info *);
    void *(*get_memory_data)(unsigned);
    size_t (*get_memory_size)(unsigned);

    hive_host host; /* a copy: the bridge hands init a pointer to a local that dies when init returns */
    char system_id[32], system_dir[1024], save_dir[1024], cache_dir[1024];
    int initialised, loaded;

    enum retro_pixel_format fmt;
    struct retro_system_av_info av;
    uint32_t *frame; /* the picture converted to RGBX, grows as needed */
    size_t frame_cap;
    int16_t audio_buf[AUDIO_CHUNK * 2];
    size_t audio_fill;

    uint32_t buttons[PAD_PORTS];
    int16_t axes[PAD_PORTS][HIVE_AXIS_COUNT];
    int ptr_down, ptr_x, ptr_y;

    var_t vars[MAX_VARS];
    int nvars, vars_dirty;
    struct retro_disk_control_callback disk;
    int has_disk;
    void *rom; /* content handed to a core that does not read the file itself, kept until unload */
    char staged[1024]; /* a copy of the content in cache_dir, when the core needs a real path and Hive only had a descriptor */
    char name[64];
} L;

static hive_cell_api API;

/* ---- core options (the legacy "Description; a|b|c" form) ---- */

static var_t *var_find(const char *key) {
    for (int i = 0; i < L.nvars; i++) {
        if (strcmp(L.vars[i].key, key) == 0) return &L.vars[i];
    }
    return NULL;
}

static var_t *var_add(const char *key) {
    if (L.nvars >= MAX_VARS) return NULL;
    var_t *v = &L.vars[L.nvars++];
    v->key = strdup(key);
    v->value = NULL;
    return v;
}

static void vars_free(void) {
    for (int i = 0; i < L.nvars; i++) {
        free(L.vars[i].key);
        free(L.vars[i].value);
    }
    L.nvars = 0;
}

static void vars_declare(const struct retro_variable *list) {
    for (; list && list->key; list++) {
        const char *semi = list->value ? strchr(list->value, ';') : NULL;
        if (!semi) continue;
        const char *first = semi + 1;
        while (*first == ' ') first++;
        size_t n = strcspn(first, "|");
        var_t *v = var_find(list->key);
        if (!v && !(v = var_add(list->key))) continue;
        if (!v->value) { /* an earlier set_option may have stored the player's choice already */
            v->value = strndup(first, n);
        }
    }
}

/* ---- callbacks ---- */

static void log_printf(enum retro_log_level level, const char *fmt, ...) {
    if (level < RETRO_LOG_WARN) return; /* cores log every DMA at INFO: that floods logcat and slows the frame */
    char line[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    size_t n = strlen(line);
    while (n && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
    int prio = level == RETRO_LOG_ERROR ? ANDROID_LOG_ERROR : level == RETRO_LOG_WARN ? ANDROID_LOG_WARN
             : level == RETRO_LOG_INFO ? ANDROID_LOG_INFO : ANDROID_LOG_DEBUG;
    LOG(prio, "[core] %s", line);
}

static void geometry_update(const struct retro_game_geometry *g) {
    L.av.geometry = *g;
}

static bool environment(unsigned cmd, void *data) {
    switch (ENV(cmd)) {
    case ENV(RETRO_ENVIRONMENT_SET_ROTATION):
    case ENV(RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL):
    case ENV(RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS):
    case ENV(RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME):
    case ENV(RETRO_ENVIRONMENT_SET_SUBSYSTEM_INFO):
    case ENV(RETRO_ENVIRONMENT_SET_CONTROLLER_INFO):
    case ENV(RETRO_ENVIRONMENT_SET_MEMORY_MAPS):
    case ENV(RETRO_ENVIRONMENT_SET_SERIALIZATION_QUIRKS):
    case ENV(RETRO_ENVIRONMENT_SET_SUPPORT_ACHIEVEMENTS):
    case ENV(RETRO_ENVIRONMENT_SET_CONTENT_INFO_OVERRIDE):
        return true; /* information for the frontend that Hive has no use for */
    case ENV(RETRO_ENVIRONMENT_GET_CAN_DUPE):
        *(bool *) data = true;
        return true;
    case ENV(RETRO_ENVIRONMENT_SET_MESSAGE):
        if (data) LOG(ANDROID_LOG_INFO, "[core] %s", ((const struct retro_message *) data)->msg);
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY):
    case ENV(RETRO_ENVIRONMENT_GET_CORE_ASSETS_DIRECTORY):
        *(const char **) data = L.system_dir;
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY):
        *(const char **) data = L.save_dir;
        return true;
    case ENV(RETRO_ENVIRONMENT_SET_PIXEL_FORMAT): {
        enum retro_pixel_format f = *(const enum retro_pixel_format *) data;
        if (f != RETRO_PIXEL_FORMAT_0RGB1555 && f != RETRO_PIXEL_FORMAT_XRGB8888 && f != RETRO_PIXEL_FORMAT_RGB565) return false;
        L.fmt = f;
        return true;
    }
    case ENV(RETRO_ENVIRONMENT_GET_VARIABLE): {
        struct retro_variable *v = data;
        var_t *found = v && v->key ? var_find(v->key) : NULL;
        if (!found || !found->value) return false;
        v->value = found->value;
        return true;
    }
    case ENV(RETRO_ENVIRONMENT_SET_VARIABLES):
        vars_declare(data);
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE):
        *(bool *) data = L.vars_dirty;
        L.vars_dirty = 0;
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_LOG_INTERFACE):
        ((struct retro_log_callback *) data)->log = log_printf;
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_INPUT_DEVICE_CAPABILITIES):
        *(uint64_t *) data = (1ull << RETRO_DEVICE_JOYPAD) | (1ull << RETRO_DEVICE_ANALOG) | (1ull << RETRO_DEVICE_POINTER);
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_INPUT_BITMASKS):
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_LANGUAGE):
        *(unsigned *) data = RETRO_LANGUAGE_ENGLISH;
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE):
        *(int *) data = 3; /* video and audio on, no fast-forward */
        return true;
    case ENV(RETRO_ENVIRONMENT_GET_MESSAGE_INTERFACE_VERSION):
    case ENV(RETRO_ENVIRONMENT_GET_DISK_CONTROL_INTERFACE_VERSION):
        *(unsigned *) data = 0;
        return true;
    case ENV(RETRO_ENVIRONMENT_SET_DISK_CONTROL_INTERFACE):
        L.disk = *(const struct retro_disk_control_callback *) data;
        L.has_disk = 1;
        return true;
    case ENV(RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO):
        L.av = *(const struct retro_system_av_info *) data;
        return true;
    case ENV(RETRO_ENVIRONMENT_SET_GEOMETRY):
        geometry_update(data);
        return true;
    default:
        return false; /* HW render, rumble, VFS, perf counters, core options v1/v2...: not offered (yet) */
    }
}

static void emit_audio(void) {
    if (L.audio_fill) {
        L.host.audio_push(L.host.user, L.audio_buf, L.audio_fill);
        L.audio_fill = 0;
    }
}

static void audio_sample(int16_t left, int16_t right) {
    if (L.audio_fill == AUDIO_CHUNK) emit_audio();
    L.audio_buf[L.audio_fill * 2] = left;
    L.audio_buf[L.audio_fill * 2 + 1] = right;
    L.audio_fill++;
}

static size_t audio_batch(const int16_t *data, size_t frames) {
    emit_audio(); /* keep the order when a core mixes both calls */
    L.host.audio_push(L.host.user, data, frames);
    return frames;
}

static void video_refresh(const void *data, unsigned w, unsigned h, size_t pitch) {
    if (!data || data == RETRO_HW_FRAME_BUFFER_VALID || !w || !h) return; /* a duplicated frame: the window keeps the last one */
    size_t need = (size_t) w * h;
    if (need > L.frame_cap) {
        free(L.frame);
        L.frame = malloc(need * sizeof *L.frame);
        L.frame_cap = L.frame ? need : 0;
        if (!L.frame) return;
    }
    for (unsigned y = 0; y < h; y++) {
        uint32_t *out = L.frame + (size_t) y * w;
        const uint8_t *row = (const uint8_t *) data + y * pitch;
        switch (L.fmt) {
        case RETRO_PIXEL_FORMAT_XRGB8888:
            for (unsigned x = 0; x < w; x++) {
                uint32_t p = ((const uint32_t *) row)[x];
                out[x] = 0xFF000000u | ((p & 0xFF) << 16) | (p & 0xFF00) | ((p >> 16) & 0xFF); /* 0x00RRGGBB -> bytes R,G,B,X */
            }
            break;
        case RETRO_PIXEL_FORMAT_RGB565:
            for (unsigned x = 0; x < w; x++) {
                uint16_t p = ((const uint16_t *) row)[x];
                uint32_t r = (p >> 11) & 31, g = (p >> 5) & 63, b = p & 31;
                out[x] = 0xFF000000u | (((b << 3) | (b >> 2)) << 16) | (((g << 2) | (g >> 4)) << 8) | ((r << 3) | (r >> 2));
            }
            break;
        default: /* 0RGB1555 */
            for (unsigned x = 0; x < w; x++) {
                uint16_t p = ((const uint16_t *) row)[x];
                uint32_t r = (p >> 10) & 31, g = (p >> 5) & 31, b = p & 31;
                out[x] = 0xFF000000u | (((b << 3) | (b >> 2)) << 16) | (((g << 3) | (g >> 2)) << 8) | ((r << 3) | (r >> 2));
            }
            break;
        }
    }
    L.host.video_frame(L.host.user, L.frame, w, h, (size_t) w * 4);
}

static void input_poll(void) {
}

/* RetroPad bit order: B Y SELECT START UP DOWN LEFT RIGHT A X L R L2 R2 L3 R3 */
static unsigned retropad(uint32_t b) {
    static const struct { uint32_t hive; unsigned bit; } map[] = {
        { HIVE_BTN_B, RETRO_DEVICE_ID_JOYPAD_B }, { HIVE_BTN_Y, RETRO_DEVICE_ID_JOYPAD_Y },
        { HIVE_BTN_SELECT, RETRO_DEVICE_ID_JOYPAD_SELECT }, { HIVE_BTN_START, RETRO_DEVICE_ID_JOYPAD_START },
        { HIVE_BTN_UP, RETRO_DEVICE_ID_JOYPAD_UP }, { HIVE_BTN_DOWN, RETRO_DEVICE_ID_JOYPAD_DOWN },
        { HIVE_BTN_LEFT, RETRO_DEVICE_ID_JOYPAD_LEFT }, { HIVE_BTN_RIGHT, RETRO_DEVICE_ID_JOYPAD_RIGHT },
        { HIVE_BTN_A, RETRO_DEVICE_ID_JOYPAD_A }, { HIVE_BTN_X, RETRO_DEVICE_ID_JOYPAD_X },
        { HIVE_BTN_L, RETRO_DEVICE_ID_JOYPAD_L }, { HIVE_BTN_R, RETRO_DEVICE_ID_JOYPAD_R },
        { HIVE_BTN_ZL, RETRO_DEVICE_ID_JOYPAD_L2 }, { HIVE_BTN_ZR, RETRO_DEVICE_ID_JOYPAD_R2 },
        { HIVE_BTN_L3, RETRO_DEVICE_ID_JOYPAD_L3 }, { HIVE_BTN_R3, RETRO_DEVICE_ID_JOYPAD_R3 },
    };
    unsigned r = 0;
    for (size_t i = 0; i < sizeof map / sizeof *map; i++) {
        if (b & map[i].hive) r |= 1u << map[i].bit;
    }
    return r;
}

static int16_t input_state(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port >= PAD_PORTS) return 0;
    switch (device & RETRO_DEVICE_MASK) {
    case RETRO_DEVICE_JOYPAD: {
        unsigned bits = retropad(L.buttons[port]);
        if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return (int16_t) bits;
        return id < 16 ? (int16_t) ((bits >> id) & 1) : 0;
    }
    case RETRO_DEVICE_ANALOG:
        if (index == RETRO_DEVICE_INDEX_ANALOG_LEFT) return L.axes[port][id == RETRO_DEVICE_ID_ANALOG_X ? HIVE_AXIS_LX : HIVE_AXIS_LY];
        if (index == RETRO_DEVICE_INDEX_ANALOG_RIGHT) return L.axes[port][id == RETRO_DEVICE_ID_ANALOG_X ? HIVE_AXIS_RX : HIVE_AXIS_RY];
        return 0;
    case RETRO_DEVICE_POINTER:
        if (port != 0 || index != 0) return 0;
        if (id == RETRO_DEVICE_ID_POINTER_X) return (int16_t) (L.ptr_x * 2 - 32767); /* 0..32767 -> -32767..32767 */
        if (id == RETRO_DEVICE_ID_POINTER_Y) return (int16_t) (L.ptr_y * 2 - 32767);
        return (id == RETRO_DEVICE_ID_POINTER_PRESSED || id == RETRO_DEVICE_ID_POINTER_COUNT) ? (int16_t) L.ptr_down : 0;
    default:
        return 0;
    }
}

/* ---- files ---- */

static char *battery_path(char *out, size_t n) {
    snprintf(out, n, "%s/battery.sav", L.save_dir);
    return out;
}

static void load_saves(void) {
    void *mem = L.get_memory_data ? L.get_memory_data(RETRO_MEMORY_SAVE_RAM) : NULL;
    size_t size = L.get_memory_size ? L.get_memory_size(RETRO_MEMORY_SAVE_RAM) : 0;
    char path[1100];
    if (!mem || !size) return;
    FILE *f = fopen(battery_path(path, sizeof path), "rb");
    if (f) {
        size_t got = fread(mem, 1, size, f);
        fclose(f);
        LOG(ANDROID_LOG_INFO, "battery save: %zu of %zu bytes read", got, size);
    }
}

static hive_result flush_saves(void) {
    void *mem = L.get_memory_data ? L.get_memory_data(RETRO_MEMORY_SAVE_RAM) : NULL;
    size_t size = L.get_memory_size ? L.get_memory_size(RETRO_MEMORY_SAVE_RAM) : 0;
    char path[1100];
    if (!L.loaded || !mem || !size) return HIVE_OK;
    FILE *f = fopen(battery_path(path, sizeof path), "wb");
    if (!f) return HIVE_ERR_IO;
    size_t put = fwrite(mem, 1, size, f);
    int rc = fclose(f);
    return put == size && rc == 0 ? HIVE_OK : HIVE_ERR_IO;
}

/* ---- hive_cell_api ---- */

static void copy_str(char *dst, size_t n, const char *src) {
    snprintf(dst, n, "%s", src ? src : "");
}

static hive_result l_init(const hive_host *host, const hive_init_params *p) {
    if (L.initialised) return HIVE_ERR_STATE;
    L.host = *host;
    copy_str(L.system_id, sizeof L.system_id, p->system_id);
    copy_str(L.system_dir, sizeof L.system_dir, p->system_dir);
    copy_str(L.save_dir, sizeof L.save_dir, p->save_dir);
    copy_str(L.cache_dir, sizeof L.cache_dir, p->cache_dir);
    L.fmt = RETRO_PIXEL_FORMAT_0RGB1555; /* the libretro default until the core says otherwise */
    L.set_environment(environment);
    L.set_video_refresh(video_refresh);
    L.set_audio_sample(audio_sample);
    L.set_audio_sample_batch(audio_batch);
    L.set_input_poll(input_poll);
    L.set_input_state(input_state);
    L.init();
    L.initialised = 1;
    return HIVE_OK;
}

static hive_result l_load(const hive_content *c) {
    struct retro_system_info si;
    struct retro_game_info gi;
    memset(&si, 0, sizeof si);
    memset(&gi, 0, sizeof gi);
    L.get_system_info(&si);
    L.staged[0] = 0;
    copy_str(L.name, sizeof L.name, si.library_name);
    if (si.need_fullpath) {
        if (c->path && access(c->path, R_OK) == 0) {
            gi.path = c->path;
        } else if (c->fd >= 0) { /* only a descriptor: stage a copy where the core can open it by name */
            const char *base = c->name && *c->name ? c->name : "content.bin";
            snprintf(L.staged, sizeof L.staged, "%s/%s", L.cache_dir, base);
            FILE *out = fopen(L.staged, "wb");
            if (!out) return HIVE_ERR_IO;
            char buf[65536];
            ssize_t n;
            off_t off = 0;
            while ((n = pread(c->fd, buf, sizeof buf, off)) > 0) {
                fwrite(buf, 1, (size_t) n, out);
                off += n;
            }
            fclose(out);
            gi.path = L.staged;
        } else {
            return HIVE_ERR_INVALID_ARG;
        }
    } else {
        struct stat st;
        if (c->fd < 0 || fstat(c->fd, &st) != 0 || st.st_size <= 0) return HIVE_ERR_CONTENT;
        L.rom = malloc((size_t) st.st_size);
        if (!L.rom) return HIVE_ERR_INTERNAL;
        size_t got = 0;
        while (got < (size_t) st.st_size) {
            ssize_t n = pread(c->fd, (char *) L.rom + got, (size_t) st.st_size - got, (off_t) got);
            if (n <= 0) break;
            got += (size_t) n;
        }
        if (got != (size_t) st.st_size) {
            free(L.rom);
            L.rom = NULL;
            return HIVE_ERR_IO;
        }
        gi.data = L.rom;
        gi.size = got;
        gi.path = c->path ? c->path : c->name;
    }
    if (!L.load_game(&gi)) {
        free(L.rom);
        L.rom = NULL;
        return HIVE_ERR_CONTENT;
    }
    L.loaded = 1;
    memset(&L.av, 0, sizeof L.av);
    L.get_system_av_info(&L.av);
    if (L.set_controller_port_device) L.set_controller_port_device(0, RETRO_DEVICE_JOYPAD);
    load_saves();
    return HIVE_OK;
}

static hive_result l_get_av_info(hive_av_info *out) {
    out->video_mode = HIVE_VIDEO_SOFTWARE;
    out->pixel_format = HIVE_PIXEL_RGBX8888;
    out->base_width = L.av.geometry.base_width;
    out->base_height = L.av.geometry.base_height;
    out->aspect_ratio = L.av.geometry.aspect_ratio > 0 ? L.av.geometry.aspect_ratio : 0;
    out->fps = L.av.timing.fps > 1.0 ? L.av.timing.fps : 60.0;
    out->sample_rate = L.av.timing.sample_rate > 1.0 ? L.av.timing.sample_rate : 44100.0;
    return HIVE_OK;
}

static hive_result l_run_frame(void) {
    L.run();
    emit_audio();
    return HIVE_OK;
}

static void l_set_pad(uint32_t port, const hive_pad_state *s) {
    if (port >= PAD_PORTS) return;
    L.buttons[port] = s->buttons;
    memcpy(L.axes[port], s->axes, sizeof L.axes[port]);
}

static hive_result l_save_state(const char *path) {
    size_t n = L.serialize_size();
    if (!n) return HIVE_ERR_UNSUPPORTED;
    void *buf = malloc(n);
    if (!buf) return HIVE_ERR_INTERNAL;
    hive_result r = HIVE_ERR_INTERNAL;
    if (L.serialize(buf, n)) {
        FILE *f = fopen(path, "wb");
        r = f && fwrite(buf, 1, n, f) == n ? HIVE_OK : HIVE_ERR_IO;
        if (f && fclose(f) != 0) r = HIVE_ERR_IO;
    }
    free(buf);
    return r;
}

static hive_result l_load_state(const char *path) {
    FILE *f = fopen(path, "rb");
    if (!f) return HIVE_ERR_IO;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    void *buf = n > 0 ? malloc((size_t) n) : NULL;
    hive_result r = HIVE_ERR_IO;
    if (buf && fread(buf, 1, (size_t) n, f) == (size_t) n) {
        r = L.unserialize(buf, (size_t) n) ? HIVE_OK : HIVE_ERR_CONTENT;
    }
    fclose(f);
    free(buf);
    return r;
}

static hive_result l_set_option(const char *key, const char *value) {
    var_t *v = var_find(key);
    if (!v && !(v = var_add(key))) return HIVE_ERR_INTERNAL;
    free(v->value);
    v->value = strdup(value);
    L.vars_dirty = 1;
    return HIVE_OK;
}

static hive_result l_reset(void) {
    L.reset();
    return HIVE_OK;
}

static hive_result l_flush_saves(void) {
    return flush_saves();
}

static void l_unload(void) {
    if (L.loaded) {
        flush_saves();
        L.unload_game();
        L.loaded = 0;
    }
    free(L.rom);
    L.rom = NULL;
    if (L.staged[0]) {
        unlink(L.staged);
        L.staged[0] = 0;
    }
}

static void l_shutdown(void) {
    if (L.initialised) {
        L.deinit();
        L.initialised = 0;
    }
    free(L.frame);
    L.frame = NULL;
    L.frame_cap = 0;
    vars_free();
    L.has_disk = 0;
}

static hive_result l_set_pointer(int down, int x, int y) {
    L.ptr_down = down;
    L.ptr_x = x;
    L.ptr_y = y;
    return HIVE_OK;
}

static hive_result l_next_disc(int *index, int *count) {
    if (!L.has_disk || !L.disk.get_num_images || !L.disk.set_image_index || !L.disk.set_eject_state) return HIVE_ERR_UNSUPPORTED;
    unsigned n = L.disk.get_num_images();
    if (n < 2) return HIVE_ERR_UNSUPPORTED;
    unsigned next = (L.disk.get_image_index() + 1) % n;
    L.disk.set_eject_state(true);
    L.disk.set_image_index(next);
    L.disk.set_eject_state(false);
    *index = (int) next;
    *count = (int) n;
    return HIVE_OK;
}

/* ---- entry ---- */

#define SYM(field, name) do { *(void **) &L.field = dlsym(lib, name); if (!L.field) { LOG(ANDROID_LOG_ERROR, "libretro core lacks %s", name); return NULL; } } while (0)

int hive_is_libretro(void *lib) {
    return dlsym(lib, "retro_run") != NULL;
}

const hive_cell_api *hive_libretro_open(void *lib) {
    memset(&L, 0, sizeof L);
    L.lib = lib;
    SYM(api_version, "retro_api_version");
    SYM(init, "retro_init");
    SYM(deinit, "retro_deinit");
    SYM(reset, "retro_reset");
    SYM(run, "retro_run");
    SYM(unload_game, "retro_unload_game");
    SYM(get_system_info, "retro_get_system_info");
    SYM(get_system_av_info, "retro_get_system_av_info");
    SYM(set_environment, "retro_set_environment");
    SYM(set_video_refresh, "retro_set_video_refresh");
    SYM(set_audio_sample, "retro_set_audio_sample");
    SYM(set_audio_sample_batch, "retro_set_audio_sample_batch");
    SYM(set_input_poll, "retro_set_input_poll");
    SYM(set_input_state, "retro_set_input_state");
    SYM(serialize_size, "retro_serialize_size");
    SYM(serialize, "retro_serialize");
    SYM(unserialize, "retro_unserialize");
    SYM(load_game, "retro_load_game");
    SYM(get_memory_data, "retro_get_memory_data");
    SYM(get_memory_size, "retro_get_memory_size");
    *(void **) &L.set_controller_port_device = dlsym(lib, "retro_set_controller_port_device"); /* optional here */
    if (L.api_version() != RETRO_API_VERSION) {
        LOG(ANDROID_LOG_ERROR, "libretro core speaks API %u, Hive speaks %u", L.api_version(), (unsigned) RETRO_API_VERSION);
        return NULL;
    }
    memset(&API, 0, sizeof API);
    API.struct_size = sizeof API;
    API.abi_version = HIVE_ABI_VERSION;
    API.cell_id = "libretro";
    API.cell_version = "libretro";
    API.init = l_init;
    API.load = l_load;
    API.get_av_info = l_get_av_info;
    API.run_frame = l_run_frame;
    API.set_pad = l_set_pad;
    API.save_state = l_save_state;
    API.load_state = l_load_state;
    API.set_option = l_set_option;
    API.reset = l_reset;
    API.flush_saves = l_flush_saves;
    API.unload = l_unload;
    API.shutdown = l_shutdown;
    API.set_pointer = l_set_pointer;
    API.next_disc = l_next_disc;
    return &API;
}
