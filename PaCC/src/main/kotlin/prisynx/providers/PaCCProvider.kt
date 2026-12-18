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
import prisynx.providers.core.HlsTokenRenewer
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.UA_PC
import prisynx.providers.core.bestHeight
import prisynx.providers.core.enc
import prisynx.providers.core.json
import prisynx.providers.core.net
import prisynx.providers.core.qualityFromHeight
import java.util.concurrent.TimeUnit

/**
 * PaCC (partite.cc): requests signed short-lived HLS master playlists through
 * /api/play/grant (~2 min TTL, HTTP 410 Gone on expiry). [PaCC.interceptorFor]
 * attaches [HlsTokenRenewer] to renew transparently both before expiry and on
 * 401/403/410 during playback.
 */
class PaCCProvider : TmdbProvider("PaCC", PaCC.BASE) {
    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val imdb = meta.imdbId?.takeIf { it.isNotBlank() } ?: return false
        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        val spec = if (ref.isTv) "episode:$imdb:$season:$episode" else "movie:$imdb"

        val candidates = mutableListOf<PaCC.Playlist>()
        PaCC.resolveSignedPlaylist(spec)?.let { candidates.add(it) }

        // Fallback to HTML scrape only if /api/play/grant failed.
        if (candidates.isEmpty()) {
            candidates.addAll(PaCC.scrapePlaylists(ref.isTv, imdb, season, episode))
        }
        if (candidates.isEmpty()) return false

        var emitted = false
        for (item in candidates) {
            val text = try {
                net.get(
                    item.url,
                    headers = PaCC.MEDIA_HEADERS,
                    timeout = 15,
                    cacheTime = 0
                ).text
            } catch (e: Exception) {
                continue
            }
            if (!text.contains("#EXTM3U")) continue
            val audioLines = Regex("^#EXT-X-MEDIA:.*TYPE=AUDIO.*$", RegexOption.MULTILINE)
                .findAll(text).map { it.value }.toList()
            val italian = audioLines.isEmpty() || audioLines.any { line ->
                Regex("LANGUAGE=\"(it|ita|italiano)", RegexOption.IGNORE_CASE).containsMatchIn(line) ||
                    Regex("NAME=\"[^\"]*(italian|italiano)", RegexOption.IGNORE_CASE).containsMatchIn(line)
            }
            val quality = qualityFromHeight(bestHeight(text))
            callback(
                newExtractorLink(
                    source = name,
                    name = "PaCC ${if (quality > 0) "${quality}p" else "HLS"} \u00B7 Server ${item.server} ${if (italian) "\uD83C\uDDEE\uD83C\uDDF9" else "\uD83C\uDF10"}",
                    url = item.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = quality
                    this.referer = "${PaCC.BASE}/"
                    this.headers = PaCC.MEDIA_HEADERS
                    this.extractorData = PaCC.DATA_PREFIX + spec
                }
            )
            emitted = true
        }
        return emitted
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? =
        PaCC.interceptorFor(extractorLink)
}

object PaCC {
    const val BASE = "https://www.partite.cc"
    const val DATA_PREFIX = "prisynx:pacc:"

    val MEDIA_HEADERS = mapOf(
        "User-Agent" to UA_PC,
        "Referer" to "$BASE/",
        "Accept" to "*/*"
    )

    private val playlistRegex = Regex(
        "(?:https?://[^\\s\"'<>]+)?/hls/[^\\s\"'<>]+?/playlist\\.m3u8(?:\\?[^\\s\"'<>]*)?"
    )
    private val pathRegex = Regex(
        "/hls/(?:p/[^/]+/[^/]+/)?s(\\d+)/(movie|serial)/([^/]+)(?:/(\\d+)/(\\d+))?/playlist\\.m3u8",
        RegexOption.IGNORE_CASE
    )
    private val signedExpiryRegex = Regex("/hls/p/(\\d{9,13})/")

    data class Playlist(
        val url: String,
        val server: Int,
        val kind: String,
        val id: String,
        val season: Int?,
        val episode: Int?
    )

    suspend fun resolveSignedPlaylist(spec: String): Playlist? {
        val parts = spec.split(':')
        val isEpisode = parts.firstOrNull() == "episode"
        val imdb = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        val season = parts.getOrNull(2)?.toIntOrNull() ?: 1
        val episode = parts.getOrNull(3)?.toIntOrNull() ?: 1

        val referer = if (isEpisode) "$BASE/serie-tv/$imdb" else "$BASE/film/$imdb"
        val query = buildString {
            append("type=").append(if (isEpisode) "episode" else "movie")
            append("&id=").append(enc(imdb))
            if (isEpisode) {
                append("&season=").append(season)
                append("&episode=").append(episode)
            }
            append("&_=").append(System.currentTimeMillis())
        }
        val grantUrl = "$BASE/api/play/grant?$query"
        val headers = mapOf(
            "User-Agent" to UA_PC,
            "Accept" to "application/json",
            "Referer" to referer
        )

        for (attempt in 0..1) {
            val response = try {
                net.get(grantUrl, headers = headers, timeout = 15, cacheTime = 0)
            } catch (e: Exception) {
                if (attempt == 0) {
                    delay(400)
                    continue
                }
                return null
            }
            if (response.code in setOf(429, 502, 503, 504) && attempt == 0) {
                delay(400)
                continue
            }
            if (response.code !in 200..299) return null
            val node = runCatching { json.readTree(response.text) }.getOrNull() ?: return null
            val signedPath = node.path("url").asText("").trim()
            if (signedPath.isBlank()) return null
            val fullUrl = absolute(signedPath)
            return parse(fullUrl) ?: Playlist(
                url = fullUrl,
                server = 1,
                kind = if (isEpisode) "serial" else "movie",
                id = imdb,
                season = if (isEpisode) season else null,
                episode = if (isEpisode) episode else null
            )
        }
        return null
    }

    suspend fun scrapePlaylists(isTv: Boolean, imdb: String, season: Int, episode: Int): List<Playlist> {
        val page = if (isTv) "$BASE/serie-tv/$imdb" else "$BASE/film/$imdb"
        val html = try {
            net.get(
                page,
                headers = mapOf("User-Agent" to UA_PC, "Referer" to "$BASE/"),
                timeout = 25,
                cacheTime = 0
            ).text
        } catch (e: Exception) {
            return emptyList()
        }
        return playlistRegex.findAll(html)
            .mapNotNull { match -> parse(absolute(match.value.replace("&amp;", "&"))) }
            .filter { item ->
                if (isTv) {
                    item.kind == "serial" && item.season == season && item.episode == episode
                } else {
                    item.kind == "movie" && item.id.equals(imdb, true)
                }
            }
            .distinctBy { it.url }
            .take(4)
            .toList()
    }

    fun tokenExpiryMs(url: HttpUrl): Long? {
        val raw = signedExpiryRegex.find(url.encodedPath)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        return if (raw in 1_000_000_000L..9_999_999_999L) raw * 1000L else raw
    }

    fun interceptorFor(link: ExtractorLink): Interceptor? {
        val spec = link.extractorData?.takeIf { it.startsWith(DATA_PREFIX) }?.removePrefix(DATA_PREFIX)
            ?: return null
        val client = app.baseClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
        return try {
            HlsTokenRenewer(
                initialUrl = link.url,
                renew = { runBlocking { withTimeout(20_000L) { resolveSignedPlaylist(spec)?.url } } },
                fetch = { url ->
                    val request = Request.Builder().url(url)
                    link.headers.forEach { (k, v) -> request.header(k, v) }
                    client.newCall(request.header("Cache-Control", "no-cache").build()).execute()
                },
                expiryOf = ::tokenExpiryMs
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun absolute(value: String): String =
        if (value.startsWith("http://") || value.startsWith("https://")) value else BASE + value

    private fun parse(value: String): Playlist? {
        val path = pathRegex.find(value) ?: return null
        return Playlist(
            url = value,
            server = path.groupValues[1].toIntOrNull() ?: 1,
            kind = path.groupValues[2].lowercase(),
            id = path.groupValues[3],
            season = path.groupValues[4].toIntOrNull(),
            episode = path.groupValues[5].toIntOrNull()
        )
    }
}
