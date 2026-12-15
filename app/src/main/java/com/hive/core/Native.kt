package com.hive.core

import android.view.Surface

/** JNI bridge to hive_bridge.c. Every call except nSetSurface/nSetPad/nSetPaused/nStateRequest/nStateResult/nStop belongs to the emulation thread. */
object Native {
    init {
        System.loadLibrary("hive_bridge")
    }

    @JvmStatic external fun nInit(cellLib: String, systemId: String, systemDir: String, saveDir: String, cacheDir: String, sharedDir: String): Int
    @JvmStatic external fun nLoad(fd: Int, name: String, path: String?): Int
    @JvmStatic external fun nSetOption(key: String, value: String): Int
    @JvmStatic external fun nSetSurface(surface: Surface?)
    @JvmStatic external fun nSetPad(buttons: Int, lx: Int, ly: Int)
    @JvmStatic external fun nSetPaused(paused: Boolean)
    /** A finger on the picture, x and y 0..32767 across it; only cells that define set_pointer (DS) use it. */
    @JvmStatic external fun nSetPointer(down: Boolean, x: Int, y: Int)
    /** Width / height of the cell's picture; 0 before a game is loaded. Emulation thread, after the options. */
    @JvmStatic external fun nAspect(): Float
    /** 0 = queued, -1 = busy or no game running. The emulation thread runs it; poll nStateResult. */
    @JvmStatic external fun nStateRequest(save: Boolean, path: String): Int
    /** A hive_result, or [STATE_PENDING] until the request has run. */
    @JvmStatic external fun nStateResult(): Int
    const val STATE_PENDING = 1 shl 30
    /** Does the loaded cell swap discs (PlayStation)? */
    @JvmStatic external fun nCanSwapDisc(): Boolean
    /** Queues a swap to the next disc through the same mailbox as the state requests (poll [nStateResult]); then [nDiscInfo] = (index shl 8) or count. */
    @JvmStatic external fun nDiscRequest(): Int
    @JvmStatic external fun nDiscInfo(): Int
    /** Frames the cell has produced since the process started (any thread); the loading screen waits for it to grow. */
    @JvmStatic external fun nFrames(): Int
    @JvmStatic external fun nRun(): Int
    @JvmStatic external fun nStop()
    @JvmStatic external fun nShutdown()
}
