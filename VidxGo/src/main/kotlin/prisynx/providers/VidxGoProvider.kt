package prisynx.providers

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import prisynx.providers.core.HlsTokenRenewer
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.bestHeight
import prisynx.providers.core.net
import prisynx.providers.core.qualityFromHeight
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * VidxGo (v.vidxgo.co): IMDb based player page (/<imdb> or /<imdb>/<s>/<e>).
 * The page carries a signed PAGE_PS (inside XOR+base64 scripts); the playlist
 * is obtained with a one-shot ticket (POST /bt/...) exchanged on /t/... for an
 * opaque-code URL (https://<cdn>/<code>/master.m3u8) valid ~3 minutes, so
 * [interceptorFor] renews it during playback.
 */
class VidxGoProvider : TmdbProvider("VidxGo", VidxGo.BASE) {
    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val imdb = meta.imdbId?.removePrefix("tt")?.takeIf { it.isNotBlank() } ?: return false
        val path = if (ref.isTv) "/$imdb/${ref.season ?: 1}/${ref.episode ?: 1}" else "/$imdb"
        val m3u8 = VidxGo.resolvePlaylist(path) ?: return false
        val quality = try {
            qualityFromHeight(bestHeight(net.get(m3u8, headers = VidxGo.MEDIA_HEADERS, timeout = 15).text))
        } catch (e: Exception) {
            0
        }
        callback(
            newExtractorLink(
                source = name,
                name = "VidxGo ${if (quality > 0) "${quality}p" else "HLS"}",
                url = m3u8,
                type = ExtractorLinkType.M3U8
            ) {
                this.quality = quality
                this.referer = "${VidxGo.BASE}/"
                this.headers = VidxGo.MEDIA_HEADERS
                this.extractorData = VidxGo.DATA_PREFIX + path
            }
        )
        return true
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? =
        VidxGo.interceptorFor(extractorLink)
}

object VidxGo {
    const val BASE = "https://v.vidxgo.co"
    const val DATA_PREFIX = "prisynx:vidxgo:"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36"

    /** CDN rejects playlist/segment requests (403) without the Sec-Fetch-* trio and a VidxGo Referer. */
    val MEDIA_HEADERS = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Accept-Language" to "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7",
        "Origin" to BASE,
        "Referer" to "$BASE/",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "cross-site",
        "DNT" to "1"
    )

    private val PAGE_HEADERS = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7",
        "Referer" to "$BASE/",
        "Sec-Fetch-Dest" to "iframe",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "cross-site",
        "Cache-Control" to "no-cache",
        "Pragma" to "no-cache",
        "DNT" to "1"
    )

    private fun apiHeaders(pageUrl: String, extra: Map<String, String>) = mapOf(
        "User-Agent" to UA,
        "Accept" to "*/*",
        "Accept-Language" to "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7",
        "Origin" to BASE,
        "Referer" to pageUrl,
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
        "Cache-Control" to "no-cache"
    ) + extra

    /** Expiry (epoch ms) of each opaque playlist code handed out by /t/. */
    private val expiries = ConcurrentHashMap<String, Long>()

    suspend fun resolvePlaylist(path: String): String? {
        for (attempt in 0..1) {
            val url = try {
                fetchPlaylist(path)
            } catch (e: Exception) {
                null
            }
            if (url != null) return url
            if (attempt == 0) delay(800)
        }
        return null
    }

    private suspend fun fetchPlaylist(path: String): String? {
        val pageUrl = "$BASE$path?se=0"
        val page = net.get(pageUrl, headers = PAGE_HEADERS, timeout = 15, cacheTime = 0)
        if (page.code !in 200..299) return null
        val scripts = decodeScripts(page.text)
        val pagePs = Regex("""PAGE_PS\s*=\s*["']([^"']+)["']""").find(scripts)?.groupValues?.get(1)
            ?: return null
        val sid = UUID.randomUUID().toString()

        val ticket = try {
            val res = net.post(
                "$BASE/bt$path",
                headers = apiHeaders(pageUrl, mapOf("X-Pt" to pagePs, "X-Cs" to sid)),
                requestBody = ByteArray(0).toRequestBody(null),
                timeout = 15,
                cacheTime = 0
            )
            if (res.isSuccessful) jsonField(res.text, "b") else null
        } catch (e: Exception) {
            null
        }
        val tokenHeaders = if (!ticket.isNullOrBlank()) {
            mapOf("X-Bt" to ticket, "X-Cs" to sid, "X-Opq" to "1")
        } else {
            mapOf("X-Pt" to pagePs, "X-Ck" to "", "X-Cs" to sid, "X-Opq" to "1")
        }
        val res = net.get("$BASE/t$path", headers = apiHeaders(pageUrl, tokenHeaders), timeout = 15, cacheTime = 0)
        if (!res.isSuccessful) return null
        val url = jsonField(res.text, "url")?.let(::clean)?.takeIf { it.startsWith("http") && it.contains(".m3u8") }
            ?: return null
        Regex("""["']expire["']\s*:\s*(\d+)""").find(res.text)?.groupValues?.get(1)?.toLongOrNull()?.let { exp ->
            opaqueCode(url)?.let { expiries[it] = exp }
        }
        return url
    }

    private fun opaqueCode(url: String): String? =
        Regex("""^https?://[^/]+/([a-z2-7]{40,90})/""").find(url)?.groupValues?.get(1)

    fun tokenExpiryMs(url: HttpUrl): Long? {
        url.pathSegments.firstOrNull()?.let { code -> expiries[code]?.let { return it } }
        val raw = url.queryParameter("e")?.toLongOrNull() ?: return null
        return if (raw in 1_000_000_000L..9_999_999_999L) raw * 1000L else raw
    }

    private fun clean(url: String) = url.replace("\\/", "/").replace("\\", "")

    private fun jsonField(body: String, field: String): String? =
        Regex("""["']$field["']\s*:\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)

    /** Concatenates every `var k='..',d=atob('..')` XOR-obfuscated inline script. */
    private fun decodeScripts(html: String): String {
        val out = StringBuilder()
        Regex("""var\s+\w+\s*=\s*'([^']+)'\s*,\s*\w+\s*=\s*atob\(\s*'([^']+)'\s*\)""").findAll(html).forEach { m ->
            val key = m.groupValues[1]
            val raw = try {
                android.util.Base64.decode(m.groupValues[2], android.util.Base64.DEFAULT)
            } catch (e: Exception) {
                return@forEach
            }
            out.append(String(ByteArray(raw.size) { i -> (raw[i].toInt() xor key[i % key.length].code).toByte() }, Charsets.UTF_8))
            out.append('\n')
        }
        return out.toString()
    }

    fun interceptorFor(link: ExtractorLink): Interceptor? {
        val data = link.extractorData?.takeIf { it.startsWith(DATA_PREFIX) }?.removePrefix(DATA_PREFIX)
            ?: return null
        // Links saved by older versions stored the full URL; keep only the path.
        val path = data.removePrefix(BASE).removePrefix("/t").let { if (it.startsWith("/")) it else "/$it" }
        val client = app.baseClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
        return try {
            HlsTokenRenewer(
                initialUrl = link.url,
                renew = { runBlocking { withTimeout(25_000L) { resolvePlaylist(path) } } },
                fetch = { url ->
                    val request = Request.Builder().url(url)
                    link.headers.forEach { (k, v) -> request.header(k, v) }
                    client.newCall(request.header("Cache-Control", "no-cache").build()).execute()
                },
                expiryOf = ::tokenExpiryMs,
                refreshLeadMs = 25_000L
            )
        } catch (e: Exception) {
            null
        }
    }
}
