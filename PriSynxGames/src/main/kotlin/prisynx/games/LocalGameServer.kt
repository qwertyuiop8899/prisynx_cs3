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
 * - Persistent `.state` / `.srm` snapshots can also be backed up into filesDir/saves.
 */
object LocalGameServer {
    private const val PREFERRED_PORT = 18765
    private val lock = Any()
    private val pool = Executors.newCachedThreadPool()
    private val posterPngCache = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    var gamesProvider: (() -> List<GameItem>)? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var port: Int = PREFERRED_PORT
        private set

    private val http by lazy {
        (runCatching { app.baseClient }.getOrNull() ?: OkHttpClient()).newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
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
        if (!game.builtin.isNullOrBlank()) return "$base/builtin/${enc(game.builtin)}.html"
        val q = buildString {
            append("id=").append(enc(game.id))
            append("&core=").append(enc(game.core))
            append("&name=").append(enc(game.title))
            append("&rom=").append(enc(game.romUrl))
            if (!game.biosUrl.isNullOrBlank()) {
                append("&bios=").append(enc(game.biosUrl))
            }
            append("&touch=").append(if (GamesSettings.showTouchControls) "1" else "0")
        }
        return "$base/emulator.html?$q"
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 60_000
                val input = s.getInputStream()
                val out = BufferedOutputStream(s.getOutputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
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
                        ArcadeMenuHtml.HTML.toByteArray(Charsets.UTF_8)
                    )
                    path == "/api/games" -> {
                        val json = buildGamesJson(gamesProvider?.invoke().orEmpty())
                        sendBytes(out, 200, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
                    }
                    path.startsWith("/builtin/") -> {
                        val id = path.removePrefix("/builtin/").removeSuffix(".html")
                        val html = BuiltinGamesHtml.byId(id)
                        if (html == null) {
                            sendBytes(out, 404, "text/plain; charset=utf-8", "Game not found".toByteArray())
                        } else {
                            sendBytes(out, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                        }
                    }
                    path.startsWith("/poster/") && path.endsWith(".svg") -> {
                        val slug = path.removePrefix("/poster/").removeSuffix(".svg")
                        val svg = buildPosterSvg(slug)
                        sendBytes(out, 200, "image/svg+xml; charset=utf-8", svg.toByteArray(Charsets.UTF_8))
                    }
                    path.startsWith("/poster/") && path.endsWith(".png") -> {
                        val slug = path.removePrefix("/poster/").removeSuffix(".png")
                        val png = posterPngCache.getOrPut(slug) { buildPosterPng(slug) }
                        sendBytes(out, 200, "image/png", png)
                    }
                    path == "/emulator.html" -> {
                        val html = buildEmulatorHtml(
                            id = query["id"].orEmpty(),
                            core = query["core"].orEmpty().ifBlank { "nes" },
                            name = query["name"].orEmpty().ifBlank { "PriSynx Game" },
                            romUrl = query["rom"].orEmpty(),
                            biosUrl = query["bios"].orEmpty(),
                            showTouch = query["touch"] == "1"
                        )
                        sendBytes(out, 200, "text/html; charset=utf-8", html.toByteArray())
                    }
                    path == "/rom" -> {
                        val romUrl = query["u"].orEmpty()
                        val file = fetchCached(romUrl, GamesSettings.romCacheDir())
                        if (file == null || !file.exists()) {
                            sendBytes(out, 502, "text/plain; charset=utf-8", "ROM download failed".toByteArray())
                        } else {
                            sendFile(out, file, "application/octet-stream")
                        }
                    }
                    path == "/bios" -> {
                        val biosUrl = query["u"].orEmpty()
                        val file = fetchCached(biosUrl, GamesSettings.biosCacheDir(), fixedName = biosUrl.substringBefore('?').substringAfterLast('/'))
                        if (file == null || !file.exists()) {
                            sendBytes(out, 502, "text/plain; charset=utf-8", "BIOS download failed".toByteArray())
                        } else {
                            sendFile(out, file, "application/zip")
                        }
                    }
                    path.startsWith("/save/") -> handleSave(method, path, input, contentLength, out)
                    else -> sendBytes(out, 404, "text/plain; charset=utf-8", "Not found".toByteArray())
                }
            } catch (_: Exception) {
                // Client disconnected
            }
        }
    }

    private fun handleSave(method: String, path: String, input: InputStream, contentLength: Int, out: OutputStream) {
        val parts = path.removePrefix("/save/").split('/', limit = 2)
        val id = parts.getOrNull(0)?.replace(Regex("[^A-Za-z0-9_.-]"), "_")?.takeIf { it.isNotBlank() } ?: run {
            sendBytes(out, 400, "text/plain", "Bad id".toByteArray())
            return
        }
        val kind = if (parts.getOrNull(1) == "sram") "srm" else "state"
        val file = File(GamesSettings.savesDir(), "${id}.$kind")
        if (method == "POST") {
            if (contentLength <= 0 || contentLength > 32 * 1024 * 1024) {
                sendBytes(out, 400, "text/plain", "Bad length".toByteArray())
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
            sendBytes(out, 200, "text/plain", "OK".toByteArray())
        } else {
            if (!file.exists()) {
                sendBytes(out, 404, "text/plain", "Empty".toByteArray())
            } else {
                sendFile(out, file, "application/octet-stream")
            }
        }
    }

    private fun fetchCached(url: String, dir: File, fixedName: String? = null): File? {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val ext = url.substringBefore('?').substringAfterLast('.', "bin").take(8)
        val name = fixedName?.replace(Regex("[^A-Za-z0-9_.-]"), "_")?.takeIf { it.isNotBlank() }
            ?: "${sha256(url)}.$ext"
        val dest = File(dir, name)
        if (dest.exists() && dest.length() > 0L) return dest

        val tmp = File(dir, "$name.part")
        return try {
            val req = Request.Builder().url(url).build()
            http.newCall(req).execute().use { res ->
                if (res.code !in 200..299) return null
                tmp.outputStream().use { fos ->
                    res.body.byteStream().copyTo(fos)
                }
            }
            if (tmp.length() <= 0L) {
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

    private fun sendBytes(out: OutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun sendFile(out: OutputStream, file: File, contentType: String) {
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${file.length()}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        file.inputStream().use { it.copyTo(out) }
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
    private fun jsEsc(s: String) = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "")
        .replace("\r", "")

    private fun buildEmulatorHtml(
        id: String,
        core: String,
        name: String,
        romUrl: String,
        biosUrl: String,
        showTouch: Boolean
    ): String {
        val localRom = "/rom?u=" + enc(romUrl)
        val localBios = if (biosUrl.isNotBlank()) "/bios?u=" + enc(biosUrl) else ""
        val safeId = id.replace(Regex("[^A-Za-z0-9_.-]"), "_")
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
              </style>
            </head>
            <body>
              <div id="game"></div>
              <script>
                window.EJS_player = "#game";
                window.EJS_core = "${jsEsc(core)}";
                window.EJS_gameName = "${jsEsc(name)}";
                window.EJS_gameUrl = "${jsEsc(localRom)}";
                window.EJS_biosUrl = "${jsEsc(localBios)}";
                window.EJS_pathtodata = "https://cdn.emulatorjs.org/stable/data/";
                window.EJS_language = "it";
                window.EJS_startOnLoaded = true;
                window.EJS_VirtualGamepadSettings = ${if (showTouch) "undefined" else "[]"};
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
        "html5" -> PosterTheme("#3b0764", "#110722", "#c084fc", "HTML5", "INTEGRATI", "PRISYNX")
        "mame" -> PosterTheme("#7c2d12", "#140905", "#fb923c", "MAME", "ARCADE", "COIN-OP")
        "neogeo" -> PosterTheme("#78350f", "#140b03", "#fbbf24", "NEO GEO", "SNK", "MVS / AES")
        "snes" -> PosterTheme("#312e81", "#0c0a21", "#a5b4fc", "SNES", "16-BIT", "SUPER")
        "nes" -> PosterTheme("#7f1d1d", "#160606", "#f87171", "NES", "8-BIT", "CLASSIC")
        "megadrive" -> PosterTheme("#0c4a6e", "#04111a", "#38bdf8", "MEGA", "DRIVE", "SEGA 16-BIT")
        "gb" -> PosterTheme("#14532d", "#05140b", "#4ade80", "GAME BOY", "DOT MATRIX", "CLASSIC")
        "gbc" -> PosterTheme("#115e59", "#041514", "#2dd4bf", "GAME BOY", "COLOR", "HANDHELD")
        "gba" -> PosterTheme("#3730a3", "#0b0924", "#818cf8", "GBA", "32-BIT", "ADVANCE")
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

        // Minimalist retro Pac-Man mark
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
