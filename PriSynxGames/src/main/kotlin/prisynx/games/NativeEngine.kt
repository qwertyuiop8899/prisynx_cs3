package prisynx.games

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.LibretroDroid
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Native libretro engine (LibretroDroid + libretro cores, same cores as RetroArch).
 * Much faster than EmulatorJS in a WebView on TV boxes. The native library and cores are
 * downloaded on first use from the `natives` branch of this repo and loaded with System.load.
 */
object NativeEngine {
    private const val NATIVES_URL = "https://raw.githubusercontent.com/qwertyuiop8899/prisynx_cs3/natives"
    private const val NATIVES_VERSION = "lrd0.14.0-1"

    private val CORES = mapOf(
        "nes" to "fceumm",
        "snes" to "snes9x",
        "gb" to "gambatte",
        "gba" to "mgba",
        "segaMD" to "genesis_plus_gx",
        "n64" to "mupen64plus_next_gles3",
        "arcade" to "fbneo",
        "mame2003_plus" to "mame2003_plus",
        "fbalpha2012_cps1" to "fbalpha2012_cps1",
        "fbalpha2012_cps2" to "fbalpha2012_cps2"
    )

    /** Arcade cores load the zipped romset directly; the zip name must be the MAME short name. */
    private val ARCADE_CORES = setOf("arcade", "mame2003_plus", "fbalpha2012_cps1", "fbalpha2012_cps2")

    private val CORE_SIZE_MB = mapOf("fbneo" to 18, "mame2003_plus" to 11, "mupen64plus_next_gles3" to 2)

    private val ROM_EXTS = mapOf(
        "nes" to setOf("nes", "fds", "unf", "unif"),
        "snes" to setOf("sfc", "smc", "fig", "swc", "bs"),
        "gb" to setOf("gb", "gbc", "sgb"),
        "gba" to setOf("gba"),
        "segaMD" to setOf("md", "gen", "smd", "bin", "sms", "gg", "sg"),
        "n64" to setOf("z64", "n64", "v64")
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile private var libLoaded = false
    @Volatile var lastError: String? = null
        private set

    private val main = Handler(Looper.getMainLooper())

    fun abi(): String? {
        val abis = Build.SUPPORTED_ABIS.orEmpty()
        val is64 = if (Build.VERSION.SDK_INT >= 23) Process.is64Bit() else false
        return when {
            is64 && "arm64-v8a" in abis -> "arm64-v8a"
            !is64 && ("armeabi-v7a" in abis || "armeabi-v7a" in Build.SUPPORTED_32_BIT_ABIS.orEmpty()) -> "armeabi-v7a"
            else -> null
        }
    }

    /** EmulatorJS core id -> native-capable core id (nes/snes/gb/gba/segaMD), or null. */
    fun nativeCoreFor(game: GameItem): String? {
        if (game.builtin != null) return null
        val core = if (AyuGames.isAyu(game)) {
            if (!GamesSettings.ayuFastEngine) return null
            AyuGames.fastCore(game)
        } else {
            game.core
        }
        return core?.takeIf { it in CORES }
    }

    fun shouldUse(game: GameItem): Boolean {
        if (abi() == null || nativeCoreFor(game) == null) return false
        return when (GamesSettings.engineMode) {
            GamesSettings.ENGINE_NATIVE -> true
            GamesSettings.ENGINE_WEB -> false
            else -> GamesSettings.isTvDevice
        }
    }

    private fun baseDir(): File {
        val root = GamesSettings.appContext?.filesDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(root, "prisynx_native").apply { mkdirs() }
    }

    private fun abiDir(abi: String) = File(baseDir(), "$NATIVES_VERSION/$abi").apply { mkdirs() }
    private fun systemDir() = File(baseDir(), "system").apply { mkdirs() }
    private fun savesDir() = File(baseDir(), "saves").apply { mkdirs() }
    private fun romDir() = File(baseDir(), "roms").apply { mkdirs() }

    private fun isElf(f: File) = runCatching {
        f.inputStream().use { s -> val b = ByteArray(4); s.read(b) == 4 && b[0] == 0x7F.toByte() && b[1] == 'E'.code.toByte() }
    }.getOrDefault(false)

    private fun download(url: String, dest: File): Boolean {
        val tmp = File(dest.parentFile, dest.name + ".part")
        return try {
            http.newCall(Request.Builder().url(url).build()).execute().use { res ->
                if (!res.isSuccessful) return false
                tmp.outputStream().use { res.body.byteStream().copyTo(it) }
            }
            tmp.length() > 0 && tmp.renameTo(dest)
        } catch (e: Exception) {
            lastError = "download: ${e.message}"
            false
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    private fun ensureLib(abi: String): Boolean {
        if (libLoaded) return true
        val lib = File(abiDir(abi), "liblibretrodroid.so")
        if (!lib.exists() || !isElf(lib)) {
            lib.delete()
            if (!download("$NATIVES_URL/$abi/liblibretrodroid.so", lib) || !isElf(lib)) {
                lastError = lastError ?: "liblibretrodroid.so non scaricata"
                return false
            }
        }
        // A copy per class loader: after a plugin update the old loader may still own the previous copy.
        val tag = Integer.toHexString(System.identityHashCode(NativeEngine::class.java.classLoader))
        val dir = File(baseDir(), "loaded").apply { mkdirs() }
        dir.listFiles()?.filter { !it.name.contains(tag) }?.forEach { runCatching { it.delete() } }
        val copy = File(dir, "liblibretrodroid_$tag.so")
        return try {
            if (!copy.exists() || copy.length() != lib.length()) lib.copyTo(copy, overwrite = true)
            System.load(copy.absolutePath)
            libLoaded = true
            true
        } catch (e: Throwable) {
            lastError = "System.load: ${e.message}"
            false
        }
    }

    private fun ensureCore(abi: String, coreName: String): File? {
        val so = File(abiDir(abi), "${coreName}_libretro_android.so")
        if (so.exists() && isElf(so)) return so
        val zip = File(abiDir(abi), "${coreName}_libretro_android.so.zip")
        if (!download("$NATIVES_URL/$abi/${zip.name}", zip) &&
            !download("https://buildbot.libretro.com/nightly/android/latest/$abi/${zip.name}", zip)
        ) {
            lastError = lastError ?: "core $coreName non scaricato"
            return null
        }
        try {
            ZipInputStream(zip.inputStream()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    if (!e.isDirectory && e.name.endsWith(".so")) {
                        val tmp = File(so.parentFile, so.name + ".part")
                        tmp.outputStream().use { zin.copyTo(it) }
                        tmp.renameTo(so)
                        break
                    }
                }
            }
        } catch (e: Exception) {
            lastError = "unzip core: ${e.message}"
        } finally {
            zip.delete()
        }
        return so.takeIf { it.exists() && isElf(it) }
    }

    private fun prepareRom(game: GameItem, core: String): File? {
        val src = if (AyuGames.isAyu(game)) AyuGames.extractRom(game) else LocalGameServer.fetchRom(game.romUrl)
        if (src == null) {
            lastError = lastError ?: "ROM non scaricata"
            return null
        }
        if (core in ARCADE_CORES) return prepareArcade(game, core, src)
        val isZip = runCatching { src.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code } }.getOrDefault(false)
        if (!isZip) return src
        val exts = ROM_EXTS[core].orEmpty()
        val out = File(romDir(), src.nameWithoutExtension.take(80))
        out.listFiles()?.firstOrNull { it.length() > 0 }?.let { return it }
        out.mkdirs()
        try {
            ZipInputStream(src.inputStream()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val ext = e.name.substringAfterLast('.', "").lowercase()
                    if (!e.isDirectory && ext in exts) {
                        val safe = e.name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9 ._()\\[\\]-]"), "_")
                        val f = File(out, safe)
                        f.outputStream().use { zin.copyTo(it) }
                        return f
                    }
                }
            }
        } catch (e: Exception) {
            lastError = "unzip rom: ${e.message}"
        }
        lastError = lastError ?: "nessun file ${exts.joinToString("/")} nello zip"
        out.delete()
        return null
    }

    private fun prepareArcade(game: GameItem, core: String, src: File): File? {
        val dir = File(romDir(), "arcade").apply { mkdirs() }
        val rawName = runCatching {
            java.net.URLDecoder.decode(game.romUrl.substringBefore('?').substringAfterLast('/'), "UTF-8")
        }.getOrDefault("").replace('/', '_')
        val name = rawName.takeIf { it.endsWith(".zip", true) || it.endsWith(".7z", true) } ?: "${game.id}.zip"
        val dest = File(dir, name)
        try {
            if (!dest.exists() || dest.length() != src.length()) src.copyTo(dest, overwrite = true)
        } catch (e: Exception) {
            lastError = "copia romset: ${e.message}"
            return null
        }
        val biosUrl = game.biosUrl?.takeIf { it.isNotBlank() }
            ?: GamesSettings.biosUrl.takeIf { core == "arcade" || core == "mame2003_plus" }
        if (!biosUrl.isNullOrBlank()) {
            val biosName = runCatching {
                java.net.URLDecoder.decode(biosUrl.substringBefore('?').substringAfterLast('/'), "UTF-8")
            }.getOrDefault("").takeIf { it.endsWith(".zip", true) } ?: "neogeo.zip"
            val biosDest = File(dir, biosName)
            if (!biosDest.exists() || biosDest.length() == 0L) {
                LocalGameServer.fetchBios(biosUrl)?.let { runCatching { it.copyTo(biosDest, overwrite = true) } }
            }
            // FBNeo also looks in system/fbneo
            runCatching {
                val sys = File(systemDir(), "fbneo").apply { mkdirs() }
                val f = File(sys, biosName)
                if (biosDest.exists() && (!f.exists() || f.length() != biosDest.length())) biosDest.copyTo(f, overwrite = true)
            }
        }
        return dest
    }

    private fun toast(activity: Activity, msg: String, long: Boolean = false) = main.post {
        runCatching {
            Toast.makeText(activity, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Prepares engine/core/ROM (blocking: call from a background thread) and opens the game.
     * Returns false if the native engine could not be prepared (caller should fall back to WebView).
     */
    fun launch(activity: Activity, game: GameItem): Boolean {
        lastError = null
        val abi = abi() ?: return false
        val core = nativeCoreFor(game) ?: return false
        val coreName = CORES[core] ?: return false
        val firstTime = !libLoaded || !File(abiDir(abi), "${coreName}_libretro_android.so").exists()
        if (firstTime) {
            val size = CORE_SIZE_MB[coreName]?.let { " · download $it MB, solo la prima volta" }.orEmpty()
            toast(activity, "PriSynx Games: preparo il motore nativo ($coreName$size)…", size.isNotEmpty())
        }
        if (!ensureLib(abi)) {
            toast(activity, "Motore nativo non disponibile (${lastError}). Uso l'emulatore web.", true)
            return false
        }
        val coreFile = ensureCore(abi, coreName)
        if (coreFile == null) {
            toast(activity, "Core $coreName non disponibile (${lastError}). Uso l'emulatore web.", true)
            return false
        }
        val rom = prepareRom(game, core)
        if (rom == null) {
            toast(activity, "ROM non pronta (${lastError}). Uso l'emulatore web.", true)
            return false
        }
        val saveFile = File(savesDir(), game.id.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(120) + ".srm")
        main.post { showDialog(activity, game, coreFile, rom, saveFile) }
        return true
    }

    private fun showDialog(activity: Activity, game: GameItem, coreFile: File, rom: File, saveFile: File) {
        if (activity.isFinishing) return
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val data = GLRetroViewData().apply {
            coreFilePath = coreFile.absolutePath
            gameFilePath = rom.absolutePath
            systemDirectory = systemDir().absolutePath
            savesDirectory = savesDir().absolutePath
            saveRAMState = runCatching { saveFile.takeIf { it.exists() && it.length() > 0 }?.readBytes() }.getOrNull()
            preferLowLatencyAudio = true
        }
        var failed = false
        val view = GLRetroView(activity, data) { code, msg ->
            failed = true
            val reason = when (code) {
                LibretroDroid.ERROR_LOAD_LIBRARY -> "core non caricato"
                LibretroDroid.ERROR_LOAD_GAME -> "ROM non caricata"
                LibretroDroid.ERROR_GL_NOT_COMPATIBLE -> "OpenGL non compatibile"
                else -> msg ?: "errore $code"
            }
            toast(activity, "Motore nativo: $reason", true)
            runCatching { dialog.dismiss() }
        }
        view.create()

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        dialog.setContentView(root)
        dialog.window?.apply {
            addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }

        var lastBack = 0L
        var selectDown = false
        var startDown = false
        dialog.setOnKeyListener { _, keyCode, event ->
            when (keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_ESCAPE -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        val now = System.currentTimeMillis()
                        if (now - lastBack < 2500) {
                            dialog.dismiss()
                        } else {
                            lastBack = now
                            toast(activity, "Premi di nuovo Indietro per uscire (il salvataggio è automatico)")
                        }
                    }
                    true
                }
                else -> {
                    if (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) selectDown = event.action == KeyEvent.ACTION_DOWN
                    if (keyCode == KeyEvent.KEYCODE_BUTTON_START) startDown = event.action == KeyEvent.ACTION_DOWN
                    if (selectDown && startDown && event.action == KeyEvent.ACTION_DOWN) {
                        selectDown = false
                        startDown = false
                        toast(activity, "Select+Start: uscita")
                        dialog.dismiss()
                        true
                    } else {
                        view.handleKey(event)
                    }
                }
            }
        }
        dialog.setOnShowListener { view.requestFocus() }
        dialog.setOnDismissListener {
            val sram = runCatching { view.stop() }.getOrNull()
            if (sram != null && !failed) {
                Thread { runCatching { saveFile.writeBytes(sram) } }.start()
            }
            runCatching { root.removeAllViews() }
        }
        dialog.show()
    }

    /** Game launched from the arcade menu (URL inside the local server), if it should run natively. */
    fun gameFromMenuUrl(url: String): GameItem? {
        val uri = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return null
        if (uri.host != "127.0.0.1") return null
        val path = uri.path.orEmpty()
        val game = when {
            path.startsWith("/ayu/") -> {
                val id = path.removePrefix("/ayu/").trimEnd('/')
                AyuGames.games.firstOrNull { it.id == id }
            }
            path == "/emulator.html" -> {
                val id = uri.getQueryParameter("id").orEmpty()
                val rom = uri.getQueryParameter("rom").orEmpty()
                if (rom.isBlank()) null else GameItem(
                    id = id.ifBlank { rom },
                    title = uri.getQueryParameter("name").orEmpty(),
                    platform = "",
                    core = uri.getQueryParameter("core").orEmpty(),
                    romUrl = rom,
                    biosUrl = uri.getQueryParameter("bios")
                )
            }
            else -> null
        }
        return game?.takeIf { shouldUse(it) }
    }

    fun infoJson(): String {
        val abi = abi()
        return "{\"abi\":\"${abi ?: "non supportata"}\",\"loaded\":$libLoaded,\"mode\":\"${GamesSettings.engineMode}\"," +
            "\"lastError\":\"${(lastError ?: "").replace("\\", "/").replace("\"", "'")}\"}"
    }
}
