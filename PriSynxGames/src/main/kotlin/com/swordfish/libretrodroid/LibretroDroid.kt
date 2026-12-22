/*
 *     Copyright (C) 2019  Filippo Scognamiglio
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     Adapted for PriSynxGames: JNI bindings of LibretroDroid 0.14.0. The native library is
 *     downloaded at runtime and loaded with System.load (see prisynx.games.NativeEngine),
 *     so there is no static System.loadLibrary here.
 */

package com.swordfish.libretrodroid

object LibretroDroid {
    const val MOTION_SOURCE_DPAD = 0
    const val MOTION_SOURCE_ANALOG_LEFT = 1
    const val MOTION_SOURCE_ANALOG_RIGHT = 2
    const val MOTION_SOURCE_POINTER = 3

    const val SHADER_DEFAULT = 0
    const val SHADER_CRT = 1
    const val SHADER_LCD = 2
    const val SHADER_SHARP = 3

    const val ERROR_LOAD_LIBRARY = 0
    const val ERROR_LOAD_GAME = 1
    const val ERROR_GL_NOT_COMPATIBLE = 2
    const val ERROR_SERIALIZATION = 3
    const val ERROR_CHEAT = 4
    const val ERROR_GENERIC = -1

    @JvmStatic external fun create(
        GLESVersion: Int,
        coreFilePath: String?,
        systemDir: String?,
        savesDir: String?,
        variables: Array<Variable>,
        shaderConfig: GLRetroShader,
        refreshRate: Float,
        preferLowLatencyAudio: Boolean,
        enableVirtualFileSystem: Boolean,
        enableMicrophone: Boolean,
        skipDuplicateFrames: Boolean,
        immersiveMode: ImmersiveMode?,
        language: String
    )

    @JvmStatic external fun loadGameFromPath(gameFilePath: String)
    @JvmStatic external fun loadGameFromBytes(gameFileBytes: ByteArray)
    @JvmStatic external fun resume()
    @JvmStatic external fun onSurfaceCreated()
    @JvmStatic external fun onSurfaceChanged(width: Int, height: Int)
    @JvmStatic external fun pause()
    @JvmStatic external fun destroy()
    @JvmStatic external fun step(retroView: GLRetroView)
    @JvmStatic external fun reset()
    @JvmStatic external fun setRumbleEnabled(enabled: Boolean)
    @JvmStatic external fun setFrameSpeed(speed: Int)
    @JvmStatic external fun setAudioEnabled(enabled: Boolean)
    @JvmStatic external fun setShaderConfig(shader: GLRetroShader)
    @JvmStatic external fun setViewport(x: Float, y: Float, width: Float, height: Float)
    @JvmStatic external fun setViewportAlignment(viewportAlignment: Int)
    @JvmStatic external fun serializeState(): ByteArray?
    @JvmStatic external fun unserializeState(state: ByteArray): Boolean
    @JvmStatic external fun serializeSRAM(): ByteArray?
    @JvmStatic external fun unserializeSRAM(sram: ByteArray): Boolean
    @JvmStatic external fun updateVariable(variable: Variable)
    @JvmStatic external fun getVariables(): Array<Variable>
    @JvmStatic external fun onMotionEvent(port: Int, motionSource: Int, xAxis: Float, yAxis: Float)
    @JvmStatic external fun onTouchEvent(xAxis: Float, yAxis: Float)
    @JvmStatic external fun onKeyEvent(port: Int, action: Int, keyCode: Int)
    @JvmStatic external fun refreshAspectRatio()
    @JvmStatic external fun getControllers(): Array<Array<Controller>>
    @JvmStatic external fun setControllerType(port: Int, type: Int)
}
