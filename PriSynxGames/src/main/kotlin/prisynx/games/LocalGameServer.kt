package prisynx.games

import com.lagradost.cloudstream3.app
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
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

    fun emulatorUrl(game: GameItem): String {
        val base = ensureStarted()
        if (game.builtin == "2048") return "$base/builtin/2048.html"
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
                    path == "/builtin/2048.html" -> sendBytes(out, 200, "text/html; charset=utf-8", HTML_2048.toByteArray())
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

    private const val HTML_2048 = """
        <!DOCTYPE html>
        <html lang="it">
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
          <title>2048</title>
          <style>
            html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #14121f; color: #f3f1ff; font-family: sans-serif; display: flex; flex-direction: column; align-items: center; justify-content: center; overflow: hidden; }
            .hdr { display: flex; gap: 24px; align-items: center; margin-bottom: 14px; font-size: 20px; }
            .grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; background: #26213d; padding: 10px; border-radius: 12px; width: min(86vw, 72vh); height: min(86vw, 72vh); box-sizing: border-box; }
            .cell { display: flex; align-items: center; justify-content: center; border-radius: 8px; font-weight: 700; font-size: min(7vw, 6vh); background: #332c52; }
            .hint { margin-top: 12px; font-size: 13px; color: #b7aedb; }
          </style>
        </head>
        <body>
          <div class="hdr"><strong>2048</strong><span id="sc">Punti: 0</span><span id="best">Best: 0</span></div>
          <div class="grid" id="grid"></div>
          <div class="hint">Usa frecce / D-Pad / swipe · Premi OK per nuova partita se fermo</div>
          <script>
            var g, score = 0, best = Number(localStorage.getItem("psg_2048_best") || 0);
            var colors = {0:"#332c52",2:"#ede4ff",4:"#d8c4ff",8:"#b388ff",16:"#9c64ff",32:"#7c4dff",64:"#651fff",128:"#ffd54f",256:"#ffca28",512:"#ffb300",1024:"#ff8f00",2048:"#ff6f00"};
            function init(){ g=[0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]; score=0; add(); add(); draw(); }
            function add(){ var e=[]; for(var i=0;i<16;i++) if(!g[i]) e.push(i); if(e.length) g[e[Math.floor(Math.random()*e.length)]]=Math.random()<.9?2:4; }
            function slide(row){
              var r=row.filter(Boolean);
              for(var i=0;i<r.length-1;i++){ if(r[i]===r[i+1]){ r[i]*=2; score+=r[i]; r.splice(i+1,1); } }
              while(r.length<4) r.push(0);
              return r;
            }
            function move(dir){
              var old=g.join(",");
              for(var i=0;i<4;i++){
                var row;
                if(dir==="L") row=[g[i*4],g[i*4+1],g[i*4+2],g[i*4+3]];
                if(dir==="R") row=[g[i*4+3],g[i*4+2],g[i*4+1],g[i*4]];
                if(dir==="U") row=[g[i],g[i+4],g[i+8],g[i+12]];
                if(dir==="D") row=[g[i+12],g[i+8],g[i+4],g[i]];
                var nr=slide(row);
                if(dir==="L") for(var j=0;j<4;j++) g[i*4+j]=nr[j];
                if(dir==="R") for(var j=0;j<4;j++) g[i*4+3-j]=nr[j];
                if(dir==="U") for(var j=0;j<4;j++) g[i+j*4]=nr[j];
                if(dir==="D") for(var j=0;j<4;j++) g[i+(3-j)*4]=nr[j];
              }
              if(g.join(",")!==old){ add(); if(score>best){ best=score; localStorage.setItem("psg_2048_best",best); } draw(); }
            }
            function draw(){
              var el=document.getElementById("grid"); el.innerHTML="";
              for(var i=0;i<16;i++){
                var v=g[i], d=document.createElement("div"); d.className="cell";
                d.style.background=colors[v]||"#ff3d00";
                d.style.color=(v===2||v===4||v===128||v===256)?"#1c172b":"#fff";
                d.textContent=v||""; el.appendChild(d);
              }
              document.getElementById("sc").textContent="Punti: "+score;
              document.getElementById("best").textContent="Best: "+best;
            }
            document.addEventListener("keydown", function(e){
              if(e.key==="ArrowLeft"){e.preventDefault();move("L");}
              else if(e.key==="ArrowRight"){e.preventDefault();move("R");}
              else if(e.key==="ArrowUp"){e.preventDefault();move("U");}
              else if(e.key==="ArrowDown"){e.preventDefault();move("D");}
              else if(e.key==="Enter"){init();}
            });
            var tx=0,ty=0;
            document.addEventListener("touchstart",function(e){tx=e.touches[0].clientX;ty=e.touches[0].clientY;});
            document.addEventListener("touchend",function(e){
              var dx=e.changedTouches[0].clientX-tx, dy=e.changedTouches[0].clientY-ty;
              if(Math.max(Math.abs(dx),Math.abs(dy))<25) return;
              if(Math.abs(dx)>Math.abs(dy)) move(dx>0?"R":"L"); else move(dy>0?"D":"U");
            });
            init();
          </script>
        </body>
        </html>
    """
}
