/*
 *     Copyright (C) 2022  Filippo Scognamiglio
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     Minimal port of LibretroDroid 0.14.0 GLRetroView for PriSynxGames: no androidx lifecycle /
 *     coroutines (the host app classes are not guaranteed), explicit create/stop instead.
 *     The native side calls back refreshAspectRatio() and sendRumbleEvent(IFF) on this class.
 */

package com.swordfish.libretrodroid

import android.app.ActivityManager
import android.content.Context
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class GLRetroViewData {
    var coreFilePath: String? = null
    var gameFilePath: String? = null
    var systemDirectory: String = ""
    var savesDirectory: String = ""
    var variables: Array<Variable> = arrayOf()
    var saveRAMState: ByteArray? = null
    var shaderType: Int = LibretroDroid.SHADER_DEFAULT
    var preferLowLatencyAudio: Boolean = true
    var skipDuplicateFrames: Boolean = false
}

class GLRetroView(
    context: Context,
    private val data: GLRetroViewData,
    private val onError: (Int, String?) -> Unit,
) : GLSurfaceView(context) {

    private val openGLESVersion: Int = getGLESVersion(context)

    @Volatile private var isGameLoaded = false
    @Volatile private var isEmulationReady = false
    @Volatile private var isAborted = false
    @Volatile private var isCreated = false
    @Volatile private var glThread: Thread? = null
    @Volatile var isPaused = false
        private set

    /** Main thread: emulation is running for the first time. */
    var onReady: (() -> Unit)? = null
    /** Main thread: input received from a physical gamepad / joystick. */
    var onGamepadInput: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        preserveEGLContextOnPause = true
        setEGLContextClientVersion(openGLESVersion)
        setRenderer(Renderer())
        keepScreenOn = true
        isFocusable = true
        isFocusableInTouchMode = true
    }

    /** Must be called on the UI thread before the view is attached to a window. */
    fun create() = catchExceptions {
        @Suppress("DEPRECATION")
        val refreshRate = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.refreshRate
        LibretroDroid.create(
            openGLESVersion,
            data.coreFilePath,
            data.systemDirectory,
            data.savesDirectory,
            data.variables,
            GLRetroShader(data.shaderType),
            refreshRate,
            data.preferLowLatencyAudio,
            false,
            false,
            data.skipDuplicateFrames,
            null,
            Locale.getDefault().language
        )
        LibretroDroid.setRumbleEnabled(false)
        LibretroDroid.setViewportAlignment(0)
        isCreated = true
    }

    /** Main thread: SRAM recovered when the view is torn down without [shutdown]. */
    var onLateSram: ((ByteArray) -> Unit)? = null

    private fun destroyOnGlThread(withState: Boolean): Pair<ByteArray?, ByteArray?> {
        if (!isCreated) return Pair(null, null)
        var state: ByteArray? = null
        var sram: ByteArray? = null
        if (isGameLoaded && !isAborted) {
            if (withState) state = runCatching { LibretroDroid.serializeState() }.getOrNull()?.takeIf { it.isNotEmpty() }
            sram = runCatching { LibretroDroid.serializeSRAM() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        isCreated = false
        runCatching { LibretroDroid.pause() }
        runCatching { LibretroDroid.destroy() }
        return Pair(state, sram)
    }

    /**
     * Saves state (optional) and SRAM, then releases the core on the GL thread.
     * Call from a background thread while the view is still attached.
     */
    fun shutdown(withState: Boolean): Pair<ByteArray?, ByteArray?> {
        if (!isCreated) return Pair(null, null)
        isEmulationReady = false
        return runCatching { runOnEmulationThread(15000) { destroyOnGlThread(withState) } }.getOrNull() ?: Pair(null, null)
    }

    override fun onDetachedFromWindow() {
        if (isCreated) {
            isEmulationReady = false
            val r = runCatching { runOnEmulationThread(2500) { destroyOnGlThread(false) } }.getOrNull()
            r?.second?.let { sram -> onLateSram?.invoke(sram) }
        }
        super.onDetachedFromWindow()
    }

    fun isRunning() = isGameLoaded && isEmulationReady && !isAborted

    fun saveState(): ByteArray? {
        if (!isGameLoaded || isAborted) return null
        return runCatching { runOnEmulationThread(8000) { if (isCreated) LibretroDroid.serializeState() else null } }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun saveSram(): ByteArray? {
        if (!isGameLoaded || isAborted) return null
        return runCatching { runOnEmulationThread(5000) { if (isCreated) LibretroDroid.serializeSRAM() else null } }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun loadState(state: ByteArray): Boolean {
        if (!isGameLoaded || isAborted) return false
        return runCatching { runOnEmulationThread(8000) { isCreated && LibretroDroid.unserializeState(state) } }.getOrNull() == true
    }

    /** Freezes emulation and audio, keeping the last frame on screen. */
    fun pauseEmulation() {
        if (isPaused || !isEmulationReady) return
        isPaused = true
        renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        queueEvent { catchExceptions { if (isCreated) LibretroDroid.pause() } }
    }

    fun resumeEmulation() {
        if (!isPaused) return
        isPaused = false
        queueEvent { catchExceptions { if (isCreated) LibretroDroid.resume() } }
        renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    fun setFastForward(enabled: Boolean) {
        queueEvent { catchExceptions { if (isCreated) LibretroDroid.setFrameSpeed(if (enabled) 2 else 1) } }
    }

    /** Portrait with on-screen controls: draw the game at the top. */
    fun setAlignTop(top: Boolean) {
        queueEvent { catchExceptions { if (isCreated) LibretroDroid.setViewportAlignment(if (top) 1 else 0) } }
    }

    fun reset() {
        if (isGameLoaded) queueEvent { catchExceptions { if (isCreated) LibretroDroid.reset() } }
    }

    fun sendKeyEvent(action: Int, keyCode: Int, port: Int = 0) {
        if (isEmulationReady) queueEvent { if (isCreated) LibretroDroid.onKeyEvent(port, action, keyCode) }
    }

    fun sendMotionEvent(source: Int, xAxis: Float, yAxis: Float, port: Int = 0) {
        if (isEmulationReady) queueEvent { if (isCreated) LibretroDroid.onMotionEvent(port, source, xAxis, yAxis) }
    }

    private fun portOf(event: InputEvent?): Int {
        val n = event?.device?.controllerNumber ?: 0
        return if (n > 0) (n - 1).coerceAtMost(3) else 0
    }

    private fun mapKey(keyCode: Int): Int? = when (keyCode) {
        // Android gamepad layout has A/B and X/Y swapped compared to the RetroPad
        KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A
        KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_B
        KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_BUTTON_Y
        KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_X
        // TV remote fallbacks
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> KeyEvent.KEYCODE_BUTTON_A
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> KeyEvent.KEYCODE_BUTTON_START
        KeyEvent.KEYCODE_MEDIA_REWIND -> KeyEvent.KEYCODE_BUTTON_SELECT
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START,
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L2,
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R2,
        KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP_LEFT, KeyEvent.KEYCODE_DPAD_UP_RIGHT,
        KeyEvent.KEYCODE_DPAD_DOWN_LEFT, KeyEvent.KEYCODE_DPAD_DOWN_RIGHT -> keyCode
        else -> null
    }

    fun handleKey(event: KeyEvent): Boolean {
        val mapped = mapKey(event.keyCode) ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
        when (event.action) {
            KeyEvent.ACTION_DOWN -> sendKeyEvent(KeyEvent.ACTION_DOWN, mapped, portOf(event))
            KeyEvent.ACTION_UP -> sendKeyEvent(KeyEvent.ACTION_UP, mapped, portOf(event))
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        (event != null && handleKey(event)) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean =
        (event != null && handleKey(event)) || super.onKeyUp(keyCode, event)

    override fun onGenericMotionEvent(event: MotionEvent?): Boolean {
        if (event != null &&
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            event.action == MotionEvent.ACTION_MOVE
        ) {
            val port = portOf(event)
            onGamepadInput?.invoke()
            sendMotionEvent(
                LibretroDroid.MOTION_SOURCE_DPAD,
                event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y), port
            )
            sendMotionEvent(
                LibretroDroid.MOTION_SOURCE_ANALOG_LEFT,
                event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y), port
            )
            sendMotionEvent(
                LibretroDroid.MOTION_SOURCE_ANALOG_RIGHT,
                event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ), port
            )
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private inner class Renderer : GLSurfaceView.Renderer {
        override fun onDrawFrame(gl: GL10) = catchExceptions {
            if (isEmulationReady && !isPaused && isCreated) LibretroDroid.step(this@GLRetroView)
        }

        override fun onSurfaceChanged(gl: GL10, width: Int, height: Int) = catchExceptions {
            Thread.currentThread().priority = Thread.MAX_PRIORITY
            if (isCreated) LibretroDroid.onSurfaceChanged(width, height)
        }

        override fun onSurfaceCreated(gl: GL10, config: EGLConfig) = catchExceptions {
            glThread = Thread.currentThread()
            Thread.currentThread().priority = Thread.MAX_PRIORITY
            initializeCore()
        }
    }

    private fun initializeCore() = catchExceptions {
        if (isGameLoaded || !isCreated) return@catchExceptions
        data.gameFilePath?.let { LibretroDroid.loadGameFromPath(it) }
        data.saveRAMState?.let {
            LibretroDroid.unserializeSRAM(it)
            data.saveRAMState = null
        }
        LibretroDroid.onSurfaceCreated()
        isGameLoaded = true
        mainHandler.post {
            catchExceptions {
                if (!isCreated) return@catchExceptions
                LibretroDroid.resume()
                onResume()
                isEmulationReady = true
                onReady?.invoke()
            }
        }
    }

    private fun catchExceptions(block: () -> Unit) {
        try {
            if (isAborted) return
            block()
        } catch (e: RetroException) {
            isAborted = true
            isEmulationReady = false
            mainHandler.post { onError(e.errorCode, null) }
        } catch (e: Throwable) {
            Log.e(TAG_LOG, "Error in GLRetroView", e)
            isAborted = true
            isEmulationReady = false
            mainHandler.post { onError(LibretroDroid.ERROR_GENERIC, e.toString()) }
        }
    }

    private fun <T> runOnEmulationThread(timeoutMs: Long = 3000, block: () -> T): T? {
        if (Thread.currentThread() === glThread) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        queueEvent {
            try {
                result = block()
            } catch (e: Throwable) {
                Log.e(TAG_LOG, "Emulation thread task failed", e)
            } finally {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result
    }

    private fun getGLESVersion(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return if (am.deviceConfigurationInfo.reqGlEsVersion >= 0x30000) 3 else 2
    }

    /** Called from the JNI side (GL thread) when the core changes geometry. */
    fun refreshAspectRatio() {
        if (Thread.currentThread() === glThread) {
            if (isCreated) LibretroDroid.refreshAspectRatio()
        } else {
            queueEvent { catchExceptions { if (isCreated) LibretroDroid.refreshAspectRatio() } }
        }
    }

    /** Called from the JNI side; rumble is disabled. */
    @Suppress("UNUSED_PARAMETER")
    fun sendRumbleEvent(port: Int, strengthWeak: Float, strengthStrong: Float) = Unit

    companion object {
        private const val TAG_LOG = "PriSynxGLRetroView"
    }
}
