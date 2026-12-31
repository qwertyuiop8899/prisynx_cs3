package prisynx.providers.core

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.delay
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody

val UA_POOL = listOf(
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36",
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36",
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36 Edg/133.0.0.0",
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:135.0) Gecko/20100101 Firefox/135.0",
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36",
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Safari/605.1.15",
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
)

fun getRandomUa(): String = UA_POOL.random()

val UP_UA: String get() = getRandomUa()
private const val UP_COOKIE2 = "ccd14f7d7ee32ff386eefcfda920a476"
private const val UC_URL = "https://withered-dawn-64ee.openlellino1.workers.dev"
private const val UC_PEER = "https://upchapta-nuvio.openlellino2.workers.dev"
private const val UC_KEY = "prisynx"
private val MS_PLAYER = Regex(
    "^https?://(?:www\\.)?maxstream\\.video/(?!uprot)[A-Za-z0-9]+/[A-Za-z0-9]+/?$",
    RegexOption.IGNORE_CASE
)

private val UC_WORKERS = listOf(
    UC_URL,
    UC_PEER,
    "https://upcaptcha-nuvio.alias-1-trimming112.workers.dev",
    "https://upcaptcha-nuvio.cmax24.workers.dev",
    "https://upcaptcha-nuvio.leanhhu061208-775.workers.dev",
    "https://upcaptcha-nuvio.openlellino.workers.dev"
).distinct()

/** Newest first. Add a new prefix at the head only if real links stop carrying it. */
private val KNOWN_MS_PREFIXES = listOf("emivpp3n", "emieb14r", "emi7m2j4", "emiyiuc5", "emiatgfr", "emisghyy")
private val MS_PREFIX_OK = Regex("^[A-Za-z0-9]{4,16}$")
private val MS_PLAYER_PARTS = Regex(
    "^https?://(?:www\\.)?maxstream\\.video/([A-Za-z0-9]+)/([A-Za-z0-9]+)/?$",
    RegexOption.IGNORE_CASE
)

@Volatile
private var lastSeenMaxstreamPrefix: String? = null

private fun validPrefix(p: String?) =
    p != null && MS_PREFIX_OK.matches(p) && !p.equals("uprot", true) && !p.equals("uprots", true)

// Shared prefix service; endpoint and token are XOR(key) + Base64, same scheme as the JS plugins.
private const val MS_E_BASE = "JRUML2lbXVRSXXF/REZHWWZlV0xlCgMABA=="
private const val MS_E_TOK = "PCAoMQccMAwCOggJBD9aXyVzMysuZnda"
private val MS_KEY = listOf("Max", "Stream", "Nuvio", "Key", "2026").joinToString("_").toByteArray()

private fun msDec(s: String): String {
    val raw = java.util.Base64.getDecoder().decode(s)
    return String(ByteArray(raw.size) { i -> (raw[i].toInt() xor MS_KEY[i % MS_KEY.size].toInt()).toByte() }, Charsets.UTF_8)
}

@Volatile
private var serverPrefix: String? = null
@Volatile
private var serverPrefixAt = 0L

/** GET {BASE}/p once per 30 min; null when the service is unreachable. */
private suspend fun getServerPrefix(): String? {
    val now = System.currentTimeMillis()
    if (serverPrefixAt != 0L && now - serverPrefixAt < 1_800_000L) return serverPrefix
    serverPrefixAt = now
    serverPrefix = runCatching {
        val r = net.get(msDec(MS_E_BASE) + "/p", headers = mapOf("Accept" to "application/json"), timeout = 8)
        json.readTree(r.text).path("p").asText("")
    }.getOrNull()?.takeIf(::validPrefix)
    return serverPrefix
}

/** Reports a live prefix only if it differs from the shared one; the service re-verifies it on MaxStream. */
private suspend fun reportPrefix(prefix: String, vid: String) {
    val sp = getServerPrefix() ?: return
    if (sp == prefix) return
    serverPrefix = prefix
    runCatching {
        net.get(
            msDec(MS_E_BASE) + "/r?p=${enc(prefix)}&v=${enc(vid)}&t=${enc(msDec(MS_E_TOK))}",
            headers = mapOf("Accept" to "application/json"), timeout = 8
        )
    }
}

suspend fun maxstreamPrefixes(): List<String> =
    (listOfNotNull(lastSeenMaxstreamPrefix, getServerPrefix()) + KNOWN_MS_PREFIXES).filter(::validPrefix).distinct()

/** Never rewrites a real player link: only remembers its prefix as the active one (local only). */
fun rememberMaxstreamPlayer(url: String?): String? {
    if (url.isNullOrBlank()) return url
    MS_PLAYER_PARTS.find(url)?.groupValues?.get(1)?.takeIf(::validPrefix)?.let { lastSeenMaxstreamPrefix = it }
    return url
}

/** Shares the prefix only after a fresh (non-cached) player really yielded an .m3u8. */
private suspend fun shareWorkingPlayer(url: String) {
    val m = MS_PLAYER_PARTS.find(url) ?: return
    if (validPrefix(m.groupValues[1])) reportPrefix(m.groupValues[1], m.groupValues[2])
}

/** Rebuilds the player from a bare VID, trying at most 3 prefixes (MaxStream rate-limits ~8/h). */
private suspend fun guessMaxstreamPlayer(vid: String, ua: String): String? {
    for (prefix in maxstreamPrefixes().take(3)) {
        val url = "https://maxstream.video/$prefix/$vid"
        val ok = runCatching {
            val r = net.get(url, headers = mapOf("User-Agent" to ua, "Referer" to "https://maxstream.video/"), timeout = 15)
            r.isSuccessful && !isMaxstreamDemo(r.text) &&
                (r.text.contains("eval(function(p,a,c,k") || r.text.contains(".m3u8"))
        }.getOrDefault(false)
        if (ok) {
            lastSeenMaxstreamPrefix = prefix
            return url
        }
    }
    android.util.Log.w("PriSynx", "[maxstream] no working prefix for $vid")
    return null
}

data class UprotStream(
    val url: String,
    val quality: Int,
    val headers: Map<String, String>
)

/**
 * Resolve a uprot.net /msf|msfi|msei/ link to a playable MaxStream HLS URL.
 * The worker cache is consulted first: one captcha solves a link for every user.
 */
suspend fun resolveUprot(link: String, sessionUa: String = getRandomUa()): UprotStream? {
    val key = uprotKey(link)
    val cached = cachedPlayer(key)
    var media: String? = null
    if (cached != null) {
        media = maxstreamM3u8(cached, sessionUa)
        if (media != null) rememberMaxstreamPlayer(cached)
        else {
            // Cached links keep the prefix of when they were stored: on a dead one retry the VID with the live prefix.
            val parts = MS_PLAYER_PARTS.find(cached)
            val live = maxstreamPrefixes().firstOrNull()
            if (parts != null && live != null && live != parts.groupValues[1]) {
                val fresh = "https://maxstream.video/$live/${parts.groupValues[2]}"
                val html = maxstreamPage(fresh, sessionUa)
                media = html?.let(::m3u8FromPlayer)
                if (media != null) storePlayer(key, fresh)
                // Il VID in cache puo' essere stato sostituito dietro lo stesso link uprot: prosegui con unlockUprot().
            }
        }
    }
    if (media == null) {
        // No cached player, or the cached one has expired: unlock and cache a fresh link.
        val uprots = unlockUprot(link, sessionUa) ?: return null
        val player = maxstreamPlayerUrl(uprots, sessionUa) ?: return null
        media = maxstreamM3u8(player, sessionUa) ?: return null
        rememberMaxstreamPlayer(player)
        shareWorkingPlayer(player)
        storePlayer(key, player)
    }
    val headers = mapOf(
        "User-Agent" to sessionUa,
        "Referer" to "https://maxstream.video/"
    )
    val quality = hlsQuality(media, headers)
    return UprotStream(media, quality, headers)
}

/** Finds the ITA msfi link of SxE inside uprot.net/msfld folder pages (whole-season/series folders). */
suspend fun uprotFolderEpisode(folders: List<String>, season: Int, episode: Int): String? {
    val epRegex = Regex(
        "S0*${season}E0*$episode(?!\\d)|(?<!\\d)0*${season}x0*$episode(?!\\d)",
        RegexOption.IGNORE_CASE
    )
    val linkRegex = Regex("href=[\"'](https?://uprot\\.net/msfi/[^\"']+)[\"']", RegexOption.IGNORE_CASE)
    for (folder in folders.distinct()) {
        val html = try {
            net.post(
                folder,
                headers = mapOf("User-Agent" to UP_UA, "Origin" to "https://uprot.net", "Referer" to "https://uprot.net/"),
                requestBody = FormBody.Builder().build(),
                allowRedirects = false,
                timeout = 20
            ).text
        } catch (e: Exception) {
            continue
        }
        var last = 0
        for (m in linkRegex.findAll(html)) {
            val label = html.substring(last, m.range.first).replace(Regex("<[^>]+>"), " ")
            last = m.range.last + 1
            if (epRegex.containsMatchIn(label) && !label.contains("SUB", ignoreCase = true)) {
                return m.groupValues[1]
            }
        }
    }
    return null
}

// ---------------------------------------------------------------- captcha

private data class UpCell(val idx: Int, val src: String)

private data class UpCaptcha(
    val field: String,
    val target: String,
    val cells: List<UpCell>
)

private suspend fun unlockUprot(link: String, ua: String): String? {
    val jar = linkedMapOf(
        "uprot_session_pxx" to "1"
    )
    // 1. Initial GET to establish clean session cookies (PHPSESSID) and bypass if already unlocked
    var html = upGet(link, jar, ua)
    if (html.isBlank()) {
        html = upPost(link, emptyMap(), jar, ua)
    }
    for (attempt in 0 until 4) {
        findButtok(html)?.let { return it }
        val cap = parseUpCaptcha(html)
        if (cap == null) {
            if (!html.contains("upcapt", true)) android.util.Log.w("PriSynx", "[uprot] no button and no captcha: page format changed? $link")
            return null
        }
        if (!jar.containsKey("PHPSESSID") || attempt == 3) return null
        val answer = solveUpCaptcha(cap) ?: ""
        val body = if (answer.isNotEmpty()) mapOf(cap.field to answer) else emptyMap()
        // 2. 1.5s delay before POST to avoid HTTP 503 "Request limit exceeded"
        delay(1500L)
        html = upPost(link, body, jar, ua)
    }
    return null
}

private suspend fun upGet(
    link: String,
    jar: MutableMap<String, String>,
    ua: String
): String {
    val headers = mutableMapOf(
        "User-Agent" to ua,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
    )
    val cookie = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
    if (cookie.isNotBlank()) headers["Cookie"] = cookie

    val response = try {
        net.get(
            link,
            headers = headers,
            allowRedirects = false,
            timeout = 25
        )
    } catch (e: Exception) {
        return ""
    }
    response.cookies.forEach { (k, v) -> jar[k] = v }
    response.headers.values("set-cookie").forEach { line ->
        Regex("(?:^|,)\\s*([A-Za-z0-9_\\-]+)=([^;,]*)").findAll(line).forEach { m ->
            jar[m.groupValues[1]] = m.groupValues[2]
        }
    }
    return response.text
}

private suspend fun upPost(
    link: String,
    body: Map<String, String>,
    jar: MutableMap<String, String>,
    ua: String
): String {
    val headers = mutableMapOf(
        "User-Agent" to ua,
        "Origin" to "https://uprot.net",
        "Referer" to "https://uprot.net/",
        "Content-Type" to "application/x-www-form-urlencoded"
    )
    val cookie = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
    if (cookie.isNotBlank()) headers["Cookie"] = cookie

    val response = try {
        val form = FormBody.Builder()
        body.forEach { (k, v) -> form.add(k, v) }
        net.post(
            link,
            headers = headers,
            data = null,
            requestBody = form.build(),
            allowRedirects = false,
            timeout = 25
        )
    } catch (e: Exception) {
        return ""
    }
    response.cookies.forEach { (k, v) -> jar[k] = v }
    response.headers.values("set-cookie").forEach { line ->
        Regex("(?:^|,)\\s*([A-Za-z0-9_\\-]+)=([^;,]*)").findAll(line).forEach { m ->
            jar[m.groupValues[1]] = m.groupValues[2]
        }
    }
    return response.text
}

private val UPROT_LINK = Regex("^https?://[^\\s\"'<>/]+/uprot[a-z]{0,4}/[^\\s\"'<>]+$", RegexOption.IGNORE_CASE)

private fun tryUprot(b64: String?): String? {
    val clean = b64?.replace(Regex("\\s+"), "") ?: return null
    if (clean.length < 16) return null
    return runCatching {
        String(java.util.Base64.getMimeDecoder().decode(clean), Charsets.UTF_8).trim()
    }.getOrNull()?.takeIf { UPROT_LINK.matches(it) }
}

/** Finds the uprots link; decoys hidden in comments / display:none blocks are stripped first. */
internal fun findButtok(html: String): String? {
    val clean = html
        .replace(Regex("<!--[\\s\\S]*?-->"), "")
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        .replace(
            Regex(
                "<div[^>]*style=[\"'][^\"']*display\\s*:\\s*none[^\"']*[\"'][^>]*>[\\s\\S]*?</div>",
                RegexOption.IGNORE_CASE
            ),
            ""
        )

    // Old format: <span id="buttok" onclick="...atob('...')">, attributes in either order.
    listOf(
        Regex("id=[\"']buttok[\"'][^>]*onclick=[\"'][^\"']*atob\\([\"']([A-Za-z0-9+/=]+)[\"']\\)", RegexOption.IGNORE_CASE),
        Regex("onclick=[\"'][^\"']*atob\\([\"']([A-Za-z0-9+/=]+)[\"']\\)[^\"']*[\"'][^>]*id=[\"']buttok[\"']", RegexOption.IGNORE_CASE)
    ).forEach { re -> re.findAll(clean).forEach { m -> tryUprot(m.groupValues[1])?.let { return it } } }

    // New format: string variables joined inside atob(a + b + 'lit' ...).
    val vars = HashMap<String, String>()
    Regex("(?:\\b(?:let|var|const)\\s+|[;{\\s])([A-Za-z_$][\\w$]*)\\s*=\\s*([\"'`])([A-Za-z0-9+/=\\s]*)\\2")
        .findAll(clean).forEach { vars[it.groupValues[1]] = it.groupValues[3] }
    val literal = Regex("^([\"'`])([\\s\\S]*)\\1$")
    for (m in Regex("atob\\(\\s*([^()]{1,2000}?)\\s*\\)").findAll(clean)) {
        val joined = StringBuilder()
        var ok = true
        for (piece in m.groupValues[1].split('+').map { it.trim() }) {
            val v = literal.find(piece)?.groupValues?.get(2) ?: vars[piece]
            if (v == null) { ok = false; break }
            joined.append(v)
        }
        if (ok) tryUprot(joined.toString())?.let { return it }
    }

    Regex(
        "href=[\"'](https?://[^\"'/]+/uprot[a-z]{0,4}/[^/\"']+/[^/\"']+/?)[\"'][^>]*>\\s*<button",
        RegexOption.IGNORE_CASE
    ).find(clean)?.groupValues?.get(1)?.let { return it }

    // Last resort: any free-standing base64 literal that decodes to an uprots link.
    Regex("[\"'`]([A-Za-z0-9+/]{24,}={0,2})[\"'`]").findAll(clean).forEach { m ->
        tryUprot(m.groupValues[1])?.let { return it }
    }
    return null
}

private fun parseUpCaptcha(html: String): UpCaptcha? {
    val field = Regex("name=[\"'](upcapt_[A-Za-z0-9]+)[\"']").find(html)
        ?.groupValues?.get(1) ?: return null
    val first = Regex(
        "<[^>]+class=[\"'][^\"']*upcaptcha-cell[^\"']*[\"'][^>]*data-idx=",
        RegexOption.IGNORE_CASE
    ).find(html)?.range?.first ?: return null

    val before = html.substring(maxOf(0, first - 4000), first)
    var target: String? = null
    Regex("<strong>([^<]{1,40})</strong>").findAll(before).forEach { m ->
        target = decodeHtmlEntities(m.groupValues[1]).trim()
    }
    val cells = mutableListOf<UpCell>()
    Regex(
        "<[^>]+class=[\"'][^\"']*upcaptcha-cell[^\"']*[\"'][^>]*data-idx=[\"'](\\d+)[\"'][^>]*>[\\s\\S]*?<img[^>]+src=[\"'](data:image/(?:jpeg|png);base64,[A-Za-z0-9+/=]+)[\"']",
        RegexOption.IGNORE_CASE
    ).findAll(html).forEach { m ->
        cells.add(UpCell(m.groupValues[1].toIntOrNull() ?: 0, m.groupValues[2]))
    }
    val wanted = target ?: return null
    if (cells.size < 2) return null
    return UpCaptcha(field, wanted, cells)
}

private suspend fun solveUpCaptcha(cap: UpCaptcha): String? {
    val payload = json.writeValueAsString(
        mapOf(
            "target" to cap.target,
            "images" to cap.cells.map { it.src }
        )
    )
    for (base in listOf(UC_URL, UC_PEER)) {
        val response = try {
            net.post(
                base,
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "x-worker-auth" to UC_KEY
                ),
                data = null,
                requestBody = payload.toRequestBody("application/json".toMediaTypeOrNull()),
                timeout = 30
            )
        } catch (e: Exception) {
            continue
        }
        val data = runCatching { json.readTree(response.text) }.getOrNull() ?: continue
        val indices = data.path("indices")
        if (!indices.isArray) continue
        val picked = mutableListOf<Int>()
        indices.forEach { node ->
            val index = node.asInt(-1)
            val cell = cap.cells.getOrNull(index) ?: return@forEach
            if (cell.idx !in picked) picked.add(cell.idx)
        }
        if (picked.isNotEmpty()) {
            picked.sort()
            return picked.joinToString(",")
        }
    }
    return null
}

// ---------------------------------------------------------------- maxstream

private suspend fun maxstreamPlayerUrl(uprotsUrl: String, ua: String): String? {
    var vid: String? = null

    fun vidFrom(url: String?): String? {
        val value = url ?: return null
        return Regex("/freeswatc[A-Za-z0-9]*/([A-Za-z0-9]+)").find(value)?.groupValues?.get(1)
            ?: Regex("/videostreax/[A-Za-z0-9]+/([A-Za-z0-9]+)").find(value)?.groupValues?.get(1)
    }

    var guessed = false
    var guessResult: String? = null
    suspend fun guess(): String? {
        val v = vid ?: return null
        if (!guessed) {
            guessed = true
            guessResult = guessMaxstreamPlayer(v, ua)
        }
        return guessResult
    }

    suspend fun hop(url: String, referer: String, left: Int): String? {
        val response = try {
            net.get(
                url,
                headers = mapOf("User-Agent" to ua, "Referer" to referer),
                allowRedirects = false,
                timeout = 20
            )
        } catch (e: Exception) {
            return null
        }
        val location = response.headers["location"]
            ?: response.headers["Location"]
            ?: ""
        if (vid == null) vid = vidFrom(url) ?: vidFrom(location)
        val body = response.text
        Regex("rawHex\\s*=\\s*[\"']([a-fA-F0-9]{20,8192})[\"']").find(body)?.let { m ->
            val player = hexToText(m.groupValues[1]).reversed()
            if (Regex("^https?://[^\\s\"'<>]+$").matches(player)) return rememberMaxstreamPlayer(player)
        }
        val next = if (location.isNotBlank()) absUrl(location, url) else ""
        if (MS_PLAYER.matches(next)) return rememberMaxstreamPlayer(next)
        if (next.isNotBlank() && left > 0) {
            hop(next, url, left - 1)?.let { return it }
        }
        if (vid == null) vid = vidFrom(next)
        return guess()
    }

    return try {
        hop(uprotsUrl, "https://maxstream.video/", 1)
    } catch (e: Exception) {
        guess()
    }
}

private val DEMO_FILE = Regex("eh4zhfx737al|cookie\\(\\s*['\"]file_id['\"]\\s*,\\s*['\"]7['\"]", RegexOption.IGNORE_CASE)

private fun isMaxstreamDemo(html: String?): Boolean =
    !html.isNullOrEmpty() && DEMO_FILE.containsMatchIn(html)

private suspend fun maxstreamPage(playerUrl: String, ua: String): String? = try {
    net.get(
        playerUrl,
        headers = mapOf(
            "User-Agent" to ua,
            "Referer" to "https://maxstream.video/"
        ),
        timeout = 20
    ).text
} catch (e: Exception) {
    null
}

private suspend fun maxstreamM3u8(playerUrl: String, ua: String): String? =
    maxstreamPage(playerUrl, ua)?.let(::m3u8FromPlayer)

private fun m3u8FromPlayer(html: String): String? {
    if (isMaxstreamDemo(html)) return null
    var text = html
    val packed = Regex(
        "eval\\(function\\(p,a,c,k,e,d\\)[\\s\\S]*?\\}\\([\\s\\S]*?\\.split\\(['\"]\\|['\"]\\)[\\s\\S]*?\\)\\s*\\)",
        RegexOption.IGNORE_CASE
    ).findAll(html)
    for (match in packed) {
        unpackPacked(match.value)?.let { text += "\n$it" }
    }
    val m = Regex(
        "src\\s*:\\s*[\"'](https?://[^\"'\\s]+\\.m3u8[^\"'\\s]*)[\"']",
        RegexOption.IGNORE_CASE
    ).find(text) ?: Regex(
        "[\"'](https?://[^\"'\\s]+\\.m3u8[^\"'\\s]*)[\"']",
        RegexOption.IGNORE_CASE
    ).find(text)
    return m?.groupValues?.get(1)
}

private fun unpackPacked(packed: String): String? {
    val m = Regex(
        "\\}\\(\\s*'((?:\\\\.|[^'\\\\])*)'\\s*,\\s*(\\d+|\\[\\])\\s*,\\s*(\\d+)\\s*,\\s*'((?:\\\\.|[^'\\\\])*)'\\s*\\.split\\(['\"]\\|['\"]\\)"
    ).find(packed) ?: return null
    val p = m.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
    val a = if (m.groupValues[2] == "[]") 62 else m.groupValues[2].toIntOrNull() ?: 62
    val c = m.groupValues[3].toIntOrNull() ?: return null
    val k = m.groupValues[4].split("|")
    return unpackJs(p, a, c, k)
}

private suspend fun hlsQuality(url: String, headers: Map<String, String>): Int {
    val text = try {
        net.get(url, headers = headers, timeout = 15).text
    } catch (e: Exception) {
        return 0
    }
    val height = bestHeight(text)
    return qualityFromHeight(height).takeIf { it > 0 } ?: 0
}

// ---------------------------------------------------------------- workers

private fun uprotKey(link: String): String? = Regex(
    "^https?://uprot\\.net/(ms(?:fi?|ei)/[A-Za-z0-9+/=_.-]{4,300}?)/?$",
    RegexOption.IGNORE_CASE
).find(link)?.groupValues?.get(1)

private suspend fun cachedPlayer(key: String?): String? {
    if (key.isNullOrBlank()) return null
    val live = maxstreamPrefixes().firstOrNull()
    var fallback: String? = null
    for (base in UC_WORKERS) {
        val response = try {
            net.get(
                "$base/player?k=${enc(key)}",
                headers = mapOf("x-worker-auth" to UC_KEY),
                timeout = 15
            )
        } catch (e: Exception) {
            continue
        }
        val data = runCatching { json.readTree(response.text) }.getOrNull() ?: continue
        val player = data.path("player").asText("")
        if (!MS_PLAYER.matches(player)) continue
        val prefix = MS_PLAYER_PARTS.find(player)?.groupValues?.get(1)
        if (live == null || prefix == live) return player
        if (fallback == null) fallback = player
    }
    return fallback
}

private suspend fun storePlayer(key: String?, player: String) {
    if (key.isNullOrBlank()) return
    val m = Regex(
        "^https?://(?:www\\.)?maxstream\\.video/([A-Za-z0-9]+)/([A-Za-z0-9]+)/?$",
        RegexOption.IGNORE_CASE
    ).find(player) ?: return
    val canonical = "https://maxstream.video/${m.groupValues[1]}/${m.groupValues[2]}"
    val payload = json.writeValueAsString(mapOf("k" to key, "player" to canonical))
    for (base in UC_WORKERS) {
        try {
            val res = net.post(
                "$base/player",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "x-worker-auth" to UC_KEY
                ),
                data = null,
                requestBody = payload.toRequestBody("application/json".toMediaTypeOrNull()),
                timeout = 15
            )
            if (res.isSuccessful) break
        } catch (e: Exception) {
            // Try next worker on quota/network failure.
        }
    }
}

// ---------------------------------------------------------------- misc

fun hexToText(hex: String): String {
    val clean = hex.replace(Regex("[^0-9a-fA-F]"), "")
    val out = StringBuilder(clean.length / 2)
    var i = 0
    while (i + 1 < clean.length) {
        val code = clean.substring(i, i + 2).toIntOrNull(16) ?: 0
        out.append(code.toChar())
        i += 2
    }
    return out.toString()
}

fun JsonNode.asIntOrNull(): Int? = asText("").toIntOrNull()
