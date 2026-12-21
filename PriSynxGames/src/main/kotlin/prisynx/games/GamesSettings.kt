package prisynx.games

import android.content.Context
import android.content.SharedPreferences
import java.io.File

object GamesSettings {
    const val DEFAULT_SOURCE = "https://github.com/stremiomod/rm"

    private var prefs: SharedPreferences? = null
    @Volatile
    var appContext: Context? = null
        private set

    fun init(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        prefs = ctx.getSharedPreferences("prisynx_games", Context.MODE_PRIVATE)
    }

    var serverUrl: String
        get() = prefs?.getString("server_url", DEFAULT_SOURCE)?.trim()?.trimEnd('/')
            ?.ifBlank { DEFAULT_SOURCE } ?: DEFAULT_SOURCE
        set(value) {
            val clean = value.trim().trimEnd('/').ifBlank { DEFAULT_SOURCE }
            prefs?.edit()?.putString("server_url", clean)?.apply()
        }

    var biosUrl: String
        get() = prefs?.getString("bios_url", "")?.trim().orEmpty()
        set(value) {
            prefs?.edit()?.putString("bios_url", value.trim())?.apply()
        }

    var showTouchControls: Boolean
        get() = prefs?.getBoolean("show_touch", false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean("show_touch", value)?.apply()
        }

    fun romCacheDir(): File {
        val base = appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_roms").apply { mkdirs() }
    }

    fun biosCacheDir(): File {
        val base = appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_bios").apply { mkdirs() }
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
    }
}
