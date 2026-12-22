/*
 *     Copyright (C) 2022  Filippo Scognamiglio
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     Data classes read/created by the LibretroDroid 0.14.0 native library via JNI:
 *     class names and field names must not change.
 */

package com.swordfish.libretrodroid

data class Variable(val key: String? = null, val value: String? = null, val description: String? = null)

data class Controller(val id: Int = -1, val description: String? = null)

data class GLRetroShader(val type: Int, val params: Map<String, String> = emptyMap())

data class DetachedVirtualFile(val virtualPath: String, val fileDescriptor: Int)

data class ImmersiveMode(
    val downscaledWidth: Int = 8,
    val downscaledHeight: Int = 8,
    val blurMaskSize: Int = 5,
    val blurBrightness: Float = 0.5F,
    val blurSkipUpdate: Int = 2,
    val blendFactor: Float = 0.1F
)

class RetroException(val errorCode: Int) : RuntimeException("Retro exception. Error code $errorCode")
