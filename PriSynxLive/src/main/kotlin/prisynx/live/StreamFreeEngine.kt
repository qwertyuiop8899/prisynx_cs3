package prisynx.live

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.app
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * StreamFree (strmfree.link -> strmfree.pk / strmfree.st / streamfree.top) client.
 * Pure HTTP JSON + embed `_0x` token extraction -> signed HLS playlist.
 */
object StreamFreeEngine {
    private const val DIR_URL = "https://strmfree.link/api/domains"
    private val FALLBACK_MIRRORS = listOf("strmfree.pk", "strmfree.st", "streamfree.top")
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val mapper = ObjectMapper()
    private val http: OkHttpClient by lazy {
        (runCatching { app.baseClient }.getOrNull() ?: OkHttpClient()).newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    data class StreamFreeEvent(
        val id: String,
        val key: String,
        val title: String,
        val category: String,
        val isLive: Boolean,
        val timeLabel: String,
        val poster: String?
    )

    data class ResolvedStream(
        val label: String,
        val url: String,
        val referer: String,
        val origin: String
    )

    @Volatile private var mirrorCache: String? = null
    @Volatile private var mirrorAt = 0L
    @Volatile private var eventsCache: List<StreamFreeEvent> = emptyList()
    @Volatile private var eventsAt = 0L

    private fun get(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val rb = Request.Builder().url(url).header("User-Agent", UA)
        headers.forEach { (k, v) -> rb.header(k, v) }
        http.newCall(rb.build()).execute().use { r ->
            if (r.code in 200..299) r.body.string() else null
        }
    }.getOrNull()

    private fun candidateMirrors(): List<String> {
        val candidates = mutableListOf<String>()
        runCatching {
            val txt = get(DIR_URL, mapOf("Accept" to "application/json"))?.trim().orEmpty()
            val node = mapper.readTree(txt)
            val arr = if (node.isArray) node else node.path("domains")
            if (arr.isArray) {
                arr.forEach { it.asText("").trim().takeIf { s -> s.isNotBlank() }?.let(candidates::add) }
            }
        }
        FALLBACK_MIRRORS.forEach { if (it !in candidates) candidates.add(it) }
        return candidates.map { it.removePrefix("https://").removePrefix("http://").trimEnd('/') }.distinct()
    }

    private fun activeMirror(): String {
        val now = System.currentTimeMillis()
        mirrorCache?.let { if (now - mirrorAt < 1800_000L) return it }
        for (clean in candidateMirrors()) {
            val body = get("https://$clean/streams", mapOf("Accept" to "application/json"))
            if (!body.isNullOrBlank() && body.trimStart().startsWith("{")) {
                mirrorCache = clean
                mirrorAt = now
                return clean
            }
        }
        return FALLBACK_MIRRORS.first()
    }

    fun fetchEvents(): List<StreamFreeEvent> {
        val now = System.currentTimeMillis()
        if (eventsCache.isNotEmpty() && now - eventsAt < 90_000L) return eventsCache
        var root: JsonNode? = null
        val tried = buildList {
            mirrorCache?.let(::add)
            addAll(candidateMirrors())
        }.distinct()
        for (domain in tried) {
            val text = get("https://$domain/streams", mapOf("Accept" to "application/json")) ?: continue
            val parsed = runCatching { mapper.readTree(text) }.getOrNull()
            if (parsed != null && (parsed.has("streams") || parsed.size() > 0)) {
                root = parsed
                mirrorCache = domain
                mirrorAt = now
                break
            }
        }
        val validRoot = root ?: return eventsCache
        val streamsObj = validRoot.path("streams").takeIf { it.isObject } ?: validRoot
        val list = mutableListOf<StreamFreeEvent>()
        val fields = streamsObj.fields()
        while (fields.hasNext()) {
            val (cat, arr) = fields.next()
            if (!arr.isArray) continue
            for (o in arr) {
                val key = o.path("stream_key").asText("").ifBlank { o.path("id").asText("") }.trim()
                val title = o.path("name").asText("").ifBlank { o.path("title").asText("") }.trim()
                if (key.isBlank() || title.isBlank()) continue
                val status = o.path("status").asText("").lowercase()
                val isLive = o.path("live").asBoolean(false) || status == "live" || o.path("is_live").asBoolean(false)
                val poster = o.path("poster").asText("").ifBlank { o.path("image").asText("") }.trim()
                    .takeIf { it.startsWith("http") }
                val timeLabel = o.path("time").asText("").ifBlank { o.path("start_time").asText("") }.trim()
                list.add(
                    StreamFreeEvent(
                        id = o.path("id").asText("").ifBlank { key },
                        key = key,
                        title = title,
                        category = cat,
                        isLive = isLive,
                        timeLabel = timeLabel,
                        poster = poster
                    )
                )
            }
        }
        val sorted = list.sortedWith(compareByDescending<StreamFreeEvent> { it.isLive }.thenBy { it.category })
        if (sorted.isNotEmpty()) {
            eventsCache = sorted
            eventsAt = now
        }
        return sorted.ifEmpty { eventsCache }
    }

    fun resolveStreams(streamKey: String, category: String): List<ResolvedStream> {
        val domain = activeMirror()
        val catHint = category.ifBlank { "soccer" }
        val srcText = get("https://$domain/api/v1/sources/$streamKey", mapOf("Accept" to "application/json"))
            ?: return emptyList()

        val sources = runCatching { mapper.readTree(srcText).path("sources") }.getOrNull()
        if (sources == null || !sources.isArray || sources.size() == 0) return emptyList()

        val serverName = runCatching {
            val srv = get("https://$domain/get-stream-key/$streamKey", mapOf("Accept" to "application/json")).orEmpty()
            mapper.readTree(srv).path("server_name").asText("externalcdn").ifBlank { "externalcdn" }
        }.getOrDefault("externalcdn")

        val out = mutableListOf<ResolvedStream>()
        val playerRef = "https://$domain/player/$catHint/$streamKey"
        for (src in sources) {
            if (!src.path("live").asBoolean(true) && sources.size() > 1) continue
            val embedUrl = src.path("url").asText("").trim()
            if (embedUrl.isBlank()) continue

            val variant = embedUrl.substringBefore('?').substringAfterLast('/')
            val qRaw = src.path("quality").asText("").trim().uppercase()
            val qLabel = when {
                variant.contains("1080") || qRaw.contains("1080") || qRaw.contains("FHD") -> "1080p"
                variant.contains("720") || qRaw.contains("720") -> "720p"
                variant.contains("540") || qRaw.contains("540") || qRaw == "SD" -> "540p"
                else -> qRaw.ifBlank { "Live" }
            }

            val embedHtml = get(embedUrl, mapOf("Referer" to playerRef)) ?: continue

            val tokMatch = Regex("""const\s+_0x\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL).find(embedHtml)
            val tokObj = tokMatch?.groupValues?.get(1)?.let { runCatching { mapper.readTree(it) }.getOrNull() }
            val qualKey = when {
                variant.contains("1080") -> "1080p"
                variant.contains("540") -> "540p"
                else -> "720p"
            }
            val tok = tokObj?.get(variant)
                ?: tokObj?.get(qualKey)
                ?: tokObj?.get(qRaw)
                ?: tokObj?.fields()?.let { if (it.hasNext()) it.next().value else null }

            val path = when (serverName) {
                "externalcdn" -> "/live-externalcdn/$variant/index.m3u8"
                "origin" -> "/live/$variant/index.m3u8"
                else -> "/live-cdn/$variant/index.m3u8"
            }
            val t = tok?.path("_t")?.asText("").orEmpty()
            val m3u8 = if (t.isNotBlank() && tok != null) {
                val e = tok.path("_e").asText("")
                if (tok.has("_s") || tok.has("_ta") || tok.has("_sa")) {
                    val ta = tok.path("_ta").asText("")
                    val s = tok.path("_s").asText("")
                    val sa = tok.path("_sa").asText("")
                    "https://$domain$path?_t=$t&_ta=$ta&_e=$e&_s=$s&_sa=$sa"
                } else {
                    val n = tok.path("_n").asText("")
                    "https://$domain$path?_t=$t&_e=$e&_n=$n"
                }
            } else {
                "https://$domain$path"
            }
            out.add(
                ResolvedStream(
                    label = "StreamFree $qLabel",
                    url = m3u8,
                    referer = embedUrl,
                    origin = "https://$domain"
                )
            )
        }
        return out
    }
}
