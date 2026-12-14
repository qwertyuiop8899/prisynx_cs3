package prisynx.providers

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.Request
import prisynx.providers.core.AudioSync
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.ProviderOptions
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.UA_PC
import prisynx.providers.core.VixMedia
import prisynx.providers.core.absUrl
import prisynx.providers.core.fetchVixMaster
import prisynx.providers.core.json
import prisynx.providers.core.net
import prisynx.providers.core.originOf
import prisynx.providers.core.publishCombinedMaster
import prisynx.providers.core.qualityFromHeight
import prisynx.providers.core.qualityFromText
import prisynx.providers.core.qualityLabel
import prisynx.providers.core.vixAudio
import prisynx.providers.core.vixDelayedTracks
import prisynx.providers.core.vixEnglishAudio
import prisynx.providers.core.vixMedia
import prisynx.providers.core.vixSubtitles
import java.net.URI

/**
 * Standalone experimental provider testing direct `vidfast.vc` extraction on
 * Android via CloudStream's [WebViewResolver], paired with VixSrc Italian audio
 * and AutoSync offsets.
 */
class VidFastTestProvider : TmdbProvider("VidFastTest", "https://vidfast.vc") {

    private val qualities = listOf(2160, 1440, 1080, 720)

    private data class CapturedStream(
        val url: String,
        val headers: Map<String, String>,
        val referer: String,
        val cdnHost: String
    )

    private data class Source(
        val url: String,
        val quality: Int,
        val premeasuredLength: Double? = null
    )

    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (meta.title.isBlank() && meta.originalTitle.isBlank()) return false

        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        val pageUrl = if (ref.isTv) {
            "$mainUrl/tv/${ref.id}/$season/$episode?autoPlay=true"
        } else {
            "$mainUrl/movie/${ref.id}?autoPlay=true"
        }

        val (captured, master, info, wyzieSubs) = coroutineScope {
            val web = async { captureViaWebView(pageUrl) }
            val vix = async { fetchVixMaster(ref.id, ref.isTv, season, episode) }
            val sync = async { AudioSync.lookup(meta.imdbId, ref.isTv, season, episode) }
            val subs = async { fetchWyzieSubtitles(ref, season, episode, pageUrl) }
            Quad(web.await(), vix.await(), sync.await(), subs.await())
        }

        if (captured == null) return false

        val sources = expandPlaylist(captured.url, captured.headers)
        if (sources.isEmpty()) return false

        val topSource = sources.maxByOrNull { it.quality } ?: sources.first()
        val length = topSource.premeasuredLength
            ?: AudioSync.playlistLength(topSource.url, captured.headers)

        val tracks = master?.let { vixMedia(it.text, it.url) }.orEmpty()
        val audio = vixAudio(tracks)
        val vixSubs = vixSubtitles(tracks)
        val sync = AudioSync.verdict(info, length, "vidfast")

        if (audio != null && master != null && !sync.measured && length >= 30 && info.jobs.status == null) {
            val reportLength = length.takeIf { it >= 30 } ?: ((meta.runtime ?: 90) * 60.0)
            AudioSync.report(
                mediaKey = info.mediaKey,
                itaAudio = audio.uri,
                engAudio = vixEnglishAudio(tracks)?.uri,
                audioHeaders = master.headers,
                items = listOf(
                    mapOf(
                        "provider" to "vidfast",
                        "server" to captured.cdnHost.ifBlank { "vidfast" },
                        "video_duration" to reportLength,
                        "headers" to captured.headers,
                        "renditions" to sources.map { mapOf("resolution" to it.quality, "url" to it.url) }
                    )
                )
            )
        }

        val extraSubs = selectSubtitles(wyzieSubs)
        extraSubs.forEach { sub ->
            subtitleCallback(newSubtitleFile(sub.name.ifBlank { sub.language }, sub.uri))
        }

        val hostTag = captured.cdnHost.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
        val syncedOnly = ProviderOptions.syncedOnly
        var emitted = 0

        for (source in sources.sortedByDescending { it.quality }) {
            if (audio != null && master != null && (!syncedOnly || sync.delayMs != null)) {
                val delay = sync.delayMs
                val shifted = if (delay != null && delay != 0) {
                    vixDelayedTracks(audio, vixSubs, master.headers, delay)
                } else {
                    audio to vixSubs
                }
                if (shifted != null || !syncedOnly) {
                    val (itaAudio, itaSubs) = shifted ?: (audio to vixSubs)
                    emit(
                        callback = callback,
                        url = publishCombinedMaster(source.url, source.quality, itaAudio, itaSubs + extraSubs),
                        label = "VidFastTest ${qualityLabel(source.quality)} ITA ${sync.badge}$hostTag",
                        quality = source.quality,
                        type = ExtractorLinkType.M3U8,
                        referer = captured.referer,
                        headers = captured.headers
                    )
                    emitted++
                }
            }
            if (!syncedOnly) {
                emit(
                    callback = callback,
                    url = source.url,
                    label = "VidFastTest ${qualityLabel(source.quality)} solo video$hostTag",
                    quality = source.quality,
                    type = ExtractorLinkType.M3U8,
                    referer = captured.referer,
                    headers = captured.headers
                )
                emitted++
            }
        }
        return emitted > 0
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private suspend fun captureViaWebView(pageUrl: String): CapturedStream? {
        val resolver = WebViewResolver(
            interceptUrl = Regex(
                "^(?!.*(?:doubleclick|googlesyndication|adservice|analytics|telemetry|/wyzie|/cdn-cgi/)).*(?:\\.m3u8(?:$|\\?|#)|master\\.txt(?:$|\\?|#))",
                RegexOption.IGNORE_CASE
            ),
            userAgent = null,
            useOkhttp = false,
            timeout = 35_000L
        )
        val req: Request = try {
            resolver.resolveUsingWebView(url = pageUrl, referer = "$mainUrl/").first
        } catch (e: Exception) {
            null
        } ?: return null

        val streamUrl = req.url.toString()
        val ua = req.header("User-Agent")
            ?: WebViewResolver.getWebViewUserAgent()
            ?: UA_PC
        val referer = req.header("Referer")?.ifBlank { null } ?: "$mainUrl/"
        val origin = req.header("Origin")?.ifBlank { null }
            ?: originOf(referer).ifBlank { mainUrl }
        val headers = linkedMapOf(
            "User-Agent" to ua,
            "Referer" to referer,
            "Origin" to origin
        )
        req.header("Cookie")?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        val host = runCatching { URI(streamUrl).host.orEmpty() }.getOrDefault("")
        return CapturedStream(streamUrl, headers, referer, host)
    }

    private suspend fun expandPlaylist(
        url: String,
        headers: Map<String, String>
    ): List<Source> {
        val text = try {
            net.get(url, headers = headers, timeout = 15).text
        } catch (e: Exception) {
            return listOf(Source(url, inferQuality(url, 1080)))
        }
        if (text.contains("#EXT-X-STREAM-INF")) {
            val byQuality = linkedMapOf<Int, Pair<Int, String>>()
            val lines = text.split('\n')
            for (i in 0 until lines.size - 1) {
                val line = lines[i].trim()
                if (!line.startsWith("#EXT-X-STREAM-INF:")) continue
                val resMatch = Regex("RESOLUTION=(\\d+)x(\\d+)").find(line)
                val width = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val height = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val bandwidth = Regex("BANDWIDTH=(\\d+)").find(line)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val quality = when {
                    width >= 3200 || height >= 2000 -> 2160
                    width >= 2400 || height >= 1350 -> 1440
                    width >= 1800 || height >= 1000 -> 1080
                    width >= 1100 || height >= 700 -> 720
                    else -> qualityFromHeight(height).takeIf { it > 0 } ?: continue
                }
                if (quality !in qualities && quality < 720) continue
                val uri = lines[i + 1].trim()
                if (uri.isBlank() || uri.startsWith("#")) continue
                val prev = byQuality[quality]
                if (prev == null || bandwidth > prev.first) {
                    byQuality[quality] = bandwidth to absUrl(uri, url)
                }
            }
            if (byQuality.isNotEmpty()) {
                return byQuality.entries.map { Source(it.value.second, it.key) }
            }
        }
        if (text.contains("#EXTM3U") && text.contains("#EXTINF:")) {
            return listOf(
                Source(
                    url = url,
                    quality = inferQuality(url, 1080),
                    premeasuredLength = AudioSync.playlistLength(text)
                )
            )
        }
        return listOf(Source(url, inferQuality(url, 1080)))
    }

    private fun inferQuality(url: String, fallback: Int): Int =
        qualityFromText(url).takeIf { it > 0 } ?: fallback

    private suspend fun fetchWyzieSubtitles(
        ref: MediaRef,
        season: Int,
        episode: Int,
        referer: String
    ): List<VixMedia> {
        val wyzieUrl = if (ref.isTv) {
            "$mainUrl/wyzie?id=${ref.id}&season=$season&episode=$episode"
        } else {
            "$mainUrl/wyzie?id=${ref.id}"
        }
        val headers = mapOf(
            "User-Agent" to UA_PC,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to referer,
            "Origin" to mainUrl
        )
        val body = try {
            net.get(wyzieUrl, headers = headers, timeout = 6).text
        } catch (e: Exception) {
            return emptyList()
        }
        val root = runCatching { json.readTree(body) }.getOrNull() ?: return emptyList()
        if (!root.isArray) return emptyList()
        val out = mutableListOf<VixMedia>()
        root.forEach { node ->
            val url = node.path("url").asText("").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) return@forEach
            val lang = node.path("language").asText("").trim().lowercase()
            val display = node.path("display").asText("").trim().ifBlank { lang }
            out.add(
                VixMedia(
                    uri = url,
                    type = "SUBTITLES",
                    language = lang,
                    name = display,
                    forced = false
                )
            )
        }
        return out
    }

    private fun selectSubtitles(all: List<VixMedia>): List<VixMedia> {
        val priority = listOf("it", "ita", "en", "eng")
        return all.filter { sub ->
            val l = sub.language.lowercase()
            val n = sub.name.lowercase()
            l in priority || n.contains("italian") || n.contains("english")
        }.distinctBy { it.uri }.take(12)
    }
}
