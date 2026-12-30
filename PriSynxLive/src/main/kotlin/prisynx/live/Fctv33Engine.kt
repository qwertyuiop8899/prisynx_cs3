package prisynx.live

import android.util.Base64
import com.lagradost.cloudstream3.app
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * FCTV33 (RBTV / TCPWE) native Protobuf + AES-128-CBC + `_s2` segment signing client.
 */
object Fctv33Engine {
    private const val API_BASE = "https://apis-data10.tcpwe138stya.ru"
    private val DISCOVERY_URLS = listOf(
        "https://www.rbtvplus.com/",
        "https://www.fctv33go.skin/",
        "https://www.fctv33.com/"
    )
    @Volatile private var discoveredHost: String? = null
    @Volatile private var discoveredAt = 0L

    private fun activeHost(): String {
        if (LiveSettings.hasCustomFctv33Host()) return LiveSettings.fctv33Host
        val now = System.currentTimeMillis()
        discoveredHost?.let { if (now - discoveredAt < 1800_000L) return it }
        for (url in DISCOVERY_URLS) {
            val resolved = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", UA).build()
                http.newCall(req).execute().use { r ->
                    if (r.code in 200..299) r.request.url.host else null
                }
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (resolved != null) {
                discoveredHost = resolved
                discoveredAt = now
                return resolved
            }
        }
        return LiveSettings.DEFAULT_FCTV33_HOST
    }

    private fun referer() = "https://${activeHost()}/"
    private fun origin() = "https://${activeHost()}"
    private const val PLAYER_REFERER = "https://nadia01eo.tn76degree12ec3out.cfd/"
    private const val PLAYER_ORIGIN = "https://nadia01eo.tn76degree12ec3out.cfd"
    private const val AES_KEY = "a7981cc9eb2f4d19dcfea57b101ecd89"
    private const val AES_IV = "8017d3a8f1400d2f"
    private const val DEFAULT_S2_SALT = "00"

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val SPORTS = listOf(1, 2, 3, 7, 9, 11, 14)

    data class FctvMatch(
        val id: String,
        val sportType: Int,
        val sportName: String,
        val title: String,
        val league: String,
        val startMs: Long
    )

    data class FctvChannel(
        val streamId: String,
        val name: String,
        val siteType: Int
    )

    data class ResolvedStream(
        val url: String,
        val headers: Map<String, String>,
        val referer: String
    )

    @Volatile private var cachedMatches: List<FctvMatch> = emptyList()
    @Volatile private var cachedAt = 0L
    @Volatile private var sigCache: String? = null
    @Volatile private var sigAt = 0L
    @Volatile private var s2Salt: String = DEFAULT_S2_SALT

    private val http: OkHttpClient by lazy {
        (runCatching { app.baseClient }.getOrNull() ?: OkHttpClient()).newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun apiHeaders() = mapOf(
        "User-Agent" to UA,
        "Referer" to referer(),
        "Origin" to origin(),
        "Accept" to "*/*"
    )

    private fun httpGetBytes(url: String): ByteArray? = runCatching {
        val rb = Request.Builder().url(url)
        apiHeaders().forEach { (k, v) -> rb.header(k, v) }
        http.newCall(rb.build()).execute().use { r ->
            if (r.code == 200) r.body.bytes() else null
        }
    }.getOrNull()

    private fun httpGetWithSession(url: String): Pair<String, ByteArray>? = runCatching {
        val rb = Request.Builder().url(url)
        apiHeaders().forEach { (k, v) -> rb.header(k, v) }
        http.newCall(rb.build()).execute().use { r ->
            if (r.code != 200) return@use null
            val sess = r.header("rb-session")?.takeIf { it.isNotBlank() } ?: return@use null
            sess to r.body.bytes()
        }
    }.getOrNull()

    private fun readVarint(buf: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var off = start
        while (off < buf.size) {
            val b = buf[off++].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return value to off
    }

    private fun readFields(buf: ByteArray): Map<Int, List<Any>> {
        val fields = HashMap<Int, MutableList<Any>>()
        var off = 0
        while (off < buf.size) {
            val (tag, next) = readVarint(buf, off)
            off = next
            val field = (tag ushr 3).toInt()
            when ((tag and 0x7).toInt()) {
                0 -> {
                    val (v, after) = readVarint(buf, off)
                    off = after
                    fields.getOrPut(field) { mutableListOf() }.add(v)
                }
                2 -> {
                    val (len, start) = readVarint(buf, off)
                    val end = (start + len.toInt()).coerceAtMost(buf.size)
                    val chunk = buf.copyOfRange(start, end)
                    off = end
                    fields.getOrPut(field) { mutableListOf() }.add(chunk)
                }
                1 -> off = (off + 8).coerceAtMost(buf.size)
                5 -> off = (off + 4).coerceAtMost(buf.size)
                else -> break
            }
        }
        return fields
    }

    private fun firstBytes(fields: Map<Int, List<Any>>, key: Int): ByteArray? =
        fields[key]?.firstOrNull() as? ByteArray

    private fun firstLong(fields: Map<Int, List<Any>>, key: Int): Long? =
        fields[key]?.firstOrNull() as? Long

    private fun firstStr(fields: Map<Int, List<Any>>, key: Int): String =
        firstBytes(fields, key)?.toString(Charsets.UTF_8)?.trim().orEmpty()

    private fun sportName(st: Int) = when (st) {
        1 -> "Calcio"
        2 -> "Basket"
        3 -> "Tennis"
        7 -> "Motori"
        9 -> "Football"
        11 -> "Hockey"
        14 -> "Combattimento"
        else -> "Sport"
    }

    private fun fetchSignature(force: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!force) sigCache?.let { if (now - sigAt < 120_000L) return it }
        val bytes = httpGetBytes("$API_BASE/api/common/bs/home?sportType=1")
            ?: return sigCache
        val fields = readFields(bytes)
        for (chunk in fields[10].orEmpty().filterIsInstance<ByteArray>()) {
            for (sub in readFields(chunk)[1].orEmpty().filterIsInstance<ByteArray>()) {
                val sf = readFields(sub)
                val cid = firstLong(sf, 1)?.toInt()
                val sig = firstStr(sf, 2)
                if (cid == 100 && sig.isNotBlank()) {
                    sigCache = sig
                    sigAt = now
                    return sig
                }
            }
        }
        return sigCache
    }

    fun fetchLiveMatches(): List<FctvMatch> {
        val now = System.currentTimeMillis()
        if (cachedMatches.isNotEmpty() && now - cachedAt < 120_000L) return cachedMatches
        var sig = fetchSignature() ?: return cachedMatches
        val out = mutableListOf<FctvMatch>()
        val seen = HashSet<String>()

        for ((idx, st) in SPORTS.withIndex()) {
            var bytes = httpGetBytes("$API_BASE/sfver$sig/api/match/live?sportType=$st&stream=true")
            if (bytes == null && idx == 0) {
                sig = fetchSignature(force = true) ?: break
                bytes = httpGetBytes("$API_BASE/sfver$sig/api/match/live?sportType=$st&stream=true")
            }
            if (bytes == null) continue
            val env = readFields(bytes)
            val payloadBytes = firstBytes(env, 10) ?: continue
            val payload = readFields(payloadBytes)
            for (mc in payload[1].orEmpty().filterIsInstance<ByteArray>()) {
                val mf = readFields(mc)
                val mid = firstLong(mf, 1)?.toString() ?: continue
                if (!seen.add(mid)) continue
                val ts = firstLong(mf, 3) ?: 0L
                val tList = mf[30].orEmpty().filterIsInstance<ByteArray>()
                var title = tList.firstOrNull()?.let { firstStr(readFields(it), 2) }.orEmpty()
                if (title.isBlank()) {
                    val slug = firstBytes(mf, 150)?.let { firstStr(readFields(it), 20) }.orEmpty()
                    if (slug.isNotBlank()) title = slug.replace("-", " ").split(" ")
                        .joinToString(" ") { w -> w.replaceFirstChar { c -> c.uppercase() } }
                }
                if (title.isBlank()) continue
                val league = firstBytes(mf, 10)?.let {
                    firstStr(readFields(it), 3).substringAfter('\u0012').replace(Regex("^[^a-zA-Z0-9]+"), "").trim()
                }.orEmpty()
                out.add(FctvMatch(mid, st, sportName(st), title, league, ts))
            }
        }
        if (out.isNotEmpty()) {
            cachedMatches = out
            cachedAt = now
        }
        return out.ifEmpty { cachedMatches }
    }

    fun fetchMatchChannels(matchId: String, sportType: Int): List<FctvChannel> {
        val url = "$API_BASE/api/match/detail?matchId=$matchId&sportType=$sportType&digit=foth&country=IT&continent=EU"
        val bytes = httpGetBytes(url) ?: return emptyList()
        val env = readFields(bytes)
        val payloadBytes = firstBytes(env, 10) ?: return emptyList()
        val payload = readFields(payloadBytes)
        return payload[2].orEmpty().filterIsInstance<ByteArray>().mapNotNull { sc ->
            val sf = readFields(sc)
            val sid = firstLong(sf, 1)?.toString() ?: return@mapNotNull null
            val name = firstStr(sf, 3).ifBlank { "Canale $sid" }
            val siteType = firstLong(sf, 9)?.toInt() ?: 2001
            FctvChannel(sid, name, siteType)
        }
    }

    fun resolveStream(matchId: String, streamId: String, sportType: Int, siteType: Int): ResolvedStream? {
        val url = "$API_BASE/api/stream/detail?streamId=$streamId&matchId=$matchId&sportType=$sportType&siteType=$siteType&digit=seth&country=IT&continent=EU"
        val (sessionToken, respBytes) = httpGetWithSession(url) ?: return null
        val env = readFields(respBytes)
        val payloadBytes = firstBytes(env, 10) ?: return null
        val payloadFields = readFields(payloadBytes)
        val streamBuf = firstBytes(payloadFields, 2) ?: firstBytes(payloadFields, 1) ?: payloadBytes
        val obfuscated = firstStr(readFields(streamBuf), 4)
        if (obfuscated.isBlank()) return null

        val signedUrl = buildSignedUrl(obfuscated, sessionToken) ?: return null
        return ResolvedStream(
            url = signedUrl,
            referer = PLAYER_REFERER,
            headers = mapOf("User-Agent" to UA, "Referer" to PLAYER_REFERER, "Origin" to PLAYER_ORIGIN)
        )
    }

    private fun rot47(s: String): String = buildString(s.length) {
        for (c in s) {
            val code = c.code
            append(
                when {
                    code in 0x21..0x4F -> (code + 0x2F).toChar()
                    code in 0x50..0x7E -> (code - 0x2F).toChar()
                    else -> c
                }
            )
        }
    }

    private fun buildSignedUrl(obfuscated: String, sessionToken: String): String? = runCatching {
        val decoded = rot47(obfuscated).drop(8)
        val uri = URI(decoded)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(AES_IV.toByteArray(Charsets.UTF_8))
        )
        val encBytes = cipher.doFinal(sessionToken.toByteArray(Charsets.UTF_8))
        val b64 = Base64.encodeToString(encBytes, Base64.NO_WRAP)
        val token = if (sessionToken.length >= 36 && sessionToken[14] == '7') {
            val safe = b64.replace('+', '-').replace('/', '_').replace('=', '.')
            URLEncoder.encode(safe, "UTF-8") + "b"
        } else {
            URLEncoder.encode(b64, "UTF-8") + "a"
        }
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        "${uri.scheme}://${uri.authority}/token-$token${uri.rawPath}$query"
    }.getOrNull()

    private fun decodeRot13B64(input: String): String {
        val s2 = if (input.length > 8) input.substring(8) else input
        val rot = buildString(s2.length) {
            for (c in s2) {
                append(
                    when (c) {
                        in 'a'..'m', in 'A'..'M' -> (c.code + 13).toChar()
                        in 'n'..'z', in 'N'..'Z' -> (c.code - 13).toChar()
                        else -> c
                    }
                )
            }
        }
        return String(Base64.decode(rot, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Resolves `_ctump`/`_ctuph` smart links and appends `_s2` token for CDN segment requests. */
    fun segmentInterceptor(): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url
        val ctump = url.queryParameter("_ctump")
        val ctuph = url.queryParameter("_ctuph")
        var nextUrl = url.toString()

        if (!ctump.isNullOrBlank() && !ctuph.isNullOrBlank()) {
            runCatching {
                val hosts = decodeRot13B64(ctump).split(",")
                val path = decodeRot13B64(ctuph)
                val pick = hosts.firstOrNull { it.startsWith("EU-IT:") || it.startsWith("IT:") }
                    ?: hosts.firstOrNull { it.startsWith("EU:") }
                    ?: hosts.firstOrNull { it.startsWith("WW:") }
                    ?: hosts.firstOrNull()
                val host = pick?.substringAfter('@')?.trim()
                if (!host.isNullOrBlank()) nextUrl = "https://$host$path"
            }
        }

        if (!nextUrl.contains("_s2=")) {
            val parsed = runCatching { URI(nextUrl) }.getOrNull()
            val ver = parsed?.rawQuery?.split("&")
                ?.firstOrNull { it.startsWith("_ver=") }
                ?.substringAfter("_ver=")
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            if (!ver.isNullOrBlank() && parsed != null) {
                val filename = parsed.rawPath.substringAfterLast('/')
                val s2 = md5Hex("$filename,$ver,$s2Salt")
                nextUrl += (if ('?' in nextUrl) "&" else "?") + "_s2=$s2"
            }
        }

        val finalReq = if (nextUrl != url.toString()) req.newBuilder().url(nextUrl).build() else req
        chain.proceed(finalReq)
    }
}
