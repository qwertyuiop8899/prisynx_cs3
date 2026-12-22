package prisynx.games

import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import java.io.File

object GamesSettings {
    const val DEFAULT_SOURCE = "https://github.com/stremiomod/rm"
    const val DEFAULT_NEOGEO_BIOS = "https://raw.githubusercontent.com/stremiomod/rm/HEAD/neogeo.zip"

    const val TOUCH_OFF = "off"
    const val TOUCH_CLASSIC = "classic"
    const val TOUCH_COMPACT = "compact"
    const val TOUCH_NEON = "neon"

    val VALID_TOUCH_STYLES = setOf(TOUCH_OFF, TOUCH_CLASSIC, TOUCH_COMPACT, TOUCH_NEON)

    const val ENGINE_AUTO = "auto"
    const val ENGINE_NATIVE = "native"
    const val ENGINE_WEB = "web"
    val VALID_ENGINES = setOf(ENGINE_AUTO, ENGINE_NATIVE, ENGINE_WEB)
    const val PERF_AUTO = "auto"
    const val PERF_ON = "on"
    const val PERF_OFF = "off"
    val VALID_PERF_MODES = setOf(PERF_AUTO, PERF_ON, PERF_OFF)

    private var prefs: SharedPreferences? = null
    @Volatile
    private var memServerUrl: String = DEFAULT_SOURCE
    @Volatile
    private var memBiosUrl: String = DEFAULT_NEOGEO_BIOS
    @Volatile
    private var memTouchStyle: String? = null
    private var memGithubToken: String = ""
    @Volatile
    private var memPerfMode: String = PERF_AUTO
    @Volatile
    private var memAyuFast: Boolean = true

    @Volatile
    var appContext: Context? = null
        private set

    @Volatile
    var isTvDevice: Boolean = false
        private set

    fun init(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        isTvDevice = detectTv(ctx)
        prefs = ctx.getSharedPreferences("prisynx_games", Context.MODE_PRIVATE)
    }

    private fun detectTv(ctx: Context): Boolean = runCatching {
        val uiMode = (ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType
        uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            ctx.packageManager.hasSystemFeature("amazon.hardware.fire_tv")
    }.getOrDefault(false)

    var serverUrl: String
        get() = prefs?.getString("server_url", memServerUrl)?.trim()?.trimEnd('/')
            ?.ifBlank { DEFAULT_SOURCE } ?: memServerUrl
        set(value) {
            val clean = value.trim().trimEnd('/').ifBlank { DEFAULT_SOURCE }
            memServerUrl = clean
            prefs?.edit()?.putString("server_url", clean)?.apply()
        }

    var biosUrl: String
        get() = prefs?.getString("bios_url", memBiosUrl)?.trim()
            ?.ifBlank { DEFAULT_NEOGEO_BIOS } ?: memBiosUrl
        set(value) {
            val clean = value.trim().ifBlank { DEFAULT_NEOGEO_BIOS }
            memBiosUrl = clean
            prefs?.edit()?.putString("bios_url", clean)?.apply()
        }

    var touchStyle: String
        get() {
            memTouchStyle?.let { if (prefs == null) return it }
            val saved = prefs?.getString("touch_style", null)?.lowercase()?.trim()
            if (saved in VALID_TOUCH_STYLES && saved != null) return saved
            val legacy = prefs?.let {
                if (it.contains("show_touch")) if (it.getBoolean("show_touch", false)) TOUCH_CLASSIC else TOUCH_OFF
                else null
            }
            if (legacy != null) return legacy
            return memTouchStyle ?: if (isTvDevice) TOUCH_OFF else TOUCH_CLASSIC
        }
        set(value) {
            val clean = value.lowercase().trim().let { if (it in VALID_TOUCH_STYLES) it else TOUCH_CLASSIC }
            memTouchStyle = clean
            prefs?.edit()
                ?.putString("touch_style", clean)
                ?.putBoolean("show_touch", clean != TOUCH_OFF)
                ?.apply()
        }

    var showTouchControls: Boolean
        get() = touchStyle != TOUCH_OFF
        set(value) {
            touchStyle = if (value) TOUCH_CLASSIC else TOUCH_OFF
        }

    var githubToken: String
        get() = prefs?.getString("github_token", memGithubToken)?.trim() ?: memGithubToken
        set(value) {
            memGithubToken = value.trim()
            prefs?.edit()?.putString("github_token", memGithubToken)?.apply()
        }

    /** "auto" = lightweight mode on Android TV / Fire TV only. */
    var perfMode: String
        get() = prefs?.getString("perf_mode", memPerfMode)?.takeIf { it in VALID_PERF_MODES } ?: memPerfMode
        set(value) {
            memPerfMode = value.lowercase().trim().takeIf { it in VALID_PERF_MODES } ?: PERF_AUTO
            prefs?.edit()?.putString("perf_mode", memPerfMode)?.apply()
        }

    val lowPerf: Boolean
        get() = when (perfMode) {
            PERF_ON -> true
            PERF_OFF -> false
            else -> isTvDevice
        }

    /** Emulation engine: auto = native libretro wherever supported, EmulatorJS (WebView) as fallback. */
    var engineMode: String
        get() = prefs?.getString("engine_mode", ENGINE_AUTO)?.takeIf { it in VALID_ENGINES } ?: ENGINE_AUTO
        set(value) {
            val v = value.lowercase().trim().takeIf { it in VALID_ENGINES } ?: ENGINE_AUTO
            prefs?.edit()?.putString("engine_mode", v)?.apply()
        }

    var showFps: Boolean
        get() = prefs?.getBoolean("show_fps", false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean("show_fps", value)?.apply()
        }

    /** Run the cloudstream-games NES/GBA ROMs in EmulatorJS instead of Ayu's JS emulators. */
    var ayuFastEngine: Boolean
        get() = prefs?.getBoolean("ayu_fast", memAyuFast) ?: memAyuFast
        set(value) {
            memAyuFast = value
            prefs?.edit()?.putBoolean("ayu_fast", value)?.apply()
        }

    fun getPref(key: String): String? = prefs?.getString(key, null)

    fun putPref(key: String, value: String?) {
        prefs?.edit()?.apply { if (value == null) remove(key) else putString(key, value) }?.apply()
    }

    val hasTouchscreen: Boolean
        get() = appContext?.packageManager?.hasSystemFeature("android.hardware.touchscreen") == true

    /** Authorization header for GitHub hosts (needed when the ROM repo is private). */
    fun githubAuthHeaders(url: String? = null): Map<String, String> {
        val token = githubToken
        if (token.isBlank()) return emptyMap()
        if (url != null) {
            val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")
            if (host != "api.github.com" && host != "raw.githubusercontent.com" && host != "github.com") return emptyMap()
        }
        return mapOf("Authorization" to "token $token")
    }

    fun resetDefaults() {
        val defaultTouch = if (isTvDevice) TOUCH_OFF else TOUCH_CLASSIC
        memServerUrl = DEFAULT_SOURCE
        memBiosUrl = DEFAULT_NEOGEO_BIOS
        memTouchStyle = defaultTouch
        memPerfMode = PERF_AUTO
        memAyuFast = true
        prefs?.edit()
            ?.putString("perf_mode", PERF_AUTO)
            ?.putString("engine_mode", ENGINE_AUTO)
            ?.putBoolean("ayu_fast", true)
            ?.putString("server_url", DEFAULT_SOURCE)
            ?.putString("bios_url", DEFAULT_NEOGEO_BIOS)
            ?.putString("touch_style", defaultTouch)
            ?.putBoolean("show_touch", defaultTouch != TOUCH_OFF)
            ?.apply()
    }

    fun romCacheDir(): File {
        val base = appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_roms").apply { mkdirs() }
    }

    fun biosCacheDir(): File {
        val base = appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_bios").apply { mkdirs() }
    }

    fun posterCacheDir(): File {
        val base = appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_posters").apply { mkdirs() }
    }

    fun catalogCacheFile(): File {
        val base = appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_catalog.json")
    }

    fun savesDir(): File {
        val base = appContext?.filesDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_saves").apply { mkdirs() }
    }

    fun cacheSizeBytes(): Long =
        (romCacheDir().listFiles().orEmpty().toList() + biosCacheDir().listFiles().orEmpty().toList()).sumOf { it.length() }

    fun clearRomCache() {
        romCacheDir().listFiles()?.forEach { it.delete() }
        biosCacheDir().listFiles()?.forEach { it.delete() }
        posterCacheDir().listFiles()?.forEach { it.delete() }
    }
}
