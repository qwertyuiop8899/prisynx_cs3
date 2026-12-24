package prisynx.games

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.lagradost.cloudstream3.app
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Embedded loopback HTTP server on a fixed origin (127.0.0.1:18765) so:
 * - EmulatorJS IndexedDB saves stay bound to the same origin across app restarts.
 * - Remote ROMs / BIOS files download once into cacheDir and bypass CORS.
 * - Full HEAD support ensures EmulatorJS preflight checks work accurately.
 * - ROM/BIOS URLs preserve exact filenames in path for FBNeo/MAME detection.
 */
object LocalGameServer {
    private const val PREFERRED_PORT = 18765
    private val lock = Any()
    private val pool = Executors.newCachedThreadPool()
    private val posterPngCache = ConcurrentHashMap<String, ByteArray>()
    private val downloadLocks = ConcurrentHashMap<String, Any>()

    @Volatile
    var gamesProvider: (() -> List<GameItem>)? = null

    @Volatile
    var onReloadCatalog: (() -> Unit)? = null

    @Volatile
    private var activeBiosUrl: String = ""

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = PREFERRED_PORT
        private set

    private val http by lazy {
        (runCatching { app.baseClient }.getOrNull() ?: OkHttpClient()).newBuilder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(240, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun ensureStarted(): String {
        synchronized(lock) {
            if (serverSocket != null && serverSocket?.isClosed == false) {
                return "http://127.0.0.1:$port"
            }
            val ss = try {
                ServerSocket(PREFERRED_PORT, 32, InetAddress.getByName("127.0.0.1"))
            } catch (_: Exception) {
                ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            }
            port = ss.localPort
            serverSocket = ss
            pool.execute {
                while (!ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute { handle(client) }
                }
            }
            return "http://127.0.0.1:$port"
        }
    }

    fun menuUrl(): String = "${ensureStarted()}/menu.html"

    fun emulatorUrl(game: GameItem): String {
        val base = ensureStarted()
        if (game.builtin == "menu") return "$base/menu.html"
        if (AyuGames.isAyu(game)) return "$base/ayu/${encPathSeg(game.id)}"
        if (!game.builtin.isNullOrBlank()) return "$base/builtin/${encPathSeg(game.builtin)}.html"
        val q = buildString {
            append("id=").append(enc(game.id))
            append("&core=").append(enc(game.core))
            append("&name=").append(enc(game.title))
            append("&rom=").append(enc(game.romUrl))
            if (!game.biosUrl.isNullOrBlank()) {
                append("&bios=").append(enc(game.biosUrl))
            }
        }
        return "$base/emulator.html?$q"
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 300_000
                val input = s.getInputStream()
                val out = BufferedOutputStream(s.getOutputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val isHead = method == "HEAD"
                val target = parts[1]

                var contentLength = 0
                while (true) {
                    val h = readLine(input) ?: break
                    if (h.isEmpty()) break
                    if (h.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }

                val path = target.substringBefore('?')
                val query = parseQuery(target.substringAfter('?', ""))

                when {
                    path == "/menu.html" -> sendBytes(
                        out, 200, "text/html; charset=utf-8",
                        menuHtml().toByteArray(Charsets.UTF_8), headOnly = isHead
                    )
                    path == "/api/games" -> {
                        if (query["refresh"] == "1") onReloadCatalog?.invoke()
                        val json = buildGamesJson(gamesProvider?.invoke().orEmpty())
                        sendBytes(
                            out, 200, "application/json; charset=utf-8",
                            json.toByteArray(Charsets.UTF_8), headOnly = isHead
                        )
                    }
                    path.startsWith("/ayu/") -> {
                        val id = path.removePrefix("/ayu/").trimEnd('/').trim()
                        val game = AyuGames.games.firstOrNull { it.id == id }
                        val fastCore = game?.let { AyuGames.fastCore(it) }?.takeIf { GamesSettings.ayuFastEngine }
                        val romFile = if (!isHead && game != null && fastCore != null) AyuGames.extractRom(game) else null
                        if (game != null && fastCore != null && romFile != null) {
                            val html = buildEmulatorHtml(
                                id = game.id,
                                core = fastCore,
                                name = game.title,
                                romUrl = "",
                                biosUrl = "",
                                touchStyle = GamesSettings.touchStyle,
                                localRomPath = "/ayurom/${encPathSeg(romFile.name)}"
                            )
                            sendBytes(out, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), headOnly = isHead)
                        } else {
                            val activity = com.lagradost.cloudstream3.CommonActivity.activity
                            if (!isHead && game != null && activity != null) AyuGames.launch(activity, game)
                            val html = "<!doctype html><meta charset=utf-8><body style=\"background:#09071a\">" +
                                "<script>setTimeout(function(){history.length>1?history.back():location.replace('/menu.html')},300)</script>"
                            sendBytes(out, if (game != null) 200 else 404, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), headOnly = isHead)
                        }
                    }
                    path.startsWith("/ayurom/") -> {
                        val name = java.net.URLDecoder.decode(path.removePrefix("/ayurom/"), "UTF-8")
                        val file = File(AyuGames.romDir(), name)
                        if (name.contains('/') || name.contains("..") || !file.isFile) {
                            sendBytes(out, 404, "text/plain; charset=utf-8", "ROM not found".toByteArray(), headOnly = isHead)
                        } else {
                            sendFile(out, file, "application/octet-stream", headOnly = isHead)
                        }
                    }
                    path == "/api/settings" -> handleSettingsApi(method, input, contentLength, out, isHead)
                    path == "/diag.html" -> sendBytes(
                        out, 200, "text/html; charset=utf-8", DiagHtml.HTML.toByteArray(Charsets.UTF_8), headOnly = isHead
                    )
                    path == "/api/diag" -> {
                        if (query["fps"] == "1") GamesSettings.showFps = true
                        if (query["fps"] == "0") GamesSettings.showFps = false
                        sendBytes(
                            out, 200, "application/json; charset=utf-8",
                            DiagHtml.deviceJson().toByteArray(Charsets.UTF_8), headOnly = isHead
                        )
                    }
                    path == "/api/cache/clear" -> {
                        GamesSettings.clearRomCache()
                        sendBytes(
                            out, 200, "application/json; charset=utf-8",
                            buildSettingsJson().toByteArray(Charsets.UTF_8), headOnly = isHead
                        )
                    }
                    path.startsWith("/game/") -> {
                        val id = path.removePrefix("/game/").trimEnd('/').trim()
                        val game = gamesProvider?.invoke()?.firstOrNull { it.id == id }
                        if (id == "builtin_menu") {
                            sendBytes(
                                out, 200, "text/html; charset=utf-8",
                                menuHtml().toByteArray(Charsets.UTF_8), headOnly = isHead
                            )
                        } else if (game != null && !game.builtin.isNullOrBlank()) {
                            val html = BuiltinGamesHtml.byId(game.builtin)
                            if (html != null) {
                                sendBytes(
                                    out, 200, "text/html; charset=utf-8",
                                    decorateBuiltinHtml(html, GamesSettings.touchStyle).toByteArray(Charsets.UTF_8),
                                    headOnly = isHead
                                )
                            } else {
                                sendBytes(out, 404, "text/plain; charset=utf-8", "Game not found".toByteArray(), headOnly = isHead)
                            }
                        } else if (game != null) {
                            val html = buildEmulatorHtml(
                                id = game.id,
                                core = game.core,
                                name = game.title,
                                romUrl = game.romUrl,
                                biosUrl = game.biosUrl.orEmpty(),
                                touchStyle = GamesSettings.touchStyle
                            )
                            sendBytes(out, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), headOnly = isHead)
                        } else {
                            sendBytes(out, 404, "text/plain; charset=utf-8", "Game not found".toByteArray(), headOnly = isHead)
                        }
                    }
                    path.startsWith("/builtin/") -> {
                        val id = path.removePrefix("/builtin/").removeSuffix(".html")
                        val raw = BuiltinGamesHtml.byId(id)
                        if (raw == null) {
                            sendBytes(out, 404, "text/plain; charset=utf-8", "Game not found".toByteArray(), headOnly = isHead)
                        } else {
                            val touch = query["touch"]?.takeIf { it in GamesSettings.VALID_TOUCH_STYLES }
                                ?: GamesSettings.touchStyle
                            val html = decorateBuiltinHtml(raw, touch)
                            sendBytes(out, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), headOnly = isHead)
                        }
                    }
                    path == "/poster/box" -> handlePosterBox(query, out, isHead)
                    path.startsWith("/poster/game-") && path.endsWith(".png") -> {
                        val gid = path.removePrefix("/poster/game-").removeSuffix(".png")
                        val png = posterPngCache.getOrPut("game-$gid") { buildBuiltinPosterPng(gid) }
                        sendBytes(out, 200, "image/png", png, headOnly = isHead)
                    }
                    path.startsWith("/poster/") && path.endsWith(".svg") -> {
                        val slug = path.removePrefix("/poster/").removeSuffix(".svg")
                        val svg = buildPosterSvg(slug)
                        sendBytes(out, 200, "image/svg+xml; charset=utf-8", svg.toByteArray(Charsets.UTF_8), headOnly = isHead)
                    }
                    path.startsWith("/poster/") && path.endsWith(".png") -> {
                        val slug = path.removePrefix("/poster/").removeSuffix(".png")
                        val png = posterPngCache.getOrPut(slug) { buildPosterPng(slug) }
                        sendBytes(out, 200, "image/png", png, headOnly = isHead)
                    }
                    path == "/emulator.html" -> {
                        val touch = query["touch"]?.takeIf { it in GamesSettings.VALID_TOUCH_STYLES }
                            ?: GamesSettings.touchStyle
                        val html = buildEmulatorHtml(
                            id = query["id"].orEmpty(),
                            core = query["core"].orEmpty().ifBlank { "nes" },
                            name = query["name"].orEmpty().ifBlank { "PriSynx Game" },
                            romUrl = query["rom"].orEmpty(),
                            biosUrl = query["bios"].orEmpty(),
                            touchStyle = touch
                        )
                        sendBytes(out, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8), headOnly = isHead)
                    }
                    path == "/rom" || path.startsWith("/rom/") -> {
                        val romUrl = query["u"].orEmpty()
                        val file = fetchCached(romUrl, GamesSettings.romCacheDir())
                        if (file == null || !file.exists()) {
                            sendBytes(out, 502, "text/plain; charset=utf-8", "ROM download failed".toByteArray(), headOnly = isHead)
                        } else {
                            sendFile(out, file, "application/octet-stream", headOnly = isHead)
                        }
                    }
                    path == "/neogeo.zip" || path == "/bios" || path.startsWith("/bios/") -> {
                        val biosUrl = query["u"]?.takeIf { it.isNotBlank() }
                            ?: activeBiosUrl.takeIf { it.isNotBlank() }
                            ?: GamesSettings.biosUrl
                        val file = fetchCached(
                            biosUrl,
                            GamesSettings.biosCacheDir(),
                            fixedName = biosUrl.substringBefore('?').substringAfterLast('/').ifBlank { "neogeo.zip" }
                        )
                        if (file == null || !file.exists()) {
                            sendBytes(out, 502, "text/plain; charset=utf-8", "BIOS download failed".toByteArray(), headOnly = isHead)
                        } else {
                            sendFile(out, file, "application/zip", headOnly = isHead)
                        }
                    }
                    path.startsWith("/save/") -> handleSave(method, path, input, contentLength, out, isHead)
                    else -> sendBytes(out, 404, "text/plain; charset=utf-8", "Not found".toByteArray(), headOnly = isHead)
                }
            } catch (_: Exception) {
                // Client disconnected
            }
        }
    }

    private fun handlePosterBox(query: Map<String, String>, out: OutputStream, isHead: Boolean) {
        val fb = query["fb"].orEmpty().ifBlank { "retro" }
        val directUrl = query["u"].orEmpty()
        val title = query["t"].orEmpty()
        val platform = query["p"].orEmpty()
        val key = sha256("$directUrl|$title|$platform")
        val dest = File(GamesSettings.posterCacheDir(), "$key.png")
        if (dest.exists() && dest.length() > 0L) {
            sendFile(out, dest, "image/png", headOnly = isHead)
            return
        }
        val candidates = buildList {
            // posterUrl may hold several candidates separated by newlines (arcade covers).
            val direct = directUrl.split('\n').map { it.trim() }
                .filter { it.startsWith("http://") || it.startsWith("https://") }
            if (direct.isNotEmpty()) addAll(direct)
            else if (title.isNotBlank() && platform.isNotBlank()) addAll(BoxartCatalog.candidateUrls(title, platform))
        }
        for (url in candidates) {
            val cached = fetchCached(url, GamesSettings.posterCacheDir(), fixedName = "$key.png")
            if (cached != null && cached.exists() && cached.length() > 0L) {
                sendFile(out, cached, "image/png", headOnly = isHead)
                return
            }
        }
        val fallback = posterPngCache.getOrPut("fb-$fb") { buildPosterPng(fb) }
        sendBytes(out, 200, "image/png", fallback, headOnly = isHead)
    }

    private fun buildBuiltinPosterPng(id: String): ByteArray {
        val w = 320
        val h = 480
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        val accent = Paint(Paint.ANTI_ALIAS_FLAG)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f }
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        when (id.lowercase()) {
            "snake" -> {
                bg.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.parseColor("#064e3b"), Color.parseColor("#030712"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 22f, 22f, bg)
                stroke.color = Color.parseColor("#34d399")
                canvas.drawRoundRect(RectF(16f, 16f, w - 16f, h - 16f), 16f, 16f, stroke)
                accent.color = Color.parseColor("#22c55e")
                val segs = listOf(80f to 200f, 110f to 200f, 140f to 200f, 140f to 170f, 170f to 170f, 200f to 170f, 200f to 140f)
                segs.forEach { (x, y) -> canvas.drawRoundRect(RectF(x, y, x + 26f, y + 26f), 6f, 6f, accent) }
                accent.color = Color.parseColor("#f43f5e")
                canvas.drawCircle(248f, 115f, 11f, accent)
                txt.textSize = 36f; canvas.drawText("SNAKE", w / 2f, 305f, txt)
                txt.textSize = 18f; txt.color = Color.parseColor("#34d399"); canvas.drawText("NEON ARCADE", w / 2f, 340f, txt)
            }
            "breakout" -> {
                bg.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.parseColor("#4c1d95"), Color.parseColor("#09071a"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 22f, 22f, bg)
                stroke.color = Color.parseColor("#38bdf8")
                canvas.drawRoundRect(RectF(16f, 16f, w - 16f, h - 16f), 16f, 16f, stroke)
                val rowColors = listOf("#f43f5e", "#fb923c", "#facc15", "#22c55e", "#38bdf8")
                rowColors.forEachIndexed { r, hex ->
                    accent.color = Color.parseColor(hex)
                    for (c in 0..4) {
                        val bx = 42f + c * 48f; val by = 78f + r * 20f
                        canvas.drawRoundRect(RectF(bx, by, bx + 42f, by + 13f), 4f, 4f, accent)
                    }
                }
                accent.color = Color.WHITE
                canvas.drawCircle(168f, 210f, 9f, accent)
                accent.color = Color.parseColor("#a78bfa")
                canvas.drawRoundRect(RectF(108f, 240f, 212f, 254f), 7f, 7f, accent)
                txt.textSize = 32f; canvas.drawText("BREAKOUT", w / 2f, 325f, txt)
                txt.textSize = 18f; txt.color = Color.parseColor("#38bdf8"); canvas.drawText("NEON BRICKS", w / 2f, 358f, txt)
            }
            "2048" -> {
                bg.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.parseColor("#312e81"), Color.parseColor("#09071a"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 22f, 22f, bg)
                stroke.color = Color.parseColor("#fbbf24")
                canvas.drawRoundRect(RectF(16f, 16f, w - 16f, h - 16f), 16f, 16f, stroke)
                val tileCols = listOf("#6d28d9", "#9333ea", "#f59e0b", "#ea580c")
                val vals = listOf("2", "8", "512", "2048")
                vals.forEachIndexed { idx, v ->
                    val cx = if (idx % 2 == 0) 76f else 166f
                    val cy = if (idx < 2) 86f else 176f
                    accent.color = Color.parseColor(tileCols[idx])
                    canvas.drawRoundRect(RectF(cx, cy, cx + 78f, cy + 78f), 12f, 12f, accent)
                    txt.textSize = if (v.length >= 4) 24f else 30f
                    txt.color = Color.WHITE
                    canvas.drawText(v, cx + 39f, cy + 49f, txt)
                }
                txt.textSize = 36f; canvas.drawText("2048", w / 2f, 322f, txt)
                txt.textSize = 18f; txt.color = Color.parseColor("#fbbf24"); canvas.drawText("PUZZLE", w / 2f, 356f, txt)
            }
            else -> return buildPosterPng(if (id == "menu") "sala-giochi" else "html5")
        }
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 95, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun handleSettingsApi(
        method: String,
        input: InputStream,
        contentLength: Int,
        out: OutputStream,
        isHead: Boolean
    ) {
        if (method == "POST") {
            val bodyBytes = if (contentLength in 1..65536) {
                val buf = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                buf.copyOf(read)
            } else ByteArray(0)
            val params = parseQuery(String(bodyBytes, Charsets.UTF_8))
            if (params["reset"] == "1") {
                GamesSettings.resetDefaults()
            } else {
                params["serverUrl"]?.let { GamesSettings.serverUrl = it }
                params["biosUrl"]?.let { GamesSettings.biosUrl = it }
                params["touchStyle"]?.let { GamesSettings.touchStyle = it }
                params["perfMode"]?.let { GamesSettings.perfMode = it }
                params["engine"]?.let { GamesSettings.engineMode = it }
                params["ayuEngine"]?.let { GamesSettings.ayuFastEngine = it != "original" }
                params["githubToken"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    GamesSettings.githubToken = if (it == "-") "" else it
                }
            }
            onReloadCatalog?.invoke()
        }
        sendBytes(
            out, 200, "application/json; charset=utf-8",
            buildSettingsJson().toByteArray(Charsets.UTF_8), headOnly = isHead
        )
    }

    private fun menuHtml(): String =
        if (GamesSettings.lowPerf) ArcadeMenuHtml.HTML.replaceFirst("<body>", "<body class=\"lite\">")
        else ArcadeMenuHtml.HTML

    private fun buildSettingsJson(): String {
        val mb = GamesSettings.cacheSizeBytes() / (1024.0 * 1024.0)
        return buildString {
            append('{')
            append("\"serverUrl\":\"").append(jsonEsc(GamesSettings.serverUrl)).append("\",")
            append("\"biosUrl\":\"").append(jsonEsc(GamesSettings.biosUrl)).append("\",")
            append("\"touchStyle\":\"").append(jsonEsc(GamesSettings.touchStyle)).append("\",")
            append("\"hasToken\":").append(GamesSettings.githubToken.isNotBlank()).append(',')
            append("\"perfMode\":\"").append(GamesSettings.perfMode).append("\",")
            append("\"engine\":\"").append(GamesSettings.engineMode).append("\",")
            append("\"nativeAbi\":\"").append(NativeEngine.abi() ?: "").append("\",")
            append("\"lowPerf\":").append(GamesSettings.lowPerf).append(',')
            append("\"isTv\":").append(GamesSettings.isTvDevice).append(',')
            append("\"ayuEngine\":\"").append(if (GamesSettings.ayuFastEngine) "fast" else "original").append("\",")
            append("\"defaultSource\":\"").append(jsonEsc(GamesSettings.DEFAULT_SOURCE)).append("\",")
            append("\"defaultBios\":\"").append(jsonEsc(GamesSettings.DEFAULT_NEOGEO_BIOS)).append("\",")
            append("\"cacheMb\":\"").append("%.1f".format(mb)).append('"')
            append('}')
        }
    }

    private fun handleSave(
        method: String,
        path: String,
        input: InputStream,
        contentLength: Int,
        out: OutputStream,
        isHead: Boolean
    ) {
        val parts = path.removePrefix("/save/").split('/', limit = 2)
        val id = parts.getOrNull(0)?.replace(Regex("[^A-Za-z0-9_.-]"), "_")?.takeIf { it.isNotBlank() } ?: run {
            sendBytes(out, 400, "text/plain", "Bad id".toByteArray(), headOnly = isHead)
            return
        }
        val kind = if (parts.getOrNull(1) == "sram") "srm" else "state"
        val file = File(GamesSettings.savesDir(), "${id}.$kind")
        if (method == "POST") {
            if (contentLength <= 0 || contentLength > 32 * 1024 * 1024) {
                sendBytes(out, 400, "text/plain", "Bad length".toByteArray(), headOnly = isHead)
                return
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().use { fos ->
                val buf = ByteArray(16 * 1024)
                var remaining = contentLength
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size, remaining))
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    remaining -= n
                }
            }
            tmp.renameTo(file)
            sendBytes(out, 200, "text/plain", "OK".toByteArray(), headOnly = isHead)
        } else {
            if (!file.exists()) {
                sendBytes(out, 404, "text/plain", "Empty".toByteArray(), headOnly = isHead)
            } else {
                sendFile(out, file, "application/octet-stream", headOnly = isHead)
            }
        }
    }

    /** Downloads (or reuses the cached copy of) a ROM; blocking. */
    fun fetchRom(url: String): File? = fetchCached(url, GamesSettings.romCacheDir())

    fun fetchBios(url: String): File? = fetchCached(
        url,
        GamesSettings.biosCacheDir(),
        fixedName = url.substringBefore('?').substringAfterLast('/').ifBlank { "neogeo.zip" }
    )

    private fun fetchCached(url: String, dir: File, fixedName: String? = null): File? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val ext = url.substringBefore('?').substringAfterLast('.', "bin").take(8)
        val name = fixedName?.replace(Regex("[^A-Za-z0-9_.-]"), "_")?.takeIf { it.isNotBlank() }
            ?: "${sha256(url)}.$ext"
        val dest = File(dir, name)
        val fileLock = downloadLocks.getOrPut(dest.absolutePath) { Any() }
        synchronized(fileLock) {
            if (dest.exists() && dest.length() > 0L) return dest

            val tmp = File(dir, "$name.part")
            tmp.delete()
            return try {
                val req = Request.Builder().url(url).apply {
                    GamesSettings.githubAuthHeaders(url).forEach { (k, v) -> header(k, v) }
                }.build()
                http.newCall(req).execute().use { res ->
                    if (res.code !in 200..299) return null
                    tmp.outputStream().use { fos ->
                        res.body.byteStream().copyTo(fos)
                    }
                }
                val isZip = ext.equals("zip", true) || fixedName?.endsWith(".zip", true) == true
                if (tmp.length() <= 0L || (isZip && !hasZipHeader(tmp))) {
                    tmp.delete()
                    null
                } else {
                    tmp.renameTo(dest)
                    dest
                }
            } catch (_: Exception) {
                tmp.delete()
                null
            }
        }
    }

    private fun hasZipHeader(file: File): Boolean = runCatching {
        file.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }
    }.getOrDefault(false)

    private fun sendBytes(
        out: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean = false
    ) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) out.write(body)
        out.flush()
    }

    private fun sendFile(
        out: OutputStream,
        file: File,
        contentType: String,
        headOnly: Boolean = false
    ) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${file.length()}\r\n" +
            "Accept-Ranges: none\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) {
            file.inputStream().use { it.copyTo(out) }
        }
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        return q.split('&').mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(part.substring(0, idx), "UTF-8") to
                URLDecoder.decode(part.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(24)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun encPathSeg(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun safeFileName(url: String, fallback: String): String {
        val raw = runCatching { URLDecoder.decode(url.substringBefore('?').substringAfterLast('/'), "UTF-8") }
            .getOrDefault("")
        val clean = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return clean.ifBlank { fallback }
    }

    private fun jsEsc(s: String) = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "")
        .replace("\r", "")

    private fun decorateBuiltinHtml(html: String, touchStyle: String): String {
        if (touchStyle == GamesSettings.TOUCH_OFF) return html
        val themeCss = when (touchStyle) {
            GamesSettings.TOUCH_COMPACT -> """
              .psg-pad{position:fixed;bottom:34px;left:18px;right:18px;display:flex;justify-content:space-between;align-items:flex-end;pointer-events:none;z-index:99;opacity:.56}
              .psg-pad button{pointer-events:auto;width:38px;height:38px;border-radius:10px;border:1px solid rgba(255,255,255,.35);background:rgba(15,15,30,.75);color:#fff;font-weight:700;font-size:15px}
              .psg-pad button.psg-ok{width:54px}
            """
            GamesSettings.TOUCH_NEON -> """
              .psg-pad{position:fixed;bottom:36px;left:20px;right:20px;display:flex;justify-content:space-between;align-items:flex-end;pointer-events:none;z-index:99;opacity:.88}
              .psg-pad button{pointer-events:auto;width:46px;height:46px;border-radius:999px;border:2px solid #a78bfa;background:rgba(18,12,44,.82);color:#facc15;font-weight:800;font-size:16px;box-shadow:0 0 12px rgba(167,139,250,.45)}
              .psg-pad button.psg-ok{width:62px;border-color:#22c55e;color:#fff;background:rgba(21,128,61,.75);box-shadow:0 0 12px rgba(34,197,94,.45)}
            """
            else -> """
              .psg-pad{position:fixed;bottom:36px;left:20px;right:20px;display:flex;justify-content:space-between;align-items:flex-end;pointer-events:none;z-index:99;opacity:.85}
              .psg-dpad{background:rgba(17,24,39,.55);border:2px solid rgba(255,255,255,.14);padding:8px;border-radius:50%;box-shadow:0 6px 20px rgba(0,0,0,.6)}
              .psg-pad button{pointer-events:auto;width:44px;height:44px;border-radius:12px;border:1.5px solid rgba(255,255,255,.2);background:rgba(31,41,55,.88);color:#e5e7eb;font-weight:900;font-size:16px}
              .psg-pad button.psg-ok{width:68px;height:68px;border-radius:50%;font-size:20px;border:2px solid rgba(252,165,165,.45);background:radial-gradient(circle at 35% 30%,#d32f2f 0%,#8b0000 85%,#4f0000 100%);color:#fff;box-shadow:0 5px 16px rgba(0,0,0,.7)}
            """
        }
        val overlay = """
          <style>
            $themeCss
            .psg-dpad{display:grid;grid-template-columns:repeat(3,auto);gap:4px}
            .psg-dpad .empty{visibility:hidden}
          </style>
          <div class="psg-pad">
            <div class="psg-dpad">
              <span class="empty"></span><button data-k="ArrowUp">▲</button><span class="empty"></span>
              <button data-k="ArrowLeft">◀</button><button data-k="ArrowDown">▼</button><button data-k="ArrowRight">▶</button>
            </div>
            <button class="psg-ok" data-k="Enter">OK</button>
          </div>
          <script>
            document.querySelectorAll('.psg-pad button').forEach(function(b){
              b.addEventListener('touchstart', function(e){
                e.preventDefault();
                document.dispatchEvent(new KeyboardEvent('keydown', { key: b.dataset.k, bubbles: true }));
              }, { passive: false });
              b.addEventListener('click', function(){
                document.dispatchEvent(new KeyboardEvent('keydown', { key: b.dataset.k, bubbles: true }));
              });
            });
          </script>
        """.trimIndent()
        return html.replace("</body>", "$overlay</body>")
    }

    private fun customGamepadJson(core: String, touchStyle: String): String {
        val leftType = if (touchStyle == GamesSettings.TOUCH_NEON) "zone" else "dpad"
        val isAyu = touchStyle == GamesSettings.TOUCH_CLASSIC
        val isArcade = core.lowercase() in setOf(
            "arcade", "fbneo", "mame2003", "mame2003_plus", "fbalpha2012_cps1", "fbalpha2012_cps2"
        )
        val selectLabel = if (isArcade) "Coin" else "Select"
        val rightButtons = when (core.lowercase()) {
            "nes" -> if (isAyu) """
              {"type":"button","text":"B","id":"b","location":"right","right":64,"top":72,"bold":true,"input_value":0},
              {"type":"button","text":"A","id":"a","location":"right","right":2,"top":44,"bold":true,"input_value":8}
            """ else """
              {"type":"button","text":"B","id":"b","location":"right","right":64,"top":68,"bold":true,"input_value":0},
              {"type":"button","text":"A","id":"a","location":"right","right":8,"top":46,"bold":true,"input_value":8}
            """
            "gb", "gba" -> """
              {"type":"button","text":"B","id":"b","location":"right","right":64,"top":72,"bold":true,"input_value":0},
              {"type":"button","text":"A","id":"a","location":"right","right":2,"top":44,"bold":true,"input_value":8},
              {"type":"button","text":"L","id":"l","location":"left","left":6,"top":-80,"bold":true,"block":true,"input_value":10},
              {"type":"button","text":"R","id":"r","location":"right","right":6,"top":-80,"bold":true,"block":true,"input_value":11}
            """
            "segamd" -> """
              {"type":"button","text":"A","id":"a","location":"right","right":92,"top":72,"bold":true,"input_value":1},
              {"type":"button","text":"B","id":"b","location":"right","right":46,"top":72,"bold":true,"input_value":0},
              {"type":"button","text":"C","id":"c","location":"right","right":0,"top":72,"bold":true,"input_value":8},
              {"type":"button","text":"X","id":"x","location":"right","right":92,"top":10,"bold":true,"input_value":10},
              {"type":"button","text":"Y","id":"y","location":"right","right":46,"top":10,"bold":true,"input_value":9},
              {"type":"button","text":"Z","id":"z","location":"right","right":0,"top":10,"bold":true,"input_value":11}
            """
            else -> if (isAyu) """
              {"type":"button","text":"B","id":"b","location":"right","right":64,"top":74,"bold":true,"input_value":0},
              {"type":"button","text":"A","id":"a","location":"right","right":2,"top":46,"bold":true,"input_value":8},
              {"type":"button","text":"Y","id":"y","location":"right","right":68,"top":12,"bold":true,"input_value":1},
              {"type":"button","text":"X","id":"x","location":"right","right":8,"top":-10,"bold":true,"input_value":9},
              {"type":"button","text":"L","id":"l","location":"left","left":6,"top":-80,"bold":true,"block":true,"input_value":10},
              {"type":"button","text":"R","id":"r","location":"right","right":6,"top":-80,"bold":true,"block":true,"input_value":11}
            """ else """
              {"type":"button","text":"B","id":"b","location":"right","right":54,"top":76,"bold":true,"input_value":0},
              {"type":"button","text":"A","id":"a","location":"right","right":4,"top":46,"bold":true,"input_value":8},
              {"type":"button","text":"Y","id":"y","location":"right","right":96,"top":46,"bold":true,"input_value":1},
              {"type":"button","text":"X","id":"x","location":"right","right":54,"top":14,"bold":true,"input_value":9},
              {"type":"button","text":"L","id":"l","location":"left","left":6,"top":-80,"bold":true,"block":true,"input_value":10},
              {"type":"button","text":"R","id":"r","location":"right","right":6,"top":-80,"bold":true,"block":true,"input_value":11}
            """
        }
        val centerButtons = """
          {"type":"button","text":"$selectLabel","id":"select","location":"center","left":0,"top":-12,"fontSize":10,"block":true,"input_value":2},
          {"type":"button","text":"Start","id":"start","location":"center","left":58,"top":-12,"fontSize":10,"block":true,"input_value":3},
          {"type":"button","text":"Fast","id":"speed_fast","location":"center","left":0,"top":22,"fontSize":10,"block":true,"input_value":27},
          {"type":"button","text":"Slow","id":"speed_slow","location":"center","left":58,"top":22,"fontSize":10,"block":true,"input_value":29}
        """
        return """[{"type":"$leftType","id":"dpad","location":"left","left":"50%","top":"50%","joystickInput":false,"inputValues":[4,5,6,7]},$rightButtons,$centerButtons]"""
            .replace("\n", "")
            .trim()
    }

    private fun touchStyleCss(touchStyle: String): String {
        val safeZoneCss = """
          .ejs_virtualGamepad_parent{bottom:92px!important;padding:0 8px!important;box-sizing:border-box!important}
          .ejs_virtualGamepad_left{left:10px!important}
          .ejs_virtualGamepad_right{right:10px!important}
          .ejs_virtualGamepad_bottom{bottom:26px!important;height:50px!important;width:108px!important;margin-left:-54px!important}
        """.trimIndent()
        return when (touchStyle) {
            GamesSettings.TOUCH_OFF -> ".ejs_virtualGamepad_parent{display:none!important}"
            GamesSettings.TOUCH_COMPACT -> """
              $safeZoneCss
              .ejs_virtualGamepad_parent{bottom:84px!important;opacity:.56}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button:not(.b_r){width:40px!important;height:40px!important;line-height:38px!important;font-size:15px!important;border:1px solid rgba(255,255,255,.35)!important;background:rgba(12,10,28,.72)!important}
              .ejs_virtualGamepad_button.b_l,.ejs_virtualGamepad_button.b_r,.ejs_virtualGamepad_bottom .ejs_virtualGamepad_button{width:50px!important;height:24px!important;line-height:22px!important;font-size:10px!important;border-radius:10px!important;border:1px solid rgba(255,255,255,.3)!important;background:rgba(12,10,28,.72)!important;color:#e2e8f0!important}
              .ejs_virtualGamepad_bottom{bottom:24px!important;opacity:.75;transform:scale(.9)}
            """.trimIndent()
            GamesSettings.TOUCH_NEON -> """
              $safeZoneCss
              .ejs_virtualGamepad_parent{opacity:.9}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button:not(.b_r){border:2px solid #a78bfa!important;background:rgba(20,12,48,.82)!important;color:#fef08a!important;box-shadow:0 0 12px rgba(167,139,250,.45)!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_a{border-color:#22c55e!important;color:#86efac!important;box-shadow:0 0 12px rgba(34,197,94,.45)!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_b{border-color:#ef4444!important;color:#fca5a5!important;box-shadow:0 0 12px rgba(239,68,68,.45)!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_x,.ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_c{border-color:#38bdf8!important;color:#7dd3fc!important;box-shadow:0 0 12px rgba(56,189,248,.45)!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_y,.ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_z{border-color:#facc15!important;color:#fde047!important;box-shadow:0 0 12px rgba(250,204,21,.45)!important}
              .ejs_virtualGamepad_button.b_l,.ejs_virtualGamepad_button.b_r,.ejs_virtualGamepad_bottom .ejs_virtualGamepad_button{width:50px!important;height:25px!important;line-height:23px!important;font-size:10px!important;font-weight:800!important;border-radius:12px!important;border:1.5px solid #a78bfa!important;background:rgba(20,12,48,.82)!important;color:#e9d5ff!important;box-shadow:0 0 8px rgba(167,139,250,.35)!important}
              .ejs_dpad_main,.ejs_virtualGamepad_zone{filter:drop-shadow(0 0 10px rgba(167,139,250,.55))}
            """.trimIndent()
            else -> """
              $safeZoneCss
              .ejs_virtualGamepad_parent{opacity:.85}
              .ejs_virtualGamepad_left{width:136px!important;height:136px!important;left:10px!important;border-radius:50%!important;background:rgba(17,24,39,.55)!important;border:2px solid rgba(255,255,255,.14)!important;box-shadow:0 6px 20px rgba(0,0,0,.6)!important}
              .ejs_virtualGamepad_right{width:136px!important;height:136px!important;right:10px!important}
              .ejs_dpad_main{inset:13px!important;width:auto!important;height:auto!important;opacity:.94!important}
              .ejs_dpad_bar{background:rgba(55,65,81,.92)!important;border:1px solid rgba(255,255,255,.22)!important;box-sizing:border-box!important}
              .ejs_dpad_left_pressed .ejs_dpad_horizontal:before{border-right-color:#f59e0b!important}
              .ejs_dpad_right_pressed .ejs_dpad_horizontal:after{border-left-color:#f59e0b!important}
              .ejs_dpad_up_pressed .ejs_dpad_vertical:before{border-bottom-color:#f59e0b!important}
              .ejs_dpad_down_pressed .ejs_dpad_vertical:after{border-top-color:#f59e0b!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button:not(.b_r){width:60px!important;height:60px!important;line-height:56px!important;font-size:21px!important;font-weight:900!important;border-radius:50%!important;color:#fff!important;text-shadow:0 1px 3px rgba(0,0,0,.8)!important;box-shadow:0 5px 16px rgba(0,0,0,.7)!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_a,.ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_b,.ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_c{background:radial-gradient(circle at 35% 30%,#d32f2f 0%,#8b0000 85%,#4f0000 100%)!important;border:2px solid rgba(252,165,165,.45)!important;color:#fff!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_y,.ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_tb{width:46px!important;height:46px!important;line-height:42px!important;font-size:14px!important;background:radial-gradient(circle at 35% 30%,#374151 0%,#1f2937 85%,#111827 100%)!important;border:2px solid rgba(245,158,11,.55)!important;color:#f59e0b!important}
              .ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_x,.ejs_virtualGamepad_right .ejs_virtualGamepad_button.b_z{width:46px!important;height:46px!important;line-height:42px!important;font-size:14px!important;background:radial-gradient(circle at 35% 30%,#374151 0%,#1f2937 85%,#111827 100%)!important;border:2px solid rgba(56,189,248,.55)!important;color:#38bdf8!important}
              .ejs_virtualGamepad_button.b_l,.ejs_virtualGamepad_button.b_r,.ejs_virtualGamepad_bottom .ejs_virtualGamepad_button{width:50px!important;height:25px!important;line-height:23px!important;font-size:10px!important;font-weight:800!important;letter-spacing:.6px!important;border-radius:12px!important;background:rgba(31,41,55,.78)!important;border:1px solid rgba(255,255,255,.2)!important;color:#d1d5db!important;box-shadow:0 3px 8px rgba(0,0,0,.5)!important}
              .ejs_virtualGamepad_button_down{transform:scale(.92)!important;filter:brightness(1.35)!important}
            """.trimIndent()
        }
    }

    private fun buildEmulatorHtml(
        id: String,
        core: String,
        name: String,
        romUrl: String,
        biosUrl: String,
        touchStyle: String,
        localRomPath: String? = null
    ): String {
        val romName = safeFileName(romUrl, "${id.ifBlank { "game" }}.zip")
        val localRom = localRomPath ?: ("/rom/${encPathSeg(romName)}?u=" + enc(romUrl))
        val lite = GamesSettings.lowPerf
        if (biosUrl.isNotBlank()) activeBiosUrl = biosUrl
        val localBios = if (biosUrl.isNotBlank()) "/neogeo.zip" else ""
        val safeId = id.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        // N64 uses EmulatorJS' built-in layout (analog stick, C-buttons, Z).
        val vgSettingJs = if (touchStyle == GamesSettings.TOUCH_OFF || core.equals("n64", true)) "undefined"
            else customGamepadJson(core, touchStyle)
        val vgOpt = if (touchStyle == GamesSettings.TOUCH_OFF) "disabled" else "enabled"
        // Lightweight mode (TV sticks): automatic frame skipping and low N64 internal resolution.
        val fpsOpt = if (GamesSettings.showFps) ",\"fps\":\"show\"" else ""
        val liteOpts = fpsOpt + if (!lite) "" else
            ",\"fceumm_frameskip\":\"auto\",\"snes9x_frameskip\":\"auto\",\"mgba_frameskip\":\"auto\",\"genesis_plus_gx_frameskip\":\"auto\",\"mame2003-plus_frameskip\":\"auto\",\"fbneo-frameskip-type\":\"Auto\",\"mupen64plus-43screensize\":\"320x240\",\"mupen64plus-FrameDuping\":\"True\""
        val defaultOptsJs =
            """{"virtual-gamepad":"$vgOpt","mame2003-plus_skip_disclaimer":"enabled","mame2003-plus_skip_warnings":"enabled"$liteOpts}"""
        return """
            <!DOCTYPE html>
            <html lang="it">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
              <title>${jsEsc(name)}</title>
              <style>
                html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; overflow: hidden; }
                #game { width: 100%; height: 100%; }
                ${touchStyleCss(touchStyle)}
                ${if (lite) "#game canvas{image-rendering:pixelated}" else ""}
              </style>
            </head>
            <body>
              <div id="game"></div>
              <script>
                ${if (lite) "try{Object.defineProperty(window,'devicePixelRatio',{get:function(){return 1;},configurable:true});}catch(e){}" else ""}
                window.EJS_player = "#game";
                window.EJS_core = "${jsEsc(core)}";
                window.EJS_gameName = "${jsEsc(name)}";
                window.EJS_gameUrl = "${jsEsc(localRom)}";
                window.EJS_biosUrl = "${jsEsc(localBios)}";
                window.EJS_dontExtractBIOS = true;
                window.EJS_pathtodata = "https://cdn.emulatorjs.org/stable/data/";
                window.EJS_language = "it";
                window.EJS_startOnLoaded = true;
                window.EJS_defaultOptions = $defaultOptsJs;
                window.EJS_VirtualGamepadSettings = $vgSettingJs;
                window.EJS_onSaveState = function(e) {
                  try {
                    if (e && e.state) {
                      fetch("/save/${safeId}/state", { method: "POST", body: e.state });
                    }
                  } catch (_) {}
                };
              </script>
              <script src="https://cdn.emulatorjs.org/stable/data/loader.js"></script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun jsonEsc(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

    private fun buildGamesJson(games: List<GameItem>): String = buildString {
        append('[')
        var first = true
        for (g in games) {
            if (g.builtin == "menu") continue
            if (!first) append(',')
            first = false
            append('{')
            append("\"id\":\"").append(jsonEsc(g.id)).append("\",")
            append("\"title\":\"").append(jsonEsc(g.title)).append("\",")
            append("\"platform\":\"").append(jsonEsc(g.platform)).append("\",")
            append("\"core\":\"").append(jsonEsc(g.core)).append("\",")
            append("\"bios\":").append(!g.biosUrl.isNullOrBlank()).append(',')
            append("\"builtin\":").append(!g.builtin.isNullOrBlank()).append(',')
            val poster = if (!g.builtin.isNullOrBlank()) {
                "/poster/game-${encPathSeg(g.builtin)}.png"
            } else {
                "/poster/box?fb=${encPathSeg(g.platform.lowercase().replace(Regex("[^a-z0-9]+"), "-"))}&t=${encPathSeg(g.title)}&p=${encPathSeg(g.platform)}" +
                    (g.posterUrl?.takeIf { it.isNotBlank() }?.let { "&u=" + enc(it) }.orEmpty())
            }
            append("\"posterUrl\":\"").append(jsonEsc(poster)).append("\",")
            append("\"launchUrl\":\"").append(jsonEsc(emulatorUrl(g))).append('"')
            append('}')
        }
        append(']')
    }

    private data class PosterTheme(
        val topHex: String,
        val botHex: String,
        val accentHex: String,
        val label: String,
        val badge: String,
        val sub: String
    )

    private fun posterTheme(slug: String): PosterTheme = when (slug.lowercase()) {
        "sala-giochi" -> PosterTheme("#1e1b4b", "#09071a", "#facc15", "ARCADE", "PAC-MAN MENU", "PRISYNX")
        "cloudstream-games" -> PosterTheme("#831843", "#1a0610", "#f472b6", "CS3", "GAMES", "AYU")
        "html5", "giochi-html5" -> PosterTheme("#3b0764", "#110722", "#c084fc", "HTML5", "INTEGRATI", "PRISYNX")
        "mame", "arcade-mame" -> PosterTheme("#7c2d12", "#140905", "#fb923c", "MAME", "ARCADE", "COIN-OP")
        "neogeo", "neo-geo" -> PosterTheme("#78350f", "#140b03", "#fbbf24", "NEO GEO", "SNK", "MVS / AES")
        "snes" -> PosterTheme("#312e81", "#0c0a21", "#a5b4fc", "SNES", "16-BIT", "SUPER")
        "nes" -> PosterTheme("#7f1d1d", "#160606", "#f87171", "NES", "8-BIT", "CLASSIC")
        "megadrive", "mega-drive" -> PosterTheme("#0c4a6e", "#04111a", "#38bdf8", "MEGA", "DRIVE", "SEGA 16-BIT")
        "gb", "game-boy" -> PosterTheme("#14532d", "#05140b", "#4ade80", "GAME BOY", "DOT MATRIX", "CLASSIC")
        "gbc", "game-boy-color" -> PosterTheme("#115e59", "#041514", "#2dd4bf", "GAME BOY", "COLOR", "HANDHELD")
        "n64", "nintendo-64" -> PosterTheme("#065f46", "#03140f", "#34d399", "N64", "64-BIT", "NINTENDO")
        "gba", "game-boy-advance" -> PosterTheme("#3730a3", "#0b0924", "#818cf8", "GBA", "32-BIT", "ADVANCE")
        else -> PosterTheme("#1f2937", "#090c12", "#a78bfa", "RETRO", "GAME", "PRISYNX")
    }

    private fun buildPosterSvg(slug: String): String {
        val t = posterTheme(slug)
        return """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 480" width="320" height="480">
              <defs>
                <linearGradient id="bg" x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stop-color="${t.topHex}"/>
                  <stop offset="100%" stop-color="${t.botHex}"/>
                </linearGradient>
              </defs>
              <rect width="320" height="480" rx="22" fill="url(#bg)"/>
              <rect x="16" y="16" width="288" height="448" rx="16" fill="none" stroke="${t.accentHex}" stroke-opacity="0.55" stroke-width="3"/>
              <circle cx="160" cy="175" r="56" fill="${t.accentHex}" fill-opacity="0.16" stroke="${t.accentHex}" stroke-width="3"/>
              <path d="M160 175 L200 150 A46 46 0 1 0 200 200 Z" fill="${t.accentHex}"/>
              <circle cx="164" cy="154" r="5" fill="${t.botHex}"/>
              <text x="160" y="290" text-anchor="middle" fill="#f8fafc" font-family="sans-serif" font-weight="800" font-size="36" letter-spacing="2">${t.label}</text>
              <text x="160" y="330" text-anchor="middle" fill="${t.accentHex}" font-family="sans-serif" font-weight="700" font-size="19" letter-spacing="3">${t.badge}</text>
              <rect x="86" y="370" width="148" height="32" rx="16" fill="${t.accentHex}" fill-opacity="0.2" stroke="${t.accentHex}" stroke-opacity="0.6"/>
              <text x="160" y="391" text-anchor="middle" fill="#e2e8f0" font-family="sans-serif" font-weight="700" font-size="13" letter-spacing="2">${t.sub}</text>
            </svg>
        """.trimIndent()
    }

    private fun buildPosterPng(slug: String): ByteArray {
        val w = 320
        val h = 480
        val t = posterTheme(slug)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val accent = Color.parseColor(t.accentHex)
        val top = Color.parseColor(t.topHex)
        val bot = Color.parseColor(t.botHex)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), top, bot, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 22f, 22f, bgPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = accent
            alpha = 140
        }
        canvas.drawRoundRect(RectF(16f, 16f, w - 16f, h - 16f), 16f, 16f, borderPaint)

        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accent
            alpha = 42
        }
        canvas.drawCircle(w / 2f, 175f, 60f, haloPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = accent
            alpha = 200
        }
        canvas.drawCircle(w / 2f, 175f, 60f, ringPaint)

        val pacPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accent
        }
        val pacRect = RectF(w / 2f - 44f, 175f - 44f, w / 2f + 44f, 175f + 44f)
        canvas.drawArc(pacRect, 32f, 296f, true, pacPaint)

        val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bot }
        canvas.drawCircle(w / 2f + 4f, 152f, 5.5f, eyePaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#fef08a")
            alpha = 210
        }
        canvas.drawCircle(w / 2f + 30f, 175f, 5f, dotPaint)
        canvas.drawCircle(w / 2f + 46f, 175f, 4f, dotPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = if (t.label.length > 6) 32f else 38f
        }
        canvas.drawText(t.label, w / 2f, 292f, titlePaint)

        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 20f
        }
        canvas.drawText(t.badge, w / 2f, 330f, badgePaint)

        val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accent
            alpha = 52
        }
        val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
            color = accent
            alpha = 165
        }
        val pill = RectF(74f, 368f, w - 74f, 404f)
        canvas.drawRoundRect(pill, 18f, 18f, pillFill)
        canvas.drawRoundRect(pill, 18f, 18f, pillStroke)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#e2e8f0")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = 14f
        }
        canvas.drawText(t.sub, w / 2f, 391f, subPaint)

        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 95, baos)
        bmp.recycle()
        return baos.toByteArray()
    }
}
