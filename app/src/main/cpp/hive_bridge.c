/*
 * hive_bridge.c - JNI bridge between the Android game Activity and a Hive cell.
 *
 * Implements the HOST side of hive-abi: loads the cell library, gives it the host
 * callbacks (video to an ANativeWindow, audio to AAudio) and drives run_frame().
 * One cell per process (the Activity runs in the :emu process), so state is global.
 * Threading: every cell call except the video/audio callbacks' own work happens on the
 * single emulation thread that calls nInit/nLoad/nRun/nShutdown. The UI thread only
 * touches the window (under window_lock), the pad word and the stop flag.
 * HIVE_VIDEO_SURFACE cells draw by themselves: the bridge never touches the window for them,
 * it only hands it over through set_surface(), always from the emulation thread (top of the
 * run loop), and holds window_lock meanwhile so the UI thread cannot release it mid-call.
 */
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

#include "hive_abi.h"
#include "libretro_host.h"

#define LOG(prio, ...) __android_log_print(prio, "hive", __VA_ARGS__)

enum { ERR_DLOPEN = -100, ERR_SYMBOL = -101, ERR_ABI = -102 };

static struct {
    void *lib;
    const hive_cell_api *api;
    hive_av_info av;
    ANativeWindow *window;
    ANativeWindow *geometry_window; /* window the buffer geometry was last applied to */
    int geometry_w, geometry_h;
    AAudioStream *audio;
    atomic_uint pad;
    atomic_int axis_x, axis_y; /* left stick, -32768..32767 */
    atomic_int paused;
    atomic_int ptr_down, ptr_x, ptr_y; /* finger on the video frame, x and y 0..32767 (hive_cell_api.set_pointer) */
    atomic_int stop;
    atomic_int running;
    int surface_dirty; /* window changed and set_surface() not yet called; under window_lock */
} G;
static pthread_mutex_t window_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t surface_cv = PTHREAD_COND_INITIALIZER;

/* A save/load-state request from the UI, run by the emulation thread at the top of its loop (cells are single-threaded). */
enum { STATE_NONE = 0, STATE_SAVE = 1, STATE_LOAD = 2, STATE_DISC = 3, STATE_PENDING = 1 << 30 };
static atomic_int disc_info; /* after a disc swap: (index << 8) | count */
static pthread_mutex_t cmd_lock = PTHREAD_MUTEX_INITIALIZER;
static int cmd_op;
static char cmd_path[1024];
static atomic_int cmd_rc = STATE_NONE;
static atomic_uint total_frames; /* frames the cell has produced since the process started: the loading screen leaves when it grows */

static int surface_mode(void) {
    return G.api && G.av.video_mode == HIVE_VIDEO_SURFACE;
}

/* Emulation thread only. */
static void surface_apply(void) {
    pthread_mutex_lock(&window_lock);
    if (G.surface_dirty) {
        hive_surface s = { sizeof s, HIVE_SURFACE_NONE, NULL, 0, 0 };
        if (G.window) {
            s.type = HIVE_SURFACE_ANDROID_NATIVE_WINDOW;
            s.handle = G.window;
            s.width = (uint32_t) ANativeWindow_getWidth(G.window);
            s.height = (uint32_t) ANativeWindow_getHeight(G.window);
        }
        if (G.api->set_surface) {
            G.api->set_surface(&s);
        }
        G.surface_dirty = 0;
        pthread_cond_broadcast(&surface_cv);
    }
    pthread_mutex_unlock(&window_lock);
}

static void on_log(void *user, hive_log_level level, const char *message) {
    (void) user;
    LOG(ANDROID_LOG_DEBUG + (int) level, "%s", message); /* DEBUG..ERROR are consecutive */
}

static void on_video(void *user, const void *data, uint32_t w, uint32_t h, size_t pitch) {
    (void) user;
    pthread_mutex_lock(&window_lock);
    if (G.window) {
        if (G.geometry_window != G.window || G.geometry_w != (int) w || G.geometry_h != (int) h) {
            ANativeWindow_setBuffersGeometry(G.window, (int32_t) w, (int32_t) h, WINDOW_FORMAT_RGBX_8888);
            G.geometry_window = G.window;
            G.geometry_w = (int) w;
            G.geometry_h = (int) h;
        }
        ANativeWindow_Buffer buf;
        if (ANativeWindow_lock(G.window, &buf, NULL) == 0) {
            uint32_t rows = h < (uint32_t) buf.height ? h : (uint32_t) buf.height;
            size_t row_bytes = (w < (uint32_t) buf.width ? w : (uint32_t) buf.width) * 4;
            for (uint32_t y = 0; y < rows; y++) {
                memcpy((uint8_t *) buf.bits + (size_t) y * buf.stride * 4, (const uint8_t *) data + y * pitch, row_bytes);
            }
            ANativeWindow_unlockAndPost(G.window);
        }
    }
    pthread_mutex_unlock(&window_lock);
}

static void audio_close(void) {
    if (G.audio) {
        AAudioStream_requestStop(G.audio);
        AAudioStream_close(G.audio);
        G.audio = NULL;
    }
}

static void audio_open(int32_t rate) {
    AAudioStreamBuilder *b = NULL;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) {
        return;
    }
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setSampleRate(b, rate);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
    AAudioStream *s = NULL;
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) {
        LOG(ANDROID_LOG_WARN, "AAudio open failed (%s); pacing by clock, no sound", AAudio_convertResultToText(r));
        return;
    }
    AAudioStream_setBufferSizeInFrames(s, AAudioStream_getFramesPerBurst(s) * 4);
    AAudioStream_requestStart(s);
    G.audio = s;
}

/* Blocking write: when the device buffer is full this is what paces the emulation. */
static void on_audio(void *user, const int16_t *samples, size_t frames) {
    (void) user;
    if (!G.audio) {
        return;
    }
    aaudio_result_t r = AAudioStream_write(G.audio, samples, (int32_t) frames, 100 * 1000000LL);
    if (r < 0) {
        LOG(ANDROID_LOG_WARN, "AAudio write failed (%s); falling back to clock pacing", AAudio_convertResultToText(r));
        audio_close();
    }
}

static int64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t) t.tv_sec * 1000000000LL + t.tv_nsec;
}

JNIEXPORT jint JNICALL Java_com_hive_core_Native_nInit(JNIEnv *env, jclass cls, jstring jlib, jstring jsystem,
                                                       jstring jsystem_dir, jstring jsave_dir, jstring jcache_dir, jstring jshared_dir) {
    (void) cls;
    const char *lib = (*env)->GetStringUTFChars(env, jlib, NULL);
    const char *system = (*env)->GetStringUTFChars(env, jsystem, NULL);
    const char *system_dir = (*env)->GetStringUTFChars(env, jsystem_dir, NULL);
    const char *save_dir = (*env)->GetStringUTFChars(env, jsave_dir, NULL);
    const char *cache_dir = (*env)->GetStringUTFChars(env, jcache_dir, NULL);
    const char *shared_dir = (*env)->GetStringUTFChars(env, jshared_dir, NULL);
    jint rc = 0;

    atomic_store(&G.stop, 0);
    atomic_store(&G.pad, 0);
    atomic_store(&G.axis_x, 0);
    atomic_store(&G.axis_y, 0);
    atomic_store(&G.paused, 0);
    cmd_op = STATE_NONE;
    if (!G.lib) {
        G.lib = dlopen(lib, RTLD_NOW | RTLD_LOCAL);
        if (!G.lib) {
            LOG(ANDROID_LOG_ERROR, "dlopen(%s): %s", lib, dlerror());
            rc = ERR_DLOPEN;
        } else {
            hive_cell_entry_fn entry = (hive_cell_entry_fn) dlsym(G.lib, HIVE_CELL_ENTRY_SYMBOL);
            if (!entry && hive_is_libretro(G.lib)) {
                /* a libretro core: Hive drives it through its own adapter, which presents the hive_cell_api */
                if (!(G.api = hive_libretro_open(G.lib))) {
                    rc = ERR_ABI;
                }
            } else if (!entry) {
                rc = ERR_SYMBOL;
            } else if (!(G.api = entry(HIVE_ABI_VERSION))) {
                LOG(ANDROID_LOG_ERROR, "cell does not speak hive-abi %u", HIVE_ABI_VERSION);
                rc = ERR_ABI;
            }
        }
    }
    if (rc == 0) {
        hive_host host = { sizeof host, HIVE_ABI_VERSION, NULL, on_log, on_video, on_audio };
        hive_init_params params = { sizeof params, system, system_dir, save_dir, cache_dir, shared_dir };
        rc = G.api->init(&host, &params);
        if (rc == 0) {
            LOG(ANDROID_LOG_INFO, "cell %s %s ready for %s", G.api->cell_id, G.api->cell_version, system);
        }
    }

    (*env)->ReleaseStringUTFChars(env, jlib, lib);
    (*env)->ReleaseStringUTFChars(env, jsystem, system);
    (*env)->ReleaseStringUTFChars(env, jsystem_dir, system_dir);
    (*env)->ReleaseStringUTFChars(env, jsave_dir, save_dir);
    (*env)->ReleaseStringUTFChars(env, jcache_dir, cache_dir);
    (*env)->ReleaseStringUTFChars(env, jshared_dir, shared_dir);
    return rc;
}

/* The caller keeps ownership of fd (the cell dups it). jpath is the file's own path when it has one (a file: URI), else null:
 * a disc sheet (.cue) names its data files by relative path, so a cell for discs needs it. */
JNIEXPORT jint JNICALL Java_com_hive_core_Native_nLoad(JNIEnv *env, jclass cls, jint fd, jstring jname, jstring jpath) {
    (void) cls;
    const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
    const char *path = jpath ? (*env)->GetStringUTFChars(env, jpath, NULL) : NULL;
    hive_content content = { sizeof content, path, fd, name };
    jint rc = G.api->load(&content);
    if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    (*env)->ReleaseStringUTFChars(env, jname, name);
    if (rc == 0) {
        memset(&G.av, 0, sizeof G.av);
        G.av.struct_size = sizeof G.av;
        rc = G.api->get_av_info(&G.av);
    }
    if (rc == 0) {
        audio_open((int32_t) G.av.sample_rate);
        pthread_mutex_lock(&window_lock);
        G.surface_dirty = 1; /* a new cell instance has no surface yet */
        pthread_mutex_unlock(&window_lock);
    }
    return rc;
}

/* Emulation thread, after nLoad and before nRun. */
JNIEXPORT jint JNICALL Java_com_hive_core_Native_nSetOption(JNIEnv *env, jclass cls, jstring jkey, jstring jvalue) {
    (void) cls;
    if (!G.api || !G.api->set_option) return HIVE_ERR_UNSUPPORTED;
    const char *key = (*env)->GetStringUTFChars(env, jkey, NULL);
    const char *value = (*env)->GetStringUTFChars(env, jvalue, NULL);
    jint rc = G.api->set_option(key, value);
    (*env)->ReleaseStringUTFChars(env, jkey, key);
    (*env)->ReleaseStringUTFChars(env, jvalue, value);
    if (rc == 0) { /* an option can change the frame size (DS screen layout): read it again */
        hive_av_info av = { sizeof av };
        if (G.api->get_av_info(&av) == 0) G.av = av;
    }
    return rc;
}

/* Width / height of the picture the cell presents (its aspect_ratio when it sets one). 0 before a game is loaded. */
JNIEXPORT jfloat JNICALL Java_com_hive_core_Native_nAspect(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    if (G.av.aspect_ratio > 0) return G.av.aspect_ratio;
    return G.av.base_height ? (jfloat) G.av.base_width / (jfloat) G.av.base_height : 0;
}

JNIEXPORT void JNICALL Java_com_hive_core_Native_nSetPointer(JNIEnv *env, jclass cls, jboolean down, jint x, jint y) {
    (void) env;
    (void) cls;
    atomic_store(&G.ptr_x, x);
    atomic_store(&G.ptr_y, y);
    atomic_store(&G.ptr_down, down ? 1 : 0);
}

JNIEXPORT void JNICALL Java_com_hive_core_Native_nSetSurface(JNIEnv *env, jclass cls, jobject surface) {
    (void) cls;
    pthread_mutex_lock(&window_lock);
    if (G.window) {
        ANativeWindow_release(G.window);
        G.window = NULL;
    }
    G.geometry_window = NULL;
    if (surface) {
        G.window = ANativeWindow_fromSurface(env, surface);
    }
    G.surface_dirty = 1;
    if (!surface && atomic_load(&G.running) && surface_mode()) {
        /* The cell must stop drawing before the Surface goes away: wait until the emulation thread has seen it. */
        struct timespec until;
        clock_gettime(CLOCK_REALTIME, &until);
        until.tv_sec += 1; /* shortcut: a stuck cell is not waited on for more than 1 s */
        while (G.surface_dirty && pthread_cond_timedwait(&surface_cv, &window_lock, &until) == 0) {
        }
    }
    pthread_mutex_unlock(&window_lock);
}

JNIEXPORT void JNICALL Java_com_hive_core_Native_nSetPad(JNIEnv *env, jclass cls, jint buttons, jint lx, jint ly) {
    (void) env;
    (void) cls;
    atomic_store(&G.pad, (unsigned) buttons);
    atomic_store(&G.axis_x, lx);
    atomic_store(&G.axis_y, ly);
}

JNIEXPORT void JNICALL Java_com_hive_core_Native_nSetPaused(JNIEnv *env, jclass cls, jboolean paused) {
    (void) env;
    (void) cls;
    atomic_store(&G.paused, paused ? 1 : 0);
}

/* UI thread. 0 = queued (poll nStateResult), -1 = another request is still running or no game is running. */
JNIEXPORT jint JNICALL Java_com_hive_core_Native_nStateRequest(JNIEnv *env, jclass cls, jboolean save, jstring jpath) {
    (void) cls;
    jint rc = -1;
    pthread_mutex_lock(&cmd_lock);
    if (cmd_op == STATE_NONE && atomic_load(&G.running) && atomic_load(&cmd_rc) != STATE_PENDING) {
        const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
        strncpy(cmd_path, path, sizeof cmd_path - 1);
        cmd_path[sizeof cmd_path - 1] = 0;
        (*env)->ReleaseStringUTFChars(env, jpath, path);
        cmd_op = save ? STATE_SAVE : STATE_LOAD;
        atomic_store(&cmd_rc, STATE_PENDING);
        rc = 0;
    }
    pthread_mutex_unlock(&cmd_lock);
    return rc;
}

/* UI thread: does the loaded cell define next_disc (appended after v1)? */
JNIEXPORT jboolean JNICALL Java_com_hive_core_Native_nCanSwapDisc(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    const hive_cell_api *api = G.api;
    return api && api->struct_size >= offsetof(hive_cell_api, next_disc) + sizeof api->next_disc && api->next_disc ? JNI_TRUE : JNI_FALSE;
}

/* UI thread. Same mailbox as the state requests: 0 = queued (poll nStateResult, then nDiscInfo), -1 = busy or no game. */
JNIEXPORT jint JNICALL Java_com_hive_core_Native_nDiscRequest(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    jint rc = -1;
    pthread_mutex_lock(&cmd_lock);
    if (cmd_op == STATE_NONE && atomic_load(&G.running) && atomic_load(&cmd_rc) != STATE_PENDING) {
        cmd_op = STATE_DISC;
        atomic_store(&cmd_rc, STATE_PENDING);
        rc = 0;
    }
    pthread_mutex_unlock(&cmd_lock);
    return rc;
}

JNIEXPORT jint JNICALL Java_com_hive_core_Native_nDiscInfo(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    return atomic_load(&disc_info);
}

/* Frames produced so far (any thread). */
JNIEXPORT jint JNICALL Java_com_hive_core_Native_nFrames(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    return (jint) atomic_load(&total_frames);
}

/* A hive_result once the request ran, or STATE_PENDING (1 << 30) while it has not. */
JNIEXPORT jint JNICALL Java_com_hive_core_Native_nStateResult(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    return atomic_load(&cmd_rc);
}

/* Runs until nStop() or an error. Returns a hive_result. */
JNIEXPORT jint JNICALL Java_com_hive_core_Native_nRun(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    const hive_cell_api *api = G.api;
    int64_t frame_ns = (int64_t) (1e9 / (G.av.fps > 1.0 ? G.av.fps : 60.0));
    int64_t next = now_ns();
    int64_t report = next;
    unsigned frames = 0;
    jint rc = 0;
    atomic_store(&G.running, 1);
    while (!atomic_load(&G.stop)) {
        if (surface_mode()) {
            surface_apply();
        }
        int op;
        char path[sizeof cmd_path];
        pthread_mutex_lock(&cmd_lock);
        op = cmd_op;
        memcpy(path, cmd_path, sizeof path);
        cmd_op = STATE_NONE;
        pthread_mutex_unlock(&cmd_lock);
        if (op != STATE_NONE) {
            hive_result r;
            if (op == STATE_DISC) {
                int index = 0, count = 0;
                r = api->struct_size >= offsetof(hive_cell_api, next_disc) + sizeof api->next_disc && api->next_disc
                        ? api->next_disc(&index, &count) : HIVE_ERR_UNSUPPORTED;
                if (r == HIVE_OK) atomic_store(&disc_info, (index << 8) | (count & 0xff));
                LOG(ANDROID_LOG_INFO, "disc swap -> %d (%d of %d)", (int) r, index + 1, count);
            } else {
                r = op == STATE_SAVE ? (api->save_state ? api->save_state(path) : HIVE_ERR_UNSUPPORTED)
                                     : (api->load_state ? api->load_state(path) : HIVE_ERR_UNSUPPORTED);
                LOG(ANDROID_LOG_INFO, "state %s -> %d", op == STATE_SAVE ? "save" : "load", (int) r);
            }
            atomic_store(&cmd_rc, (int) r);
            next = now_ns(); /* the clock pacing must not try to catch up the time spent */
        }
        if (atomic_load(&G.paused)) { /* the menu is open: no frames, audio goes quiet */
            struct timespec nap = { 0, 10 * 1000000L };
            nanosleep(&nap, NULL);
            next = now_ns();
            continue;
        }
        hive_pad_state pad = { sizeof pad, atomic_load(&G.pad), { 0 } };
        pad.axes[HIVE_AXIS_LX] = (int16_t) atomic_load(&G.axis_x);
        pad.axes[HIVE_AXIS_LY] = (int16_t) atomic_load(&G.axis_y);
        api->set_pad(0, &pad);
        /* set_pointer was appended after v1: only a cell built with it (struct_size covers the member) is called */
        if (api->struct_size >= offsetof(hive_cell_api, set_pointer) + sizeof api->set_pointer && api->set_pointer) {
            api->set_pointer(atomic_load(&G.ptr_down), atomic_load(&G.ptr_x), atomic_load(&G.ptr_y));
        }
        rc = api->run_frame();
        if (rc != HIVE_OK) {
            break;
        }
        frames++;
        atomic_fetch_add(&total_frames, 1);
        int64_t t = now_ns();
        if (t - report >= 1000000000LL) {
            LOG(ANDROID_LOG_INFO, "%u fps, paced by %s", frames, G.audio ? "audio" : "clock");
            frames = 0;
            report = t;
        }
        if (!G.audio) { /* no audio clock: pace by time */
            next += frame_ns;
            int64_t now = now_ns();
            if (next < now) {
                next = now; /* fell behind (or audio just dropped): do not try to catch up */
            } else {
                struct timespec t = { (time_t) (next / 1000000000LL), (long) (next % 1000000000LL) };
                clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL);
            }
        }
    }
    atomic_store(&G.running, 0);
    return rc;
}

JNIEXPORT void JNICALL Java_com_hive_core_Native_nStop(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    atomic_store(&G.stop, 1);
}

JNIEXPORT void JNICALL Java_com_hive_core_Native_nShutdown(JNIEnv *env, jclass cls) {
    (void) env;
    (void) cls;
    if (G.api) {
        G.api->unload();
        G.api->shutdown();
    }
    audio_close();
    /* The :emu process outlives the game, and the next one may run another version of the cell. */
    if (G.lib) {
        dlclose(G.lib);
    }
    G.lib = NULL;
    G.api = NULL;
}
