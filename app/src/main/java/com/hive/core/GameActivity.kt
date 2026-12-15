package com.hive.core

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipInputStream
import kotlin.math.abs

/** Plays one ROM. Declared with android:process=":emu", so the native emulator lives in its own process. */
class GameActivity : Activity(), SurfaceHolder.Callback {
    private var emu: Thread? = null
    private var keys = 0
    private var stick = 0
    private var padLx = 0 // physical left stick, N64 only
    private var padLy = 0
    private var touchKeys = 0
    private var touchLx = 0
    private var touchLy = 0
    private var analog = false
    private var system = ""
    private var cellId = ""
    private var touch: TouchControls? = null
    private var picture: AspectSurfaceView? = null
    @Volatile private var stateDir: File? = null
    private var slot = 1
    private var menu: AlertDialog? = null
    private val ui = Handler(Looper.getMainLooper())
    private var tempRom: File? = null
    private var zipEntryName: String? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE

        var uri = intent.data
        var name = uri?.let { displayName(it) }
        // arcade: the zip is the game (a ROM set named after its driver), so it is passed whole; found by its folder (neogeo/, arcade/...)
        val arcade = if (uri != null && name?.endsWith(".zip", ignoreCase = true) == true) arcadeSystem(uri) else null
        if (arcade == null && uri != null && name != null && name.endsWith(".zip", ignoreCase = true)) {
            // shortcut: extracted on the UI thread (ROM zips are small); a zip with several ROMs plays the first one
            val rom = unzipRom(uri)
            tempRom = rom
            uri = rom?.let { Uri.fromFile(it) }
            name = rom?.let { zipEntryName } ?: name
        }
        val system = arcade ?: name?.let { systemFor(it) }
        if (uri == null || name == null || system == null) {
            fail("ROM no soportada: ${name ?: uri}")
            return
        }

        val dev = devLibrary()
        val cellId = if (dev != null) "dev" else Hive.catalog(this).cellFor(system, intent.getStringExtra(EXTRA_CELL))
        if (cellId == null) {
            fail("No hay una cell instalada para $system. Instálala desde Comb.")
            return
        }
        this.system = system
        this.cellId = cellId
        analog = system == "n64"

        val view = AspectSurfaceView(this, when (system) { "gba" -> 240f / 160f; "nes" -> 256f / 240f; "snes" -> 1.306122f; "n64" -> 4f / 3f; "nds" -> 256f / 384f; "genesis", "mastersystem", "neogeo", "arcade" -> 4f / 3f; "gamegear" -> 10f / 9f; else -> 160f / 144f }) // nds: both screens stacked; the cell may say otherwise (side by side), read after the options. nes: square pixels, 8:7 pixel aspect not applied. snes: 512x448 at 8:7 pixels (NTSC; shortcut: PAL would be 1.584, read it from av_info if a PAL game looks wrong)
        picture = view
        view.holder.addCallback(this)
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            val controls = TouchControls(this@GameActivity, system, { openMenu() }) { keys, lx, ly ->
                touchKeys = keys
                touchLx = lx
                touchLy = ly
                push()
            }
            controls.onPointer = { down, x, y -> Native.nSetPointer(down, x, y) }
            controls.videoRect = { RectF(view.left.toFloat(), view.top.toFloat(), view.right.toFloat(), view.bottom.toFloat()) }
            controls.shown = touchWanted()
            touch = controls
            addView(controls, FrameLayout.LayoutParams(-1, -1))
        })
        startEmulation(uri, name, system, cellId, dev)
    }

    /** Debug builds only: run the library at this path (inside the app files) instead of an installed cell, to try a cell without publishing it. */
    private fun devLibrary(): File? {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val f = intent.getStringExtra(EXTRA_LIB)?.let { File(it) } ?: return null
        return f.takeIf { it.canonicalPath.startsWith(filesDir.canonicalPath) && it.isFile }
    }

    private fun startEmulation(uri: Uri, name: String, system: String, cellId: String, dev: File?) {
        val rom = openRom(uri)
        val romPath = if (uri.scheme == "file" && tempRom == null) uri.path else null // a zip entry is a temp file that is deleted next line
        tempRom?.delete() // the descriptor stays valid after the file is unlinked
        if (rom == null) {
            fail("No se pudo abrir la ROM")
            return
        }
        // beginLaunch rolls the cell back if its previous launch died before reporting stable
        val store = Hive.store(this)
        val launch = if (dev != null) null else store.beginLaunch(cellId)
        if (dev == null && launch == null) {
            rom.close()
            fail("La cell $cellId ya no está instalada")
            return
        }
        launch?.rolledBackFrom?.let {
            Toast.makeText(this, "$cellId $it falló al arrancar; vuelvo a ${launch.version}", Toast.LENGTH_LONG).show()
        }
        // still alive after STABLE_MS: this version works. A crash before that leaves the marker behind.
        if (launch != null) window.decorView.postDelayed({ store.endLaunch(cellId) }, STABLE_MS)
        val systemDir = File(filesDir, "system").apply { mkdirs() }
        emu = Thread({
            // hashed here, off the UI thread, on a dup of the descriptor (closing it leaves the cell's alone) by position (the offset stays put)
            val gameId = ParcelFileDescriptor.dup(rom.fileDescriptor).use { GameId.of(FileInputStream(it.fileDescriptor).channel) }
            val saveDir = GameId.saveDir(File(filesDir, "saves"), system, gameId, name)
            stateDir = saveDir
            var rc = Native.nInit((dev ?: launch!!.library).path, system, systemDir.path, saveDir.path, cacheDir.path, File(saveDir.parentFile, "shared").also { it.mkdirs() }.path)
            if (rc == 0) rc = Native.nLoad(rom.fd, name, romPath)
            rom.close()
            if (rc == 0 && launch != null) { // the user's settings for this cell, before the first frame
                val options = Hive.options(this)
                for ((k, v) in options.forLaunch(cellId, store.manifest(cellId, launch.version), system)) {
                    val r = Native.nSetOption(k, v)
                    if (r != 0 && r != -3) Log.w(TAG, "option $k=$v rejected by the cell ($r)") // -3: the cell does not know it
                }
            }
            if (rc == 0) { // the cell may have changed its picture size with an option
                val aspect = Native.nAspect()
                if (aspect > 0f) runOnUiThread { picture?.aspect = aspect }
            }
            if (rc == 0) rc = Native.nRun()
            Native.nShutdown()
            if (launch != null) store.endLaunch(cellId) // reaching here means the process did not crash; an error return is not a crash
            if (rc != 0) {
                Log.e(TAG, "emulation ended with $rc")
                runOnUiThread { fail("Error del emulador: $rc") }
            }
        }, "hive-emu").also { it.start() }
    }

    /** First entry of the zip that a supported system plays, copied to the cache; null if there is none. */
    private fun unzipRom(uri: Uri): File? = try {
        contentResolver.openInputStream(uri)?.let { ZipInputStream(it) }?.use { zip ->
            generateSequence { zip.nextEntry }.firstOrNull { !it.isDirectory && systemFor(it.name) != null }?.let { e ->
                zipEntryName = e.name.substringAfterLast('/')
                File(cacheDir, "rom." + e.name.substringAfterLast('.')).also { f -> f.outputStream().use { zip.copyTo(it) } }
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "unzip $uri", e)
        null
    }

    private fun openRom(uri: Uri): ParcelFileDescriptor? = try {
        if (uri.scheme == "file") {
            ParcelFileDescriptor.open(File(uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY)
        } else {
            contentResolver.openFileDescriptor(uri, "r")
        }
    } catch (e: Exception) {
        Log.e(TAG, "open $uri", e)
        null
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "content") {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        }
        return uri.lastPathSegment
    }

    /** The system of an arcade zip, from the name of the folder it sits in (also for a document URI of the storage picker); null for any other zip. */
    private fun arcadeSystem(uri: Uri): String? =
        when (uri.path?.split('/', ':')?.dropLast(1)?.lastOrNull()?.lowercase()) {
            "neogeo" -> "neogeo"
            "arcade" -> "arcade"
            else -> null
        }

    private fun systemFor(name: String): String? = when (name.substringAfterLast('.').lowercase()) {
        "nes" -> "nes"
        "sfc", "smc" -> "snes"
        "z64", "n64", "v64" -> "n64" // the core detects the byte order itself
        "gba" -> "gba"
        "nds" -> "nds"
        "md", "gen", "smd" -> "genesis" // not .bin: too ambiguous
        "sms" -> "mastersystem"
        "cue", "chd", "pbp", "m3u" -> "psx" // not .bin or .iso: too ambiguous
        "gg" -> "gamegear"
        "gbc" -> "gbc"
        "gb" -> "gb"
        else -> null
    }

    private fun fail(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Native.nSetSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Native.nSetSurface(null)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val bit = Pad.bit(event.keyCode)
        if (bit == 0) return super.dispatchKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> keys = keys or bit
            KeyEvent.ACTION_UP -> keys = keys and bit.inv()
        }
        push()
        return true
    }

    /** Physical, touch and stick inputs together; the touch stick wins when it is being used. */
    private fun push() {
        val touching = touchLx != 0 || touchLy != 0
        Native.nSetPad(keys or stick or touchKeys, if (touching) touchLx else padLx, if (touching) touchLy else padLy)
    }

    /** D-pad reported as a hat axis, and the left stick, both act as the d-pad. */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.source and InputDevice.SOURCE_JOYSTICK == 0 || event.action != MotionEvent.ACTION_MOVE) {
            return super.onGenericMotionEvent(event)
        }
        // N64 has a real analog stick: the left stick goes through as such and only the hat is the d-pad
        val x = if (analog) event.getAxisValue(MotionEvent.AXIS_HAT_X) else strongest(event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_X))
        val y = if (analog) event.getAxisValue(MotionEvent.AXIS_HAT_Y) else strongest(event.getAxisValue(MotionEvent.AXIS_HAT_Y), event.getAxisValue(MotionEvent.AXIS_Y))
        stick = (if (x < -DEADZONE) Pad.LEFT else 0) or (if (x > DEADZONE) Pad.RIGHT else 0) or
            (if (y < -DEADZONE) Pad.UP else 0) or (if (y > DEADZONE) Pad.DOWN else 0)
        padLx = if (analog) (event.getAxisValue(MotionEvent.AXIS_X) * 32767).toInt() else 0
        padLy = if (analog) (event.getAxisValue(MotionEvent.AXIS_Y) * 32767).toInt() else 0
        push()
        return true
    }

    /** Touch controls show by default only when no physical pad is connected; the menu can force either way. */
    private fun touchWanted(): Boolean {
        val saved = getSharedPreferences("hive_ui", MODE_PRIVATE)
        if (saved.contains("touch")) return saved.getBoolean("touch", true)
        return InputDevice.getDeviceIds().none { id ->
            InputDevice.getDevice(id)?.let { it.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD } == true
        }
    }

    private fun stateFile() = stateDir?.let { File(it, "state-$cellId-$slot.sav") }

    /** Pauses the game and lists what the player can do. Back opens it too, so it works without a touch screen. */
    private fun openMenu() {
        if (menu != null || isFinishing) return
        Native.nSetPaused(true)
        val showing = touch?.shown == true
        val entries = mutableListOf<Pair<String, () -> Unit>>(
            "Continuar" to {},
            "Guardar estado (ranura $slot)" to { stateCommand(true) },
            "Cargar estado (ranura $slot)" to { stateCommand(false) },
            "Cambiar de ranura" to { slot = slot % SLOTS + 1; ui.post { openMenu() } }) // after this dialog's dismissal has run
        if (Native.nCanSwapDisc()) entries += "Cambiar de disco" to { discCommand() }
        entries += (if (showing) "Ocultar controles táctiles" else "Mostrar controles táctiles") to {
            getSharedPreferences("hive_ui", MODE_PRIVATE).edit().putBoolean("touch", !showing).apply()
            touch?.shown = !showing
        }
        entries += "Salir del juego" to { finish() }
        menu = AlertDialog.Builder(this).setTitle("Hive").setItems(entries.map { it.first }.toTypedArray()) { _, which ->
            entries[which].second()
        }.setOnDismissListener {
            menu = null
            Native.nSetPaused(false)
        }.show()
    }

    /** Queues the request for the emulation thread, which runs it even while paused, and reports when it is done. */
    private fun stateCommand(save: Boolean) {
        val file = stateFile()
        if (file == null || Native.nStateRequest(save, file.path) != 0) {
            Toast.makeText(this, "Ahora no se puede " + (if (save) "guardar" else "cargar") + " el estado", Toast.LENGTH_SHORT).show()
            return
        }
        if (!save && !file.exists()) Log.i(TAG, "load of a missing state file; the cell will refuse it")
        var waited = 0
        val poll = object : Runnable {
            override fun run() {
                val rc = Native.nStateResult()
                if (rc == Native.STATE_PENDING && waited < STATE_WAIT_MS) {
                    waited += 100
                    ui.postDelayed(this, 100)
                    return
                }
                val what = if (save) "Estado guardado" else "Estado cargado"
                Toast.makeText(this@GameActivity,
                    if (rc == 0) "$what (ranura $slot)" else if (rc == Native.STATE_PENDING) "El emulador no respondió" else "No se pudo ${if (save) "guardar" else "cargar"} el estado ($rc)",
                    Toast.LENGTH_SHORT).show()
            }
        }
        ui.postDelayed(poll, 100)
    }

    /** Asks the cell to put the next disc in and says which one, or why it could not. */
    private fun discCommand() {
        if (Native.nDiscRequest() != 0) {
            Toast.makeText(this, "Ahora no se puede cambiar de disco", Toast.LENGTH_SHORT).show()
            return
        }
        var waited = 0
        val poll = object : Runnable {
            override fun run() {
                val rc = Native.nStateResult()
                if (rc == Native.STATE_PENDING && waited < STATE_WAIT_MS) {
                    waited += 100
                    ui.postDelayed(this, 100)
                    return
                }
                val info = Native.nDiscInfo()
                Toast.makeText(this@GameActivity, when (rc) {
                    0 -> "Disco ${(info shr 8) + 1} de ${info and 0xff}"
                    -3 -> "Este juego tiene un solo disco"
                    Native.STATE_PENDING -> "El emulador no respondió"
                    else -> "No se pudo cambiar de disco ($rc)"
                }, Toast.LENGTH_SHORT).show()
            }
        }
        ui.postDelayed(poll, 100)
    }

    @Deprecated("Back opens the menu; leaving is done from there")
    override fun onBackPressed() = openMenu()

    private fun strongest(a: Float, b: Float) = if (abs(a) >= abs(b)) a else b

    /** The game ends when the Activity leaves the screen. */
    override fun onStop() {
        super.onStop()
        menu?.dismiss()
        Native.nStop()
        emu?.join(2000)
        finish()
    }

    companion object {
        /** Optional: id of the installed cell to use for this game. Ignored if that cell is not installed or does not serve the system. */
        const val EXTRA_CELL = "com.hive.extra.CELL"
        /** Debug builds only: absolute path of a cell library under filesDir to run directly. */
        const val EXTRA_LIB = "com.hive.extra.LIB"
        private const val TAG = "hive"
        private const val STABLE_MS = 3000L // shortcut: a crash later than this is not blamed on the cell version
        private const val DEADZONE = 0.5f
        private const val SLOTS = 3
        private const val STATE_WAIT_MS = 15000
    }
}

/** SurfaceView that keeps the console's aspect ratio inside whatever space it is given. */
class AspectSurfaceView(context: Context, aspect: Float) : SurfaceView(context) {
    var aspect = aspect
        set(v) { if (v != field) { field = v; requestLayout() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val maxH = MeasureSpec.getSize(heightMeasureSpec)
        var w = maxW
        var h = (w / aspect).toInt()
        if (h > maxH) {
            h = maxH
            w = (h * aspect).toInt()
        }
        setMeasuredDimension(w, h)
    }
}
