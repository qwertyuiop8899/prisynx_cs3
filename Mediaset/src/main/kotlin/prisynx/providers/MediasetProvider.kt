package prisynx.providers

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import prisynx.mediaset.MediasetAuth
import prisynx.mediaset.MediasetSettings
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.UA_PC
import prisynx.providers.core.absUrl
import prisynx.providers.core.bestHeight
import prisynx.providers.core.enc
import prisynx.providers.core.json
import prisynx.providers.core.net
import prisynx.providers.core.normalizeTitle
import prisynx.providers.core.qualityFromHeight
import prisynx.providers.core.qualityFromText
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Mediaset Infinity & WittyTV provider backed by official JSON feeds and APIs.
 *
 * Catalogue & search use ThePlatform JSON feeds (`mediaset-prod-all-series-v2`
 * and `mediaset-prod-all-programs-v2`) plus the WittyTV app JSON API (`/hp`,
 * `/resolve`, `/content?postid=`) instead of HTML scraping.
 *
 * Playback supports:
 *  - Clear signed live DASH (`hdntl` cookie) + VOD clear HLS / 1080p clear DASH.
 *  - Native Android Widevine CENC DASH with KID-verified HD upgrade (`bestDash`).
 *  - Optional Mediaset QR/account token (`MediasetAuth`) and EasyProxy fallback.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
class MediasetProvider : TmdbProvider("Mediaset", MEDIASET_ORIGIN) {
    override val supportsMovies = true
    override val supportsTv = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)

    private data class LiveChannel(
        val code: String,
        val title: String,
        val slug: String,
        val logo: String
    ) {
        val url: String get() = "$MEDIASET_ORIGIN/diretta/${slug}_c$code"
    }

    private data class AuthSession(
        val bearer: String,
        val headers: Map<String, String>
    )

    private sealed class NativeRef {
        data class Live(val code: String) : NativeRef()
        data class Video(val guid: String) : NativeRef()
        data class Series(val seriesId: String) : NativeRef()
        data class Witty(val url: String) : NativeRef()
    }

    private data class RowSpec(val label: String, val query: String)

    private data class SectionSpec(
        val label: String,
        val sections: Set<String>,
        val seriesLimit: Int,
        val videoLimit: Int,
        val videoQuery: String,
        val videoPerSeries: Int,
        val videosFirst: Boolean = false
    )

    private data class SectionSeries(
        val id: String,
        val title: String,
        val poster: String,
        val year: Int?,
        val updated: Long,
        val section: String,
        val relevance: Int,
        val pageUrl: String
    )

    private data class SeriesMeta(
        val title: String,
        val plot: String,
        val poster: String,
        val background: String,
        val year: Int?,
        val tags: List<String>,
        val pageUrl: String
    )

    private data class FeedEpisode(
        val guid: String,
        val title: String,
        val season: Int,
        val seasonTitle: String,
        val number: Int,
        val published: Long,
        val duration: Int,
        val description: String?,
        val isClip: Boolean,
        val subBrandTitle: String,
        val subBrandDescription: String,
        val subBrandId: String,
        val order: Int
    )

    private data class SeriesFeed(
        val episodes: List<Episode>,
        val seasons: List<SeasonData>
    )

    private data class WittyItem(
        val guid: String,
        val title: String,
        val date: String,
        val published: Long,
        val duration: String,
        val minutes: Int?,
        val poster: String,
        val isFull: Boolean
    )

    private val feedHeaders = mapOf(
        "User-Agent" to UA_PC,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$MEDIASET_ORIGIN/",
        "Origin" to MEDIASET_ORIGIN
    )

    private val wittyHeaders = mapOf(
        "User-Agent" to UA_PC,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$WITTY_ORIGIN/",
        "Origin" to WITTY_ORIGIN
    )

    private fun webHeaders(origin: String = MEDIASET_ORIGIN): Map<String, String> = mapOf(
        "User-Agent" to UA_PC,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$origin/",
        "Origin" to origin
    )

    private val liveChannels = listOf(
        LiveChannel("C5", "Canale 5", "canale5", "$IMG_BY_PREFIX%3Ac7fdac8a-ce6e-4229-ada6-70b5cdcd6f67%2FCanale-c5.png/single/240/240"),
        LiveChannel("I1", "Italia 1", "italia1", "$IMG_BY_PREFIX%3A19664e52-24e3-4e5a-8277-d5fa44783526%2FCanale-i1.png/single/240/240"),
        LiveChannel("R4", "Rete 4", "rete4", "$IMG_BY_PREFIX%3A96714c80-27f9-4fdc-8933-0ba0c59b8880%2FCanale-r4.png/single/240/240"),
        LiveChannel("LB", "20 Mediaset", "20mediaset", "$IMG_BY_PREFIX%3A14caf546-269f-43b3-a4ba-97947a8d6ac3%2FCanale-20.png/single/240/240"),
        LiveChannel("KI", "Iris", "iris", "$IMG_BY_PREFIX%3A2a469382-3575-491c-aef3-22d406f2ac3c%2FCanale-iris.png/single/240/240"),
        LiveChannel("KA", "La5", "la5", "$IMG_BY_PREFIX%3A53112522-7290-4f57-98e9-d690bb16a8b8%2FCanale-la5.png/single/240/240"),
        LiveChannel("B6", "Cine34", "cine34", "$IMG_BY_PREFIX%3A81502fd5-df16-4609-904f-8ac6292bd520%2FCanale-cine34.png/single/240/240"),
        LiveChannel("FU", "Focus", "focus", "$IMG_BY_PREFIX%3A88c0bfb9-a265-400b-a50c-cb7e4ac20453%2FCanale-focus.png/single/240/240"),
        LiveChannel("LT", "Top Crime", "topcrime", "$IMG_BY_PREFIX%3Ae8da0fb5-6b97-42b3-be87-886ffc081416%2FCanale-topcrime.png/single/240/240"),
        LiveChannel("I2", "Italia 2", "italia2", "$IMG_BY_PREFIX%3Afb9292b4-f772-4c43-9d94-421255cac978%2FCanale-i2.png/single/240/240"),
        LiveChannel("KQ", "Mediaset Extra", "mediasetextra", "$IMG_BY_PREFIX%3Aa1302374-a10c-453e-9159-429e3cd252d7%2FCanale-extra.png/single/240/240"),
        LiveChannel("TS", "Twentyseven", "twentyseven", "$IMG_BY_PREFIX%3Af7b354af-0cce-42cc-b5b2-2a8ad30068b5%2FCanale-twentyseven27.png/single/240/240"),
        LiveChannel("KB", "Boing", "kids", "$IMG_BY_PREFIX%3Af0a9bd4e-ca8c-4eec-a58b-018548963cc7%2FCanale-boing2.png/single/240/240"),
        LiveChannel("LA", "Cartoonito", "kids", "$IMG_BY_PREFIX%3Aa6eaba17-9ef7-410f-835a-65d6ebb3053b%2FCanale-cartoonito.png/single/240/240"),
        LiveChannel("KF", "TGCOM24", "video", "$IMG_BY_PREFIX%3A28e19adc-09a5-4e45-97e4-5dbe97f1bef1%2FCanale-tgcom.png/single/240/240"),
        LiveChannel("MY", "Mediaset Italia", "mediaset-international", "$IMG_BY_PREFIX%3Ad30945f6-0fc2-430a-8caf-2763832e09ae%2FCanale-Mita-eu.png/single/240/240"),
        LiveChannel("EC", "Radio 105 TV", "105.net", "$IMG_BY_PREFIX%3A973fdc37-6534-4567-a3df-d4c3a13595f8%2FCanale-radio105TV.png/single/240/240"),
        LiveChannel("ER", "R101 TV", "r101_b7871969", "$IMG_BY_PREFIX%3A6d1d7323-bb98-4fbb-bb14-1c9fd364a710%2FCanale-r101tv.png/single/240/240"),
        LiveChannel("EW", "Virgin Radio TV", "virginradio.it", "$IMG_BY_PREFIX%3Ae3ab66d2-2240-42b1-b06d-229968341cf6%2FCanale-virginradiotv.png/single/240/240"),
        LiveChannel("BB", "Radio Monte Carlo TV", "radiomontecarlo.net", "$IMG_BY_PREFIX%3A60b9870c-b4a8-44d8-b0d0-4fb60f8e9841%2FCanale-rmctv.png/single/240/240"),
        LiveChannel("U4", "Radio Norba TV", "radio-norba-tv", "$IMG_BY_PREFIX%3Af904db45-45c0-4ae1-b523-cb0ab4937751%2FCanale-radionorbatv.png/single/240/240")
    )

    private val sectionSpecs = listOf(
        SectionSpec(
            "Programmi TV",
            setOf("programmi-tv", "calcio-e-sport"),
            62, 30,
            "byTags=${enc("Intrattenimento|Informazione")}&sort=${enc("updated|desc")}",
            8
        ),
        SectionSpec(
            "Fiction e Serie TV",
            setOf("fiction", "serie-tv", "microdrama"),
            204, 40,
            "byTags=${enc("Fiction|Serie TV")}&sort=${enc("updated|desc")}",
            2
        ),
        SectionSpec(
            "Documentari",
            setOf("documentari", "cinema"),
            34, 58,
            "byTags=${enc("Documentari")}&sort=${enc("updated|desc")}",
            3,
            videosFirst = true
        ),
        SectionSpec(
            "Kids",
            setOf("kids"),
            52, 24,
            "byTags=${enc("Kids|Cartoni")}&sort=${enc("updated|desc")}",
            6
        )
    )

    private val cinemaQuery = "byProgramType=movie&sort=${enc("updated|desc")}"

    private val fallbackRows = listOf(
        RowSpec("Programmi TV", "byTags=${enc("Intrattenimento")}&sort=${enc("updated|desc")}"),
        RowSpec("Fiction e Serie TV", "byTags=${enc("Fiction")}&sort=${enc("updated|desc")}"),
        RowSpec("Documentari", "byTags=${enc("Documentari")}&sort=${enc("updated|desc")}"),
        RowSpec("Kids", "byTags=${enc("Kids")}&sort=${enc("updated|desc")}")
    )

    @Volatile
    private var sectionCache: List<SectionSeries>? = null

    @Volatile
    private var sectionCacheAt = 0L

    @Volatile
    private var wittyCardsCache: List<SearchResponse>? = null

    @Volatile
    private var wittyCardsAt = 0L

    // ------------------------------------------------------------ URL helpers

    private fun channelOf(code: String): LiveChannel? =
        liveChannels.firstOrNull { it.code.equals(code, ignoreCase = true) }

    private fun originFor(url: String): String =
        if (url.contains("wittytv.it", ignoreCase = true)) WITTY_ORIGIN else MEDIASET_ORIGIN

    private fun parseNative(value: String): NativeRef? {
        val clean = value.trim().substringBefore('?').substringBefore('#')
        val uri = try {
            URI(clean)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host == "wittytv.it") {
            val first = uri.path.orEmpty().split('/').firstOrNull { it.isNotBlank() } ?: return null
            return NativeRef.Witty("$WITTY_ORIGIN/$first/")
        }
        if (host != "mediasetinfinity.mediaset.it" && host != "mediasetplay.mediaset.it") {
            return null
        }

        val parts = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null

        if (parts[0] != "diretta") {
            val seriesId = SERIES_ID_SUFFIX.find(parts.last())?.groupValues?.get(1)
            if (seriesId != null) return NativeRef.Series(seriesId.uppercase())
        }

        when (parts[0]) {
            "diretta" -> {
                val last = parts.getOrNull(1) ?: return null
                val code = Regex("_c([A-Za-z0-9]{2,4})$").find(last)?.groupValues?.get(1)
                    ?: last.substringAfterLast('_').removePrefix("c")
                return code.takeIf { it.isNotBlank() }?.let { NativeRef.Live(it.uppercase()) }
            }
            "serie" -> {
                val id = parts.drop(1).firstOrNull { it.startsWith("SE", true) && it.length >= 3 }
                    ?: parts.getOrNull(1)
                return id?.takeIf { it.startsWith("SE", true) }?.let { NativeRef.Series(it.uppercase()) }
            }
            "video", "programmi-tv", "movie" -> {
                val last = parts.last()
                val guid = Regex("_([A-Za-z][0-9A-Za-z]{7,})$").find(last)?.groupValues?.get(1)
                    ?: last.substringAfterLast('_').takeIf { it.length >= 8 }
                return guid?.let { NativeRef.Video(it.uppercase()) }
            }
        }
        return null
    }

    fun ownsUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.contains("mediaset:", ignoreCase = true)) return true
        if (parseNative(trimmed) != null) return true
        val host = runCatching { URI(trimmed).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()
        return host == "mediasetinfinity.mediaset.it" || host == "mediasetplay.mediaset.it" || host == "wittytv.it"
    }

    private fun seriesUrl(seriesId: String) = "$MEDIASET_ORIGIN/serie/$seriesId"
    private fun videoUrlOf(node: JsonNode): String =
        absUrl(node.path("mediasetprogram\$videoPageUrl").asText(""), "$MEDIASET_ORIGIN/")
    private fun videoUrlForGuid(guid: String) = "$MEDIASET_ORIGIN/video/v_$guid"

    internal fun titleFromSlug(path: String): String {
        val noExt = path.trimEnd('/').substringAfterLast('/')
        val base = if (GUID_REGEX.matches(noExt)) {
            path.trimEnd('/').substringBeforeLast('/').substringAfterLast('/')
        } else {
            noExt.substringBefore("_SE").substringBefore("_F")
        }
        return base.replace('-', ' ').trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            .joinToString(" ") { w -> w.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() } }
    }

    // ------------------------------------------------------------ JSON feed helpers

    private suspend fun feedQuery(
        query: String,
        timeout: Long = 30,
        fields: String = FEED_CARD_FIELDS
    ): List<JsonNode> {
        val url = "$PROGRAMS_FEED?form=json&$query&fields=${enc(fields)}"
        val body = try {
            net.get(url, headers = feedHeaders, timeout = timeout).text
        } catch (_: Exception) {
            return emptyList()
        }
        return runCatching { json.readTree(body).path("entries").toList() }.getOrDefault(emptyList())
    }

    private suspend fun fetchEntry(guid: String): JsonNode? =
        feedQuery("range=1-1&byGuid=${enc(guid)}", timeout = 25, fields = FEED_DETAIL_FIELDS).firstOrNull()

    private suspend fun fetchSeries(seriesId: String): List<JsonNode> {
        val full = "http://data.entertainment.tv.theplatform.eu/entertainment/data/Program/guid/$ACCOUNT_ID/$seriesId"
        val base = "sort=${enc("mediasetprogram\$publishInfo_lastPublished|desc")}&bySeriesId=${enc(full)}"
        val episodes = feedQuery("range=1-100&byProgramType=episode&$base", fields = FEED_DETAIL_FIELDS)
            .filter { isPlayable(it) && !isTrailer(it) && isWantedProgram(it) }
        if (episodes.isNotEmpty()) return episodes
        return feedQuery("range=1-100&$base", fields = FEED_DETAIL_FIELDS)
            .filter { isPlayable(it) && !isTrailer(it) && isWantedProgram(it) }
    }

    private fun text(node: JsonNode, vararg fields: String): String {
        for (field in fields) {
            val value = node.path(field).asText("").trim()
            if (value.isNotBlank()) return value
        }
        return ""
    }

    private fun thumbUrl(node: JsonNode, keys: List<String>): String {
        val thumbs = node.path("plprogram\$thumbnails")
        if (!thumbs.isObject) return ""
        for (key in keys) {
            val value = thumbs.path(key)
            val url = value.path("plprogram\$url").asText("").ifBlank { value.path("url").asText("") }
            if (url.isNotBlank()) return url
        }
        for (value in thumbs) {
            val url = value.path("plprogram\$url").asText("").ifBlank { value.path("url").asText("") }
            if (url.isNotBlank()) return url
        }
        return ""
    }

    private fun posterOf(node: JsonNode): String = thumbUrl(
        node,
        listOf(
            "image_vertical-264x396",
            "image_vertical-192x288",
            "image_vertical-168x252",
            "image_keyframe_poster-360x203",
            "image_header_poster-768x480",
            "img_s_master_16_9-1920x1080"
        )
    )

    private fun backgroundOf(node: JsonNode): String = thumbUrl(
        node,
        listOf(
            "image_header_poster-1440x433",
            "image_header_poster-768x480",
            "image_keyframe_poster-1280x720",
            "img_s_master_16_9-1920x1080"
        )
    )

    private fun descriptionOf(node: JsonNode): String = text(node, "plprogram\$longDescription", "description")

    private fun yearOf(node: JsonNode): Int? =
        node.path("plprogram\$year").asText("").trim().toIntOrNull()
            ?: node.path("plprogram\$year").asInt(0).takeIf { it > 0 }

    private fun durationOf(node: JsonNode): Int? =
        node.path("mediasetprogram\$duration").asInt(0).takeIf { it > 0 }?.let { (it / 60).coerceAtLeast(1) }

    private fun tagsOf(node: JsonNode): List<String> {
        val genres = node.path("mediasetprogram\$genres")
        val out = mutableListOf<String>()
        if (genres.isArray) {
            genres.forEach { g ->
                val value = if (g.isTextual) g.asText("").trim() else g.path("name").asText("").trim()
                if (value.isNotBlank()) out.add(value)
            }
        } else {
            val value = genres.asText("").trim()
            if (value.isNotBlank()) out.add(value)
        }
        return out.distinct()
    }

    private fun guidOf(node: JsonNode): String =
        node.path("guid").asText("").trim().ifBlank { text(node, "id").substringAfterLast('/') }

    private fun seriesSuffix(node: JsonNode): String =
        node.path("plprogram\$seriesId").asText("").trim().substringAfterLast('/')

    private fun brandTitleOf(node: JsonNode): String =
        text(node, "mediasetprogram\$brandTitle", "title")

    private fun isTrailer(node: JsonNode): Boolean {
        val title = node.path("title").asText("").trim()
        val editorial = node.path("mediasetprogram\$editorialType").asText("").trim()
        return title.startsWith("Trailer", true) ||
            title.startsWith("Promo", true) ||
            editorial.equals("Trailer", true) ||
            editorial.equals("Promo", true)
    }

    private fun isWantedProgram(node: JsonNode): Boolean {
        val type = node.path("plprogram\$programType").asText("").trim().lowercase()
        val editorial = node.path("mediasetprogram\$editorialType").asText("").trim().lowercase()
        if (editorial.contains("clip") || editorial.contains("extra") ||
            editorial.contains("anticip") || editorial.contains("trailer") ||
            editorial.contains("promo") || editorial.contains("sigla") ||
            editorial.contains("riassunto")
        ) return false
        if (type.isNotBlank()) return type == "episode" || type == "movie"
        return true
    }

    private fun isPlayable(node: JsonNode): Boolean {
        if (MediasetSettings.hasToken) return true
        val rights = node.path("mediasetprogram\$channelsRights")
        if (rights.isMissingNode || rights.isNull) return true
        val values = when {
            rights.isArray -> rights.map { it.asText("").trim() }
            rights.isTextual -> listOf(rights.asText("").trim())
            else -> emptyList()
        }.filter { it.isNotBlank() }
        if (values.isEmpty()) return true
        return values.any { it.equals("AVOD", true) || it.endsWith("_AVOD", true) }
    }

    // ------------------------------------------------------------ catalogue

    private suspend fun seriesIndex(): List<SectionSeries> {
        val now = System.currentTimeMillis()
        sectionCache?.let { cached ->
            if (now - sectionCacheAt < SECTION_TTL_MS) return cached
        }
        val out = mutableListOf<SectionSeries>()
        var start = 1
        while (start <= 2001) {
            val url = "$SERIES_FEED?form=json&range=$start-${start + 999}&fields=${enc(SERIES_FIELDS)}"
            val body = try {
                net.get(url, headers = feedHeaders, timeout = 30).text
            } catch (_: Exception) {
                break
            }
            val entries = runCatching { json.readTree(body).path("entries").toList() }.getOrDefault(emptyList())
            if (entries.isEmpty()) break
            for (node in entries) {
                val id = guidOf(node)
                val title = node.path("title").asText("").trim()
                if (id.isBlank() || title.isBlank()) continue
                out.add(
                    SectionSeries(
                        id = id,
                        title = title,
                        poster = seriesPoster(node),
                        year = yearOf(node),
                        updated = node.path("updated").asLong(0),
                        section = pageSection(node),
                        relevance = seriesRelevance(node),
                        pageUrl = pageUrlOf(node)
                    )
                )
            }
            if (entries.size < 1000) break
            start += 1000
        }
        if (out.isNotEmpty()) {
            sectionCache = out
            sectionCacheAt = now
        }
        return out.ifEmpty { sectionCache ?: emptyList() }
    }

    private fun seriesRelevance(node: JsonNode): Int {
        val labels = node.path("plprogram\$tags").mapNotNull { tag ->
            if (tag.path("plprogram\$scheme").asText("") == "editorialLabelsBe") {
                tag.path("plprogram\$title").asText("").trim()
            } else {
                null
            }
        }.toSet()
        var score = 0
        if ("In Onda" in labels) score += 4
        if ("Prima Serata" in labels) score += 3
        if ("Top" in labels) score += 2
        if ("Super Top" in labels) score += 1
        if ("Originals" in labels) score += 1
        return score
    }

    private fun seriesPoster(node: JsonNode): String {
        val season = node.path("mediasetprogram\$currentSeason").path("default").asText("").trim()
        if (season.isBlank()) return ""
        return "https://img-prod-api2.mediasetplay.mediaset.it/api/images/mst/v5/ita/$season/image_vertical/264/396"
    }

    private fun pageUrlOf(node: JsonNode): String {
        val raw = node.path("mediasetprogram\$pageUrl").asText("").trim()
        return when {
            raw.isBlank() -> ""
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http") -> raw
            raw.startsWith("/") -> "$MEDIASET_ORIGIN$raw"
            else -> "$MEDIASET_ORIGIN/$raw"
        }
    }

    private fun pageSection(node: JsonNode): String {
        val raw = node.path("mediasetprogram\$pageUrl").asText("").trim()
        if (raw.isBlank()) return ""
        val path = raw.substringAfter("mediasetinfinity.mediaset.it", "")
            .ifBlank { raw.substringAfter("mediasetplay.mediaset.it", "") }
            .ifBlank { raw }
        return path.trimStart('/').substringBefore('/').lowercase()
    }

    private fun withSuffix(title: String, suffix: String): String =
        if (suffix.isBlank() || title.endsWith(suffix)) title else "$title $suffix"

    private fun seriesCard(item: SectionSeries, titleSuffix: String = ""): SearchResponse {
        val native = item.pageUrl.contains("mediasetinfinity.mediaset.it") ||
            item.pageUrl.contains("mediasetplay.mediaset.it")
        val url = if (native) item.pageUrl else seriesUrl(item.id)
        return newTvSeriesSearchResponse(withSuffix(item.title, titleSuffix), url, TvType.TvSeries, fix = false) {
            posterUrl = item.poster.takeIf { it.isNotBlank() }
            year = item.year
        }
    }

    private fun sectionRow(
        spec: SectionSpec,
        index: List<SectionSeries>,
        videos: List<SearchResponse>
    ): HomePageList? {
        val series = index.asSequence()
            .filter { it.section in spec.sections }
            .sortedWith(
                compareByDescending<SectionSeries> { it.relevance }
                    .thenByDescending { it.updated }
            )
            .take(spec.seriesLimit)
            .map { seriesCard(it) }
            .toList()
        val cards = if (spec.videosFirst) videos + series else series + videos
        return if (cards.isEmpty()) null else HomePageList(spec.label, cards)
    }

    private fun videoCard(node: JsonNode): SearchResponse? {
        val title = node.path("title").asText("").trim()
        if (title.isBlank() || isTrailer(node) || !isWantedProgram(node)) return null
        val guid = guidOf(node)
        if (guid.isBlank()) return null
        val url = videoUrlOf(node).ifBlank { videoUrlForGuid(guid) }
        val poster = posterOf(node)
        return newMovieSearchResponse(title, url, TvType.Movie, fix = false) {
            posterUrl = poster.takeIf { it.isNotBlank() }
            this.year = yearOf(node)
        }
    }

    private suspend fun buildSectionVideos(
        spec: SectionSpec,
        sectionById: Map<String, String>
    ): List<SearchResponse> {
        if (spec.videoLimit <= 0) return emptyList()
        val range = (spec.videoLimit * 2).coerceAtMost(100)
        val entries = feedQuery("range=1-$range&${spec.videoQuery}", timeout = 25, fields = FEED_CARD_FIELDS)
        val cards = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val perSeries = mutableMapOf<String, Int>()
        for (node in entries) {
            if (!isWantedProgram(node) || isTrailer(node)) continue
            val seriesId = seriesSuffix(node)
            if (seriesId.isNotBlank()) {
                val section = sectionById[seriesId] ?: continue
                if (section !in spec.sections) continue
            }
            val key = seriesId.ifBlank { "movie:${guidOf(node)}" }
            val used = perSeries[key] ?: 0
            if (used >= spec.videoPerSeries) continue
            val card = videoCard(node) ?: continue
            if (seen.add(guidOf(node))) {
                cards.add(card)
                perSeries[key] = used + 1
            }
            if (cards.size >= spec.videoLimit) break
        }
        return cards
    }

    private fun liveCard(channel: LiveChannel, titleSuffix: String = ""): SearchResponse =
        newLiveSearchResponse(withSuffix(channel.title, titleSuffix), channel.url, TvType.Live, fix = false) {
            posterUrl = channel.logo
        }

    private fun catalogKey(node: JsonNode): String {
        val series = seriesSuffix(node)
        return if (series.isNotBlank()) "s:$series" else "g:${guidOf(node)}"
    }

    private fun catalogCard(
        node: JsonNode,
        requirePlayable: Boolean = true,
        titleSuffix: String = ""
    ): SearchResponse? {
        val title = node.path("title").asText("").trim()
        if (title.isBlank() || isTrailer(node) || !isWantedProgram(node)) return null
        if (requirePlayable && !isPlayable(node)) return null
        val poster = posterOf(node)
        val year = yearOf(node)
        val series = seriesSuffix(node)
        if (series.isNotBlank()) {
            return newTvSeriesSearchResponse(
                withSuffix(brandTitleOf(node), titleSuffix),
                seriesUrl(series),
                TvType.TvSeries,
                fix = false
            ) {
                posterUrl = poster.takeIf { it.isNotBlank() }
                this.year = year
            }
        }
        val videoUrl = videoUrlOf(node).ifBlank { videoUrlForGuid(guidOf(node)) }
        return newMovieSearchResponse(withSuffix(title, titleSuffix), videoUrl, TvType.Movie, fix = false) {
            posterUrl = poster.takeIf { it.isNotBlank() }
            this.year = year
        }
    }

    private suspend fun buildRow(
        spec: RowSpec,
        limit: Int = ROW_LIMIT,
        requirePlayable: Boolean = true
    ): HomePageList? {
        val cards = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        var start = 1
        while (cards.size < limit && start <= 201) {
            val end = start + 99
            val entries = feedQuery("range=$start-$end&${spec.query}", timeout = 25, fields = FEED_CARD_FIELDS)
            if (entries.isEmpty()) break
            for (entry in entries) {
                val card = catalogCard(entry, requirePlayable) ?: continue
                if (seen.add(catalogKey(entry))) cards.add(card)
                if (cards.size >= limit) break
            }
            if (entries.size < 100) break
            start += 100
        }
        if (cards.isEmpty()) return null
        return HomePageList(spec.label, cards)
    }

    /**
     * Catalogue rows (live channels, Mediaset sections, and optional WittyTV).
     * When [enabledKeys] is supplied (e.g. by the PriSynx hub), disabled
     * sections/Cinema/WittyTV are skipped before issuing network requests.
     */
    suspend fun catalogueRows(
        includeWitty: Boolean = MediasetSettings.showWitty,
        enabledKeys: Set<String>? = null
    ): List<HomePageList> = coroutineScope {
        val wantLive = MediasetSettings.showLive && (enabledKeys == null || "dirette_tv" in enabledKeys)
        val wantCinema = enabledKeys == null || "cinema" in enabledKeys
        val wantWitty = includeWitty && (enabledKeys == null || "wittytv" in enabledKeys)
        val activeSpecs = sectionSpecs.filter { enabledKeys == null || rowKey(it.label) in enabledKeys }

        val live = if (wantLive) HomePageList("Dirette TV", liveChannels.map { liveCard(it) }) else null
        val indexJob = async {
            if (activeSpecs.isNotEmpty()) runCatching { seriesIndex() }.getOrDefault(emptyList()) else emptyList()
        }
        val cinemaJob = async {
            if (wantCinema) runCatching { buildRow(RowSpec("Cinema", cinemaQuery), CINEMA_LIMIT, requirePlayable = false) }.getOrNull() else null
        }
        val wittyJob = async {
            if (wantWitty) runCatching { wittyRow() }.getOrNull() else null
        }

        val index = indexJob.await()
        val cinema = cinemaJob.await()
        val witty = wittyJob.await()
        val sectionById = index.associate { it.id to it.section }

        // Fetch individual section videos sequentially to avoid parallel ~1 MB JSON bursts.
        val sectionVideos = if (index.isNotEmpty() && activeSpecs.isNotEmpty()) {
            activeSpecs.associateWith { spec ->
                runCatching { buildSectionVideos(spec, sectionById) }.getOrDefault(emptyList())
            }
        } else {
            emptyMap()
        }

        val fallback = if (index.isEmpty() && activeSpecs.isNotEmpty()) {
            fallbackRows
                .filter { enabledKeys == null || rowKey(it.label) in enabledKeys }
                .map { spec -> async { runCatching { buildRow(spec) }.getOrNull() } }
                .awaitAll()
                .filterNotNull()
        } else {
            emptyList()
        }

        buildList {
            live?.let { add(it) }
            if (activeSpecs.isNotEmpty()) {
                if (index.isNotEmpty()) {
                    for (spec in activeSpecs) {
                        sectionRow(spec, index, sectionVideos[spec].orEmpty())?.let { add(it) }
                        if (spec.label == "Fiction e Serie TV") cinema?.let { add(it) }
                    }
                    if (activeSpecs.none { it.label == "Fiction e Serie TV" }) cinema?.let { add(it) }
                } else {
                    val beforeCinema = fallback.filter { it.name == "Programmi TV" || it.name == "Fiction e Serie TV" }
                    val afterCinema = fallback.filter { it.name != "Programmi TV" && it.name != "Fiction e Serie TV" }
                    beforeCinema.forEach { add(it) }
                    cinema?.let { add(it) }
                    afterCinema.forEach { add(it) }
                }
            } else {
                cinema?.let { add(it) }
            }
            witty?.let { add(it) }
        }
    }

    // ------------------------------------------------------------ WittyTV JSON

    private suspend fun wittyJson(path: String): JsonNode? {
        val url = "$WITTY_API/$path"
        val body = try {
            net.get(url, headers = wittyHeaders, timeout = 25).text
        } catch (_: Exception) {
            return null
        }
        return runCatching { json.readTree(body) }.getOrNull()
    }

    private suspend fun wittySeriesCards(): List<SearchResponse> {
        val now = System.currentTimeMillis()
        wittyCardsCache?.let { cached ->
            if (now - wittyCardsAt < WITTY_TTL_MS) return cached
        }
        val root = wittyJson("hp") ?: return wittyCardsCache.orEmpty()
        val cards = mutableListOf<SearchResponse>()
        for (group in root.path("groups")) {
            if (!group.path("type").asText("").equals("series-collection", true)) continue
            for (item in group.path("items")) {
                val title = item.path("title").asText("").trim()
                val link = item.path("link").asText("").trim()
                if (title.isBlank() || !link.startsWith(WITTY_ORIGIN, true)) continue
                val poster = item.path("posterImage").asText("")
                    .ifBlank { item.path("keyframeImage").asText("") }
                cards.add(
                    newTvSeriesSearchResponse(title, link, TvType.TvSeries, fix = false) {
                        posterUrl = poster.takeIf { it.isNotBlank() }
                    }
                )
            }
        }
        if (cards.isNotEmpty()) {
            wittyCardsCache = cards
            wittyCardsAt = now
        }
        return cards
    }

    private suspend fun wittyRow(): HomePageList? {
        val cards = runCatching { wittySeriesCards() }.getOrDefault(emptyList())
        return if (cards.isEmpty()) null else HomePageList("WittyTV", cards)
    }

    private fun parseWittyItems(root: JsonNode?): List<WittyItem> {
        if (root == null) return emptyList()
        val byGuid = LinkedHashMap<String, WittyItem>()
        for (group in root.path("groups")) {
            if (!group.path("type").asText("").equals("video-collection", true)) continue
            for (item in group.path("items")) {
                val guid = item.path("guid").asText("").trim().uppercase()
                if (guid.isBlank()) continue
                val date = item.path("date").asText("").trim()
                val durationRaw = item.path("duration").asText("").trim()
                val candidate = WittyItem(
                    guid = guid,
                    title = item.path("title").asText("").trim().ifBlank { guid },
                    date = date,
                    published = wittyDateMs(date),
                    duration = wittyDurationLabel(durationRaw),
                    minutes = wittyMinutes(durationRaw),
                    poster = item.path("keyframeImage").asText("").trim(),
                    isFull = durationRaw.contains("PUNTATA", true)
                )
                val prev = byGuid[guid]
                if (prev == null ||
                    (prev.date.isBlank() && candidate.date.isNotBlank()) ||
                    (prev.duration.isBlank() && candidate.duration.isNotBlank()) ||
                    (prev.title == guid && candidate.title != guid)
                ) {
                    byGuid[guid] = candidate
                }
            }
        }
        return byGuid.values.toList()
    }

    private suspend fun loadWittyPage(ref: NativeRef.Witty, url: String): LoadResponse? {
        val resolved = wittyJson("resolve?url=${enc(ref.url)}")
        val post = resolved?.path("post")
        val postId = post?.path("id")?.asInt(0) ?: 0
        val content = if (postId > 0) wittyJson("content?postid=$postId") else null
        val items = parseWittyItems(content)
        if (items.isEmpty()) return null
        val title = post?.path("title")?.asText("")?.trim().orEmpty()
            .ifBlank { content?.path("data")?.path("title")?.asText("")?.trim().orEmpty() }
            .ifBlank { "WittyTV" }
        val poster = items.firstOrNull { it.poster.isNotBlank() }?.poster.orEmpty()
        val fulls = items.filter { it.isFull }
        val clipOrder = compareByDescending<WittyItem> { it.published > 0L }.thenByDescending { it.published }
        val clipsAll = items.filterNot { it.isFull }.sortedWith(clipOrder)
        val clipLimit = MediasetSettings.effectiveClipLimit()
        val clips = if (clipLimit == Int.MAX_VALUE) clipsAll else clipsAll.take(clipLimit)
        val split = fulls.isNotEmpty() && clips.isNotEmpty() && MediasetSettings.showClips
        val episodes = mutableListOf<Episode>()
        val seasons = mutableListOf<SeasonData>()

        fun emit(list: List<WittyItem>, season: Int) {
            list.sortedWith(clipOrder).forEachIndexed { index, item ->
                episodes.add(
                    newEpisode("mediaset:vod:${item.guid}|$WITTY_ORIGIN", {
                        this.name = wittyEpisodeLabel(item)
                        this.season = season
                        this.episode = index + 1
                        this.date = item.published.takeIf { it > 0L }
                        this.posterUrl = item.poster.takeIf { it.isNotBlank() }
                        this.runTime = item.minutes
                    }, fix = false)
                )
            }
        }

        if (split) {
            seasons.add(SeasonData(1, "Puntate Intere"))
            seasons.add(SeasonData(2, "Clip e Servizi"))
            emit(fulls, 1)
            emit(clips, 2)
        } else {
            val filtered = if (!MediasetSettings.showClips && fulls.isNotEmpty()) fulls else items
            seasons.add(SeasonData(1, "WittyTV"))
            emit(filtered, 1)
        }
        if (episodes.isEmpty()) return null
        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            posterUrl = poster.takeIf { it.isNotBlank() }
            backgroundPosterUrl = poster.takeIf { it.isNotBlank() }
            plot = "WittyTV"
            this.seasonNames = seasons
        }
    }

    private fun wittyDateMs(value: String): Long {
        val clean = value.trim().replace('\u00a0', ' ').replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return 0L
        val match = Regex("(\\d{1,2})\\s+([A-Za-z\\u00C0-\\u024F]+)\\s+(\\d{4})").find(clean) ?: return 0L
        val day = match.groupValues[1].toIntOrNull() ?: return 0L
        val month = WITTY_MONTHS[match.groupValues[2].lowercase()] ?: return 0L
        val year = match.groupValues[3].toIntOrNull() ?: return 0L
        return runCatching {
            Calendar.getInstance(TimeZone.getTimeZone("Europe/Rome")).apply {
                clear()
                set(year, month - 1, day, 12, 0, 0)
            }.timeInMillis
        }.getOrDefault(0L)
    }

    private fun wittyDurationLabel(raw: String): String {
        if (raw.isBlank()) return ""
        if (raw.contains("PUNTATA", true)) return "Puntata"
        val minutes = Regex("(\\d+)\\s*MIN", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)
        return when {
            raw.contains("<") -> "<1m"
            minutes != null -> "${minutes}m"
            else -> raw
        }
    }

    private fun wittyMinutes(raw: String): Int? {
        if (raw.contains("PUNTATA", true)) return null
        return Regex("(\\d+)\\s*MIN", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun wittyEpisodeLabel(item: WittyItem): String =
        listOf(item.date, item.duration, item.title.replace(Regex("\\s+"), " ").trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")

    // ------------------------------------------------------------ mainPage & search

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val nativeRows = if (page <= 1) {
            runCatching {
                catalogueRows().map { HomePageList("Mediaset · ${it.name}", it.list, it.isHorizontalImages) }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val tmdbRows = super.getMainPage(page, request)
        val combined = if (page <= 1) nativeRows + tmdbRows.items else tmdbRows.items
        return newHomePageResponse(combined, tmdbRows.hasNext)
    }

    private suspend fun nativeSearch(query: String, titleSuffix: String = "[MS]"): List<SearchResponse> = coroutineScope {
        val q = normalizeTitle(query)
        if (q.isBlank()) return@coroutineScope emptyList()
        val tokens = q.split(' ').filter { it.isNotBlank() }

        val liveMatches = if (MediasetSettings.showLive) {
            liveChannels.filter { ch ->
                val norm = normalizeTitle(ch.title)
                tokens.all { norm.contains(it) }
            }.map { liveCard(it, titleSuffix) }
        } else {
            emptyList()
        }

        val entriesJob = async { feedQuery("range=1-100&q=${enc(query)}", timeout = 20, fields = FEED_CARD_FIELDS) }
        val indexJob = async { runCatching { seriesIndex() }.getOrDefault(emptyList()) }
        val wittyJob = async {
            if (MediasetSettings.showWitty) runCatching { wittySeriesCards() }.getOrDefault(emptyList()) else emptyList()
        }

        val cards = mutableListOf<SearchResponse>()
        cards.addAll(liveMatches)
        val seenKeys = mutableSetOf<String>()
        for (entry in entriesJob.await()) {
            val card = catalogCard(entry, requirePlayable = false, titleSuffix = titleSuffix) ?: continue
            if (seenKeys.add(catalogKey(entry))) cards.add(card)
        }

        val seenNames = cards.map {
            normalizeTitle(it.name.removeSuffix("[MS]").trim())
        }.toMutableSet()

        val indexCards = indexJob.await().asSequence()
            .filter { matchesQuery(it.title, q) }
            .sortedByDescending { it.updated }
            .take(20)
            .map { seriesCard(it, titleSuffix) }
            .filter { seenNames.add(normalizeTitle(it.name.removeSuffix("[MS]").trim())) }
            .toList()
        cards.addAll(indexCards)

        val wittyMatches = wittyJob.await().asSequence()
            .filter { matchesQuery(it.name, q) }
            .filter { seenNames.add(normalizeTitle(it.name)) }
            .take(20)
            .map { card ->
                newTvSeriesSearchResponse(withSuffix(card.name, titleSuffix), card.url, TvType.TvSeries, fix = false) {
                    posterUrl = card.posterUrl
                }
            }
            .toList()
        cards.addAll(wittyMatches)

        cards
    }

    private fun matchesQuery(title: String, wanted: String): Boolean {
        val norm = normalizeTitle(title)
        if (norm.isBlank()) return false
        if (norm == wanted || norm.contains(wanted)) return true
        val tokens = wanted.split(' ').filter { it.isNotBlank() }
        return tokens.isNotEmpty() && tokens.all { norm.contains(it) }
    }

    /** Native Mediaset + WittyTV search used by PriSynx hub (`[MS]` tagged). */
    suspend fun searchNative(query: String): List<SearchResponse> = nativeSearch(query, "[MS]")

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        if (query.isBlank()) return@coroutineScope emptyList()
        val nativeJob = async { runCatching { nativeSearch(query, "[MS]") }.getOrDefault(emptyList()) }
        val tmdbJob = async { runCatching { super.search(query) }.getOrDefault(emptyList()) }
        nativeJob.await() + tmdbJob.await()
    }

    // ------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse {
        val liveMatch = if (url.startsWith("mediaset:live:", true)) {
            url.removePrefix("mediaset:live:").trim().uppercase()
        } else null
        if (liveMatch != null) {
            val ch = channelOf(liveMatch)
            return newLiveStreamLoadResponse(ch?.title ?: "Diretta $liveMatch", url, url) {
                posterUrl = ch?.logo
            }
        }
        return when (val ref = parseNative(url)) {
            is NativeRef.Live -> loadLive(ref, url)
            is NativeRef.Series -> loadSeries(ref, url) ?: throw ErrorLoadingException("Serie non disponibile")
            is NativeRef.Video -> loadVideo(ref, url) ?: throw ErrorLoadingException("Video non disponibile")
            is NativeRef.Witty -> loadWittyPage(ref, url) ?: throw ErrorLoadingException("WittyTV non disponibile")
            null -> {
                if (ownsUrl(url)) {
                    loadVideoByPage(url) ?: throw ErrorLoadingException("Contenuto Mediaset non disponibile")
                } else {
                    super.load(url)
                }
            }
        }
    }

    private suspend fun loadLive(ref: NativeRef.Live, url: String): LoadResponse {
        val channel = channelOf(ref.code) ?: throw ErrorLoadingException("Canale non disponibile")
        val response = fetchNowNext(ref.code)
        val program = response?.path("response")?.path("currentListing")?.path("program")
        val nowTitle = program?.path("mediasetprogram\$brandTitle")?.asText("")?.trim()?.takeIf { it.isNotBlank() }
            ?: program?.path("title")?.asText("")?.trim()?.takeIf { it.isNotBlank() }
        val plot = program?.path("description")?.asText("")?.trim().orEmpty()
        return newLiveStreamLoadResponse(
            name = if (nowTitle.isNullOrBlank()) channel.title else "${channel.title} · $nowTitle",
            url = url,
            dataUrl = "mediaset:live:${channel.code}"
        ) {
            posterUrl = channel.logo
            this.plot = plot.takeIf { it.isNotBlank() }
        }
    }

    private suspend fun loadVideo(ref: NativeRef.Video, url: String): LoadResponse? {
        val node = fetchEntry(ref.guid) ?: return loadVideoByPage(url)
        return movieResponse(node, url)
    }

    private suspend fun loadVideoByPage(url: String): LoadResponse? {
        val html = try {
            net.get(url, headers = webHeaders(originFor(url)), timeout = 25).text
        } catch (_: Exception) {
            return null
        }
        val guid = extractGuid(html) ?: return null
        val node = fetchEntry(guid) ?: return newMovieLoadResponse(
            titleFromSlug(url), url, TvType.Movie, dataUrl = "mediaset:vod:$guid|${originFor(url)}"
        )
        return movieResponse(node, videoUrlForGuid(guid))
    }

    private suspend fun movieResponse(node: JsonNode, url: String): LoadResponse {
        val guid = guidOf(node).uppercase()
        val title = text(node, "title", "mediasetprogram\$brandTitle").ifBlank { "Mediaset Infinity" }
        val dataUrl = if (guid.isNotBlank()) "mediaset:vod:$guid|$MEDIASET_ORIGIN" else url
        return newMovieLoadResponse(title, url, TvType.Movie, dataUrl = dataUrl) {
            posterUrl = posterOf(node).takeIf { it.isNotBlank() }
            backgroundPosterUrl = backgroundOf(node).takeIf { it.isNotBlank() }
            plot = descriptionOf(node).takeIf { it.isNotBlank() }
            year = yearOf(node)
            duration = durationOf(node)
            tags = tagsOf(node).takeIf { it.isNotEmpty() }
        }
    }

    private suspend fun fetchSeriesMeta(seriesId: String): SeriesMeta? {
        val fields = listOf(
            "guid", "title", "description", "plprogram\$year",
            "plprogram\$tags", "mediasetprogram\$pageUrl", "plprogram\$thumbnails"
        ).joinToString(",")
        val url = "$SERIES_FEED?form=json&range=1-1&byGuid=${enc(seriesId)}&fields=${enc(fields)}"
        val body = try {
            net.get(url, headers = feedHeaders, timeout = 25).text
        } catch (_: Exception) {
            return null
        }
        val node = runCatching { json.readTree(body).path("entries").firstOrNull() }.getOrNull() ?: return null
        return SeriesMeta(
            title = node.path("title").asText("").trim(),
            plot = descriptionOf(node),
            poster = posterOf(node),
            background = backgroundOf(node),
            year = yearOf(node),
            tags = tagsOf(node),
            pageUrl = pageUrlOf(node)
        )
    }

    private fun isScriptedSeries(url: String): Boolean {
        val path = url.lowercase()
        return path.contains("/fiction/") || path.contains("/serie-tv/") ||
            path.contains("/microdrama/") || path.contains("/kids/")
    }

    private fun parseFeedEpisode(node: JsonNode, order: Int, fallbackSeason: Int = 1): FeedEpisode? {
        val guid = guidOf(node).uppercase()
        if (guid.isBlank()) return null
        val type = node.path("mediasetprogram\$editorialType").asText("").trim()
        val isFull = type.equals("Full Episode", true)
        val isPromo = type.contains("promo", true) || type.contains("trailer", true)
        if (isPromo) return null
        val isClip = !isFull && (
            type.contains("clip", true) ||
                type.contains("anticipazion", true) ||
                type.contains("extra", true) ||
                CLIP_GUID_SUFFIX.containsMatchIn(guid)
            )
        val rawSeason = node.path("plprogram\$tvSeasonNumber").asInt(0)
        val season = if (rawSeason > 0) rawSeason else fallbackSeason
        val rawNumber = node.path("plprogram\$tvSeasonEpisodeNumber").asInt(0)
        val published = node.path("mediasetprogram\$publishInfo_lastPublished").asLong(0)
        return FeedEpisode(
            guid = guid,
            title = node.path("title").asText("").trim().ifBlank { guid },
            season = season,
            seasonTitle = node.path("mediasetprogram\$tvLinearSeasonTitle").asText("").trim(),
            number = if (rawNumber > 0) rawNumber else Int.MAX_VALUE,
            published = published,
            duration = node.path("mediasetprogram\$duration").asInt(0),
            description = descriptionOf(node).takeIf { it.isNotBlank() },
            isClip = isClip,
            subBrandTitle = node.path("mediasetprogram\$subBrandTitle").asText("").trim(),
            subBrandDescription = node.path("mediasetprogram\$subBrandDescription").asText("").trim(),
            subBrandId = node.path("mediasetprogram\$subBrandId").asText("").trim(),
            order = order
        )
    }

    private suspend fun feedPage(query: String, timeout: Long = 25): Pair<Int, List<JsonNode>> {
        val url = "$PROGRAMS_FEED?form=json&$query&fields=${enc(EPISODE_FIELDS)}"
        val body = try {
            net.get(url, headers = feedHeaders, timeout = timeout).text
        } catch (_: Exception) {
            return 0 to emptyList()
        }
        return runCatching {
            val root = json.readTree(body)
            root.path("totalResults").asInt(0) to root.path("entries").toList()
        }.getOrDefault(0 to emptyList())
    }

    private suspend fun fetchEditorial(
        seriesId: String,
        editorial: String,
        sort: String,
        cap: Int,
        seen: MutableSet<String>
    ): List<FeedEpisode> {
        val sid = "http://data.entertainment.tv.theplatform.eu/entertainment/data/Program/guid/$ACCOUNT_ID/$seriesId"
        val base = "bySeriesId=${enc(sid)}&byCustomValue=${enc("{editorialType}{$editorial}")}&sort=${enc(sort)}"
        val out = mutableListOf<FeedEpisode>()
        var start = 1
        var order = 0
        while (start <= cap) {
            val end = (start + FEED_PAGE_SIZE - 1).coerceAtMost(cap)
            val (_, batch) = feedPage("range=$start-$end&$base")
            if (batch.isEmpty()) break
            for (node in batch) {
                val item = parseFeedEpisode(node, order++) ?: continue
                if (seen.add(item.guid)) out.add(item)
            }
            if (batch.size < end - start + 1) break
            start += FEED_PAGE_SIZE
        }
        return out
    }

    private suspend fun fetchUnfiltered(seriesId: String, seen: MutableSet<String>): List<FeedEpisode> {
        val sid = "http://data.entertainment.tv.theplatform.eu/entertainment/data/Program/guid/$ACCOUNT_ID/$seriesId"
        val (_, batch) = feedPage(
            "range=1-$UNFILTERED_LIMIT&bySeriesId=${enc(sid)}&sort=${enc("updated|desc")}",
            timeout = 30
        )
        val out = mutableListOf<FeedEpisode>()
        batch.forEachIndexed { index, node ->
            val item = parseFeedEpisode(node, index) ?: return@forEachIndexed
            if (seen.add(item.guid)) out.add(item)
        }
        return out
    }

    private suspend fun fetchSeriesEpisodes(seriesId: String, newestFirst: Boolean): SeriesFeed? {
        val seen = mutableSetOf<String>()
        val fullSort = if (newestFirst) {
            ":publishInfo_lastPublished|desc,tvSeasonEpisodeNumber|desc"
        } else {
            ":publishInfo_lastPublished|asc,tvSeasonEpisodeNumber|asc"
        }
        var full = fetchEditorial(seriesId, "Full Episode", fullSort, FULL_EPISODE_LIMIT, seen)
        val clipLimit = MediasetSettings.effectiveClipLimit()
        val clipCap = if (clipLimit == Int.MAX_VALUE) CLIP_LIMIT else clipLimit.coerceAtMost(CLIP_LIMIT)
        var clips = if (MediasetSettings.showClips) {
            fetchEditorial(seriesId, "Clip", ":publishInfo_lastPublished|desc", clipCap, seen)
        } else {
            emptyList()
        }

        if (full.isEmpty() && clips.isEmpty()) {
            val all = fetchUnfiltered(seriesId, seen)
            val fullFromAll = all.filter { !it.isClip }.toMutableList()
            val clipsFromAll = if (MediasetSettings.showClips) {
                all.filter { it.isClip }.let { if (clipLimit == Int.MAX_VALUE) it else it.take(clipLimit) }
            } else {
                emptyList()
            }
            if (fullFromAll.isEmpty() && clipsFromAll.isNotEmpty()) {
                fullFromAll.addAll(clipsFromAll.map { it.copy(isClip = false) })
                clips = emptyList()
            } else {
                clips = clipsFromAll
            }
            full = fullFromAll
        }
        return buildSeriesFeed(full, clips, newestFirst)
    }

    private fun isSpecialEpisode(item: FeedEpisode): Boolean {
        val sub = item.subBrandTitle.lowercase()
        val desc = item.subBrandDescription.lowercase()
        return sub == "full_speciale" || sub.contains("speciale") || desc.contains("speciale")
    }

    private fun isLisEpisode(item: FeedEpisode): Boolean {
        val sub = item.subBrandTitle.lowercase()
        val desc = item.subBrandDescription.lowercase()
        return sub == "full_lis" || sub.contains("_lis") ||
            desc.split(Regex("[^a-z0-9]+")).any { it == "lis" }
    }

    private fun clipSeasonOf(item: FeedEpisode): String {
        val sub = item.subBrandTitle.lowercase()
        val desc = item.subBrandDescription.lowercase()
        return when {
            sub.contains("serviz") || desc.contains("serviz") -> "Servizi"
            sub.contains("intervist") || desc.contains("intervist") -> "Interviste"
            sub.contains("clip") || desc.contains("clip") -> "Clip"
            sub.contains("rubric") || sub.contains("gusto") || sub.contains("storia") ||
                desc.contains("rubric") || desc.contains("gusto") -> "Rubriche"
            else -> "Clip e Servizi"
        }
    }

    private fun buildSeriesFeed(
        full: List<FeedEpisode>,
        clips: List<FeedEpisode>,
        newestFirst: Boolean
    ): SeriesFeed? {
        if (full.isEmpty() && clips.isEmpty()) return null
        val asc = compareBy<FeedEpisode> { if (it.published > 0L) 0 else 1 }
            .thenBy { it.published }
            .thenBy { it.number }
            .thenBy { it.order }
        val desc = compareBy<FeedEpisode> { if (it.published > 0L) 0 else 1 }
            .thenByDescending { it.published }
            .thenByDescending { if (it.number == Int.MAX_VALUE) 0 else it.number }
            .thenBy { it.order }

        val regularFull = full.filterNot { isSpecialEpisode(it) || isLisEpisode(it) }
        val specials = full.filter { isSpecialEpisode(it) }
        val lis = full.filter { !isSpecialEpisode(it) && isLisEpisode(it) }
        val grouped = regularFull.groupBy { it.season }.toSortedMap()
        val seasonNumbers = if (newestFirst) grouped.keys.reversed() else grouped.keys.toList()
        var nextSeason = (grouped.keys.maxOrNull() ?: 0) + 1

        val episodes = mutableListOf<Episode>()
        val seasons = mutableListOf<SeasonData>()

        fun emitExtra(label: String, items: List<FeedEpisode>) {
            if (items.isEmpty()) return
            val season = nextSeason++
            seasons.add(SeasonData(season, label))
            items.sortedWith(desc).forEachIndexed { index, item ->
                episodes.add(
                    newEpisode("mediaset:vod:${item.guid}|$MEDIASET_ORIGIN", {
                        this.name = episodeLabel(item)
                        this.season = season
                        this.episode = index + 1
                        this.date = item.published.takeIf { it > 0L }
                        this.description = item.description
                    }, fix = false)
                )
            }
        }

        for (seasonNumber in seasonNumbers) {
            val items = grouped[seasonNumber].orEmpty()
            val chrono = items.sortedWith(asc)
            val years = chrono.mapNotNull { yearInRome(it.published).takeIf { y -> y > 0 } }
            val yearLabel = when {
                years.isEmpty() -> ""
                years.first() == years.last() -> "${years.first()}"
                else -> "${years.first()}/${years.last()}"
            }
            val rawName = chrono.firstOrNull { it.seasonTitle.isNotBlank() }?.seasonTitle.orEmpty()
            val extra = when {
                rawName.contains("aut", true) -> "Autunno"
                rawName.contains("estate", true) -> "Estate"
                else -> ""
            }
            val label = buildString {
                append("Stagione ").append(seasonNumber)
                val info = listOf(extra, yearLabel).filter { it.isNotBlank() }.joinToString(" ")
                if (info.isNotBlank()) append(" (").append(info).append(')')
            }
            seasons.add(SeasonData(seasonNumber, label))
            val sorted = if (newestFirst) items.sortedWith(desc) else chrono
            sorted.forEachIndexed { index, item ->
                episodes.add(
                    newEpisode("mediaset:vod:${item.guid}|$MEDIASET_ORIGIN", {
                        this.name = episodeLabel(item)
                        this.season = seasonNumber
                        this.episode = index + 1
                        this.date = item.published.takeIf { it > 0L }
                        this.description = item.description
                    }, fix = false)
                )
            }
        }

        emitExtra("Speciali", specials)
        emitExtra("LIS", lis)

        val clipGroups = clips.groupBy { clipSeasonOf(it) }
        for (label in listOf("Servizi", "Interviste", "Clip", "Rubriche", "Clip e Servizi")) {
            emitExtra(label, clipGroups[label].orEmpty())
        }
        return SeriesFeed(episodes, seasons)
    }

    private fun episodeLabel(item: FeedEpisode): String {
        val date = formatEpochDate(item.published)
        val duration = formatDurationShort(item.duration)
        val title = item.title.replace(Regex("\\s+"), " ").trim()
        return listOf(date, duration, title).filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun formatDurationShort(seconds: Int): String {
        if (seconds <= 0) return ""
        val mins = ((seconds + 30) / 60).coerceAtLeast(1)
        return if (mins >= 60) "${mins / 60}h${(mins % 60).toString().padStart(2, '0')}m" else "${mins}m"
    }

    private fun formatEpochDate(ms: Long): String {
        if (ms <= 0L) return ""
        return runCatching {
            SimpleDateFormat("dd/MM/yy", Locale.ITALY).apply {
                timeZone = TimeZone.getTimeZone("Europe/Rome")
            }.format(java.util.Date(ms))
        }.getOrDefault("")
    }

    private fun yearInRome(ms: Long): Int {
        if (ms <= 0L) return 0
        return runCatching {
            SimpleDateFormat("yyyy", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("Europe/Rome")
            }.format(java.util.Date(ms)).toIntOrNull() ?: 0
        }.getOrDefault(0)
    }

    private suspend fun loadSeries(ref: NativeRef.Series, url: String): LoadResponse? {
        val meta = runCatching { fetchSeriesMeta(ref.seriesId) }.getOrNull()
        val pageUrl = meta?.pageUrl?.takeIf { it.isNotBlank() } ?: url
        val newestFirst = !isScriptedSeries(pageUrl)
        val feed = runCatching { fetchSeriesEpisodes(ref.seriesId, newestFirst) }.getOrNull()
        if (feed != null && feed.episodes.isNotEmpty()) {
            return newTvSeriesLoadResponse(
                meta?.title?.ifBlank { "Mediaset Infinity" } ?: "Mediaset Infinity",
                url,
                TvType.TvSeries,
                feed.episodes
            ) {
                posterUrl = meta?.poster?.takeIf { it.isNotBlank() }
                backgroundPosterUrl = meta?.background?.takeIf { it.isNotBlank() }
                this.plot = meta?.plot?.takeIf { it.isNotBlank() }
                this.year = meta?.year
                this.tags = meta?.tags?.takeIf { it.isNotEmpty() }
                this.seasonNames = feed.seasons
            }
        }
        val node = fetchSeries(ref.seriesId).firstOrNull() ?: return null
        return movieResponse(node, videoUrlOf(node).ifBlank { url })
    }

    // ------------------------------------------------------------ TMDB resolve

    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val titles = listOf(meta.title, meta.originalTitle).filter { it.isNotBlank() }.distinct()
        for (title in titles) {
            val entries = feedQuery("range=1-20&q=${enc(title)}", timeout = 25, fields = FEED_CARD_FIELDS)
            if (entries.isEmpty()) continue
            if (ref.isTv) {
                val series = bestSeries(entries, title)
                if (series != null) {
                    val episodes = fetchSeries(series.substringAfterLast('/'))
                    val numbered = episodes.any { it.path("plprogram\$tvSeasonEpisodeNumber").asInt(0) > 0 }
                    val target = episodes.firstOrNull { ep ->
                        ep.path("plprogram\$tvSeasonNumber").asInt(-1) == ref.season &&
                            ep.path("plprogram\$tvSeasonEpisodeNumber").asInt(-1) == ref.episode
                    } ?: episodes.firstOrNull().takeIf { !numbered }
                    val guid = target?.let { guidOf(it) }.orEmpty().uppercase()
                    if (guid.isNotBlank()) {
                        return resolveGuid(
                            guid, MEDIASET_ORIGIN, isLive = false,
                            label = "Mediaset", pageUrl = "",
                            subtitleCallback = subtitleCallback, callback = callback
                        )
                    }
                }
            } else {
                val movie = bestMovie(entries, title)
                val guid = movie?.let { guidOf(it) }.orEmpty().uppercase()
                if (guid.isNotBlank()) {
                    return resolveGuid(
                        guid, MEDIASET_ORIGIN, isLive = false,
                        label = "Mediaset", pageUrl = "",
                        subtitleCallback = subtitleCallback, callback = callback
                    )
                }
            }
        }
        return false
    }

    private fun bestSeries(entries: List<JsonNode>, title: String): String? {
        val wanted = normalizeTitle(title)
        val candidates = entries.filter {
            seriesSuffix(it).isNotBlank() && isWantedProgram(it) && isPlayable(it) && !isTrailer(it)
        }
        if (candidates.isEmpty()) return null
        val exact = candidates.firstOrNull { node ->
            val brand = normalizeTitle(brandTitleOf(node))
            brand.isNotBlank() && (brand == wanted || brand.contains(wanted) || wanted.contains(brand))
        } ?: return null
        return seriesSuffix(exact).ifBlank { null }
    }

    private fun bestMovie(entries: List<JsonNode>, title: String): JsonNode? {
        val wanted = normalizeTitle(title)
        val candidates = entries.filter {
            seriesSuffix(it).isBlank() && isWantedProgram(it) && isPlayable(it) && !isTrailer(it)
        }
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { node ->
            val value = normalizeTitle(node.path("title").asText("").ifBlank { brandTitleOf(node) })
            value.isNotBlank() && (value == wanted || value.contains(wanted) || wanted.contains(value))
        }
    }

    // ------------------------------------------------------------ playback

    private suspend fun loginAnonymous(origin: String, webClient: Boolean = false): AuthSession {
        val clientId = UUID.randomUUID().toString()
        val payload = if (webClient) {
            mapOf("client_id" to clientId, "appName" to "web//mediasetplay-web/1.3.0")
        } else {
            mapOf("client_id" to clientId, "appName" to "embed//mediasetplay-embed")
        }
        val reqHdrs = buildMap {
            put("User-Agent", UA_PC)
            put("Accept", "application/json")
            put("Content-Type", "application/json")
            if (webClient) {
                put("Origin", origin)
                put("Referer", "$origin/")
            }
        }
        val respText = net.post(
            LOGIN_URL,
            headers = reqHdrs,
            requestBody = json.writeValueAsString(payload).toRequestBody("application/json".toMediaTypeOrNull()),
            timeout = 20
        ).text
        val node = json.readTree(respText).path("response")
        val bearer = node.path("beToken").asText("")
        if (bearer.isBlank()) throw ErrorLoadingException("Mediaset: login anonimo senza beToken")

        val extraHeaders = if (webClient) {
            mapOf(
                "Authorization" to "Bearer $bearer",
                "X-M-Device-Id" to clientId,
                "X-M-Platform" to "WEB",
                "X-M-Property" to "MPLAY",
                "X-M-Sid" to node.path("sid").asText("").ifBlank { clientId },
                "X-M-App-Version" to "1.1.1",
                "Origin" to origin,
                "Referer" to "$origin/"
            )
        } else {
            mapOf("Authorization" to "Bearer $bearer")
        }
        return AuthSession(bearer, extraHeaders)
    }

    private suspend fun playbackCheck(contentOrChannel: String, isLive: Boolean, origin: String): Pair<AuthSession, JsonNode> {
        val bodyMap = if (isLive) {
            mapOf("channelCode" to contentOrChannel, "streamType" to "LIVE")
        } else {
            mapOf("contentId" to contentOrChannel, "streamType" to "VOD")
        }
        val bodyJson = json.writeValueAsString(bodyMap)

        val accountToken = runCatching { MediasetAuth.refreshIfNeeded() }.getOrDefault("")
        if (accountToken.isNotBlank()) {
            val acctHdrs = mapOf("Authorization" to "Bearer $accountToken")
            val acctPb = runCatching {
                json.readTree(
                    net.post(
                        PLAYBACK_URL,
                        headers = acctHdrs + mapOf(
                            "User-Agent" to UA_PC,
                            "Content-Type" to "application/json",
                            "Origin" to origin,
                            "Referer" to "$origin/"
                        ),
                        requestBody = bodyJson.toRequestBody("application/json".toMediaTypeOrNull()),
                        timeout = 20
                    ).text
                )
            }.getOrNull()
            val acctSel = acctPb?.path("response")?.path("mediaSelector")
            if (acctPb != null && (!acctPb.has("error") || acctPb.path("error").isNull) &&
                (acctSel?.path("publicUrl")?.asText("")?.isNotBlank() == true ||
                    acctSel?.path("url")?.asText("")?.isNotBlank() == true)
            ) {
                return AuthSession(accountToken, acctHdrs) to acctSel
            }
        }

        var session = loginAnonymous(origin, webClient = isLive)
        var pb = json.readTree(
            net.post(
                PLAYBACK_URL,
                headers = session.headers + mapOf("User-Agent" to UA_PC, "Content-Type" to "application/json"),
                requestBody = bodyJson.toRequestBody("application/json".toMediaTypeOrNull()),
                timeout = 20
            ).text
        )
        val errCode = pb.path("error").path("code").asText("").uppercase()
        if (errCode == "PL053" && !isLive) {
            session = loginAnonymous(origin, webClient = true)
            pb = json.readTree(
                net.post(
                    PLAYBACK_URL,
                    headers = session.headers + mapOf("User-Agent" to UA_PC, "Content-Type" to "application/json"),
                    requestBody = bodyJson.toRequestBody("application/json".toMediaTypeOrNull()),
                    timeout = 20
                ).text
            )
        }
        if (pb.has("error") && !pb.path("error").isNull) {
            val msg = pb.path("error").path("message").asText("contenuto non disponibile")
            throw ErrorLoadingException("Mediaset ($errCode): $msg")
        }
        return session to pb.path("response").path("mediaSelector")
    }

    internal fun extractGuid(text: String): String? {
        for (pat in GUID_PAGE_PATTERNS) {
            val m = pat.find(text)
            if (m != null) return m.groupValues[1].uppercase()
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val raw = data.trim()
        val msIdx = raw.indexOf("mediaset:")
        val cleanData = if (msIdx >= 0) raw.substring(msIdx) else raw
        if (cleanData.startsWith("mediaset:live:", true)) {
            val code = cleanData.removePrefix("mediaset:live:").trim().uppercase()
            if (resolveLiveClear(code, subtitleCallback, callback)) return true
            return resolveGuid(code, MEDIASET_ORIGIN, isLive = true, label = code, pageUrl = "", subtitleCallback = subtitleCallback, callback = callback)
        }
        if (cleanData.startsWith("mediaset:vod:", true)) {
            val payload = cleanData.removePrefix("mediaset:vod:")
            val guid = payload.substringBefore('|').trim().uppercase()
            val origin = payload.substringAfter('|', MEDIASET_ORIGIN).ifBlank { MEDIASET_ORIGIN }
            return resolveGuid(guid, origin, isLive = false, label = "Mediaset", pageUrl = "", subtitleCallback = subtitleCallback, callback = callback)
        }
        when (val ref = parseNative(cleanData)) {
            is NativeRef.Live -> {
                if (resolveLiveClear(ref.code, subtitleCallback, callback)) return true
                return resolveGuid(ref.code, MEDIASET_ORIGIN, isLive = true, label = ref.code, pageUrl = cleanData, subtitleCallback = subtitleCallback, callback = callback)
            }
            is NativeRef.Video -> {
                return resolveGuid(ref.guid, originFor(cleanData), isLive = false, label = "Mediaset", pageUrl = cleanData, subtitleCallback = subtitleCallback, callback = callback)
            }
            is NativeRef.Series, is NativeRef.Witty -> return false
            null -> Unit
        }
        val bareGuid = Regex("^[A-Za-z][0-9A-Za-z]{7,}$").find(cleanData)?.value?.uppercase()
        if (bareGuid != null) {
            return resolveGuid(bareGuid, MEDIASET_ORIGIN, isLive = false, label = "Mediaset", pageUrl = "", subtitleCallback = subtitleCallback, callback = callback)
        }
        if (ownsUrl(cleanData)) {
            val origin = originFor(cleanData)
            val htmlText = runCatching { net.get(cleanData, headers = webHeaders(origin), timeout = 25).text }.getOrNull() ?: return false
            val guid = extractGuid(htmlText) ?: return false
            return resolveGuid(guid, origin, isLive = false, label = "Mediaset", pageUrl = cleanData, subtitleCallback = subtitleCallback, callback = callback)
        }
        return super.loadLinks(data, isCasting, subtitleCallback, callback)
    }

    private suspend fun resolveGuid(
        idOrCode: String,
        origin: String,
        isLive: Boolean,
        label: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (session, selector) = playbackCheck(idOrCode, isLive, origin)
        val selectorUrl = selector.path("publicUrl").asText("").trim()
            .ifBlank { selector.path("trackingMediaRequest").asText("").trim().substringBefore('?') }
            .ifBlank { selector.path("url").asText("").trim() }
        if (selectorUrl.isBlank()) return false

        val defaultFormats = selector.path("formats").asText("MPEG-DASH").ifBlank { "MPEG-DASH" }
        val defaultAssetTypes = selector.path("assetTypes").asText(DEFAULT_ASSET_TYPES).ifBlank { DEFAULT_ASSET_TYPES }
        val publicUrl = selector.path("publicUrl").asText("").takeIf { it.isNotBlank() }

        val mediaHdrs = webHeaders(origin)
        var emitted = 0

        // 1. Clear HLS (clips/services without DRM; skip FairPlay SAMPLE-AES)
        val hlsRef = fetchSmilSrc(
            selectorUrl = selectorUrl,
            bearer = session.bearer,
            formats = "M3U",
            assetTypes = CLEAR_HLS_ASSET_TYPES,
            publicUrl = publicUrl,
            headers = mediaHdrs
        )
        val hlsUrl = hlsRef?.first
        if (!hlsUrl.isNullOrBlank() && !hlsUrl.contains("sampleaes", true) && !hlsUrl.contains("fairplay", true)) {
            val master = runCatching { net.get(hlsUrl, headers = mediaHdrs, timeout = 15).text }.getOrNull().orEmpty()
            val firstVariant = master.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            val sampleText = if (firstVariant != null && !master.contains("#EXT-X-KEY")) {
                runCatching { net.get(absUrl(firstVariant, hlsUrl), headers = mediaHdrs, timeout = 15).text }.getOrNull().orEmpty()
            } else master
            if (master.contains("#EXTM3U") && !sampleText.contains("#EXT-X-KEY") && !sampleText.contains("SAMPLE-AES", true)) {
                addSubtitles(hlsRef.smil, subtitleCallback)
                val q = qualityFromHeight(bestHeight(master)).takeIf { it > 0 } ?: streamUrlQualityHint(hlsUrl)
                callback(
                    newExtractorLink(name, "$label · HLS", hlsUrl, ExtractorLinkType.M3U8) {
                        this.headers = mediaHdrs
                        this.referer = "$origin/"
                        this.quality = q
                    }
                )
                emitted++
            }
        }

        // 2. DASH (clear up to 1080p or Widevine CENC with KID-checked HD upgrade)
        val dashRef = fetchSmilSrc(
            selectorUrl = selectorUrl,
            bearer = session.bearer,
            formats = defaultFormats,
            assetTypes = defaultAssetTypes,
            publicUrl = publicUrl,
            headers = mediaHdrs,
            preferredGuid = idOrCode
        )
        if (dashRef != null) {
            addSubtitles(dashRef.smil, subtitleCallback)
            var (mpdUrl, pid, aid) = dashRef
            var mpdText = runCatching { net.get(mpdUrl, headers = mediaHdrs, timeout = 15).text }.getOrNull().orEmpty()
            var hasWidevine = mpdText.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", true) ||
                mpdText.contains("<ContentProtection", true)
            var hasClearKey = mpdText.contains("e2719d58-a985-b3c9-781a-b030af78d30e", true)

            if (!hasWidevine && !hasClearKey && mpdText.isNotBlank() && bestMpdHeight(mpdText) < 1080) {
                val hdClear = fetchSmilSrc(
                    selectorUrl = selectorUrl,
                    bearer = session.bearer,
                    formats = defaultFormats,
                    assetTypes = CLEAR_HD_DASH_ASSET_TYPES,
                    publicUrl = publicUrl,
                    headers = mediaHdrs,
                    preferredGuid = idOrCode
                )
                if (hdClear != null) {
                    val hdMpd = runCatching { net.get(hdClear.first, headers = mediaHdrs, timeout = 15).text }.getOrNull().orEmpty()
                    if (hdMpd.isNotBlank() && !hdMpd.contains("<ContentProtection", true) && bestMpdHeight(hdMpd) >= 1080) {
                        mpdUrl = hdClear.first
                        pid = hdClear.pid
                        aid = hdClear.aid
                        mpdText = hdMpd
                        hasWidevine = false
                        hasClearKey = false
                    }
                }
            }

            val dashQuality = qualityFromHeight(bestMpdHeight(mpdText)).takeIf { it > 0 } ?: streamUrlQualityHint(mpdUrl)

            if (!hasWidevine && !hasClearKey && mpdText.isNotBlank()) {
                callback(
                    newExtractorLink(name, "$label · DASH", mpdUrl, ExtractorLinkType.DASH) {
                        this.headers = mediaHdrs
                        this.referer = "$origin/"
                        this.quality = dashQuality
                    }
                )
                emitted++
            } else if (hasWidevine && pid.isNotBlank() && aid.isNotBlank()) {
                val licenseUrl = "$LICENSE_URL?releasePid=${enc(pid)}" +
                    "&account=${enc("http://access.auth.theplatform.com/data/Account/$aid")}" +
                    "&schema=1.0&token=${enc(session.bearer)}"
                val (hdMpdUrl, hdMpdText) = bestDash(mpdUrl, mediaHdrs)
                val canUpgradeHd = hdMpdUrl != mpdUrl && !hdMpdText.isNullOrBlank() && kidsCompatible(mpdText, hdMpdText)
                if (canUpgradeHd) {
                    val hdQuality = qualityFromHeight(bestMpdHeight(hdMpdText!!)).takeIf { it > 0 }
                        ?: streamUrlQualityHint(hdMpdUrl)
                    callback(
                        newDrmExtractorLink(
                            source = name,
                            name = "$label · DASH Widevine",
                            url = hdMpdUrl,
                            type = ExtractorLinkType.DASH,
                            uuid = WIDEVINE_DRM_UUID
                        ) {
                            this.licenseUrl = licenseUrl
                            this.headers = mediaHdrs
                            this.referer = "$origin/"
                            this.quality = hdQuality
                        }
                    )
                    emitted++
                }
                callback(
                    newDrmExtractorLink(
                        source = name,
                        name = if (canUpgradeHd) "$label · DASH Widevine (${dashQuality}p)" else "$label · DASH Widevine",
                        url = mpdUrl,
                        type = ExtractorLinkType.DASH,
                        uuid = WIDEVINE_DRM_UUID
                    ) {
                        this.licenseUrl = licenseUrl
                        this.headers = mediaHdrs
                        this.referer = "$origin/"
                        this.quality = dashQuality
                    }
                )
                emitted++
            }
        }

        // 3. Optional EasyProxy fallback
        val proxy = MediasetSettings.easyProxyUrl
        if (proxy.isNotBlank() && !isLive) {
            val targetUrl = pageUrl.ifBlank { videoUrlForGuid(idOrCode) }
            val pwParam = MediasetSettings.easyProxyPassword.takeIf { it.isNotBlank() }?.let { "&api_password=${enc(it)}" }.orEmpty()
            val extJsonUrl = "$proxy/extractor/video?host=mediaset&redirect_stream=false&d=${enc(targetUrl)}$pwParam"
            runCatching {
                val res = json.readTree(net.get(extJsonUrl, timeout = 25).text)
                val dest = res.path("destination_url").asText("")
                val clearkey = res.path("query_params").path("clearkey").asText("")
                if (dest.isNotBlank()) {
                    val m3uUrl = "$proxy/proxy/mpd/manifest.m3u8?d=${enc(dest)}" +
                        (if (clearkey.isNotBlank()) "&clearkey=$clearkey" else "") +
                        "&h_origin=${enc(origin)}&h_referer=${enc("$origin/")}" + pwParam
                    callback(
                        newExtractorLink(name, "$label · EasyProxy", m3uUrl, ExtractorLinkType.M3U8) {
                            this.quality = Qualities.P1080.value
                        }
                    )
                    emitted++
                }
            }
        }

        return emitted > 0
    }

    private suspend fun bestDash(url: String, headers: Map<String, String>): Pair<String, String?> {
        val match = DASH_RES_REGEX.find(url) ?: return url to null
        val prefix = match.groupValues[1]
        val current = match.groupValues[2].lowercase()
        val suffix = match.groupValues[3]
        for (res in listOf("hd", "hr", "sd")) {
            if (res == current) break
            val candidate = "$prefix$res$suffix"
            val resp = runCatching { net.get(candidate, headers = headers, timeout = 15) }.getOrNull() ?: continue
            if (resp.code in 200..299 && resp.text.contains("<MPD", true) && !resp.text.contains("GEOLOCK", true)) {
                return candidate to resp.text
            }
        }
        return url to null
    }

    private fun extractMpdKids(mpdText: String): Set<String> =
        MPD_KID_REGEX.findAll(mpdText).map { it.groupValues[1].replace("-", "").lowercase() }.toSet()

    private fun kidsCompatible(original: String, hdMpd: String): Boolean {
        val rawKids = extractMpdKids(original)
        val hdKids = extractMpdKids(hdMpd)
        if (rawKids.isEmpty() || hdKids.isEmpty()) return true
        return hdKids.any { it in rawKids }
    }

    private fun addSubtitles(smil: String, callback: (SubtitleFile) -> Unit) {
        if (smil.isBlank()) return
        val seen = mutableSetOf<String>()
        for (tag in SMIL_TEXTSTREAM_REGEX.findAll(smil)) {
            val attrs = tag.groupValues[1]
            val subUrl = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1)?.trim().orEmpty()
            if (subUrl.isBlank() || !subUrl.endsWith(".srt", true) || !seen.add(subUrl)) continue
            val lang = Regex("""(?:xml:)?lang=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(attrs)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() } ?: "it"
            callback(SubtitleFile(lang, subUrl))
        }
    }

    private suspend fun fetchNowNext(code: String): JsonNode? = try {
        json.readTree(net.get("$ALIVE_NOWNEXT_URL?channelId=${enc(code)}", headers = webHeaders(MEDIASET_ORIGIN), timeout = 20).text)
    } catch (_: Exception) {
        null
    }

    private suspend fun resolveLiveClear(
        code: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val hdrs = webHeaders(MEDIASET_ORIGIN)
        val root = fetchNowNext(code) ?: return false
        val stations = root.path("response").path("stations")
        val station = if (stations.isObject) stations.fields().asSequence().map { it.value }.firstOrNull() else null
        station ?: return false

        var clearMpd = ""
        var clearHd = ""
        val tuning = station.path("tuningInstruction").path("urn:theplatform:tv:location:any")
        if (tuning.isArray) {
            for (entry in tuning) {
                if (entry.path("protectionScheme").asText("").isNotBlank()) continue
                val link = entry.path("publicUrls").firstOrNull()?.asText("").orEmpty()
                if (link.isBlank()) continue
                val smil = runCatching { net.get("$link?formats=MPEG-DASH&format=SMIL", headers = hdrs, timeout = 20).text }
                    .getOrNull().orEmpty()
                addSubtitles(smil, subtitleCallback)
                val candidate = SMIL_MPD_REGEX.findAll(smil).map { it.groupValues[1] }
                    .firstOrNull { !it.contains("GEOLOCK", true) } ?: continue
                if (!candidate.contains("clr", true)) continue
                if (candidate.contains("manifest_hd", true)) {
                    clearHd = candidate
                    break
                }
                if (clearMpd.isBlank()) clearMpd = candidate
            }
        }
        clearMpd = clearHd.ifBlank { clearMpd }

        if (clearMpd.isBlank()) {
            val mediaPid = station.path("mediaPid").path("urn:theplatform:tv:location:any").asText("").trim()
            if (mediaPid.isNotBlank()) {
                val link = "https://link.api.eu.theplatform.com/s/PR1GhC/$mediaPid"
                val smil = runCatching { net.get("$link?formats=MPEG-DASH&format=SMIL", headers = hdrs, timeout = 20).text }
                    .getOrNull().orEmpty()
                addSubtitles(smil, subtitleCallback)
                clearMpd = SMIL_MPD_REGEX.findAll(smil).map { it.groupValues[1] }
                    .firstOrNull { !it.contains("GEOLOCK", true) && !it.contains("wv_", true) }.orEmpty()
            }
        }
        if (clearMpd.isBlank()) return false

        val manifest = runCatching { net.get(clearMpd, headers = hdrs, timeout = 20) }.getOrNull() ?: return false
        if (manifest.code !in 200..299 || !manifest.text.contains("<MPD", true)) return false
        val cookie = manifest.headers["hdntl"]?.trim()?.takeIf { it.isNotBlank() }
            ?: manifest.headers.values("Set-Cookie").firstNotNullOfOrNull { header ->
                Regex("""(?:^|;\s*)hdntl=([^;]+)""").find(header)
                    ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
            }
            ?: manifest.cookies["hdntl"]?.trim()?.takeIf { it.length > 20 }
            ?: return false

        val chTitle = liveChannels.firstOrNull { it.code == code }?.title ?: code
        val q = when {
            clearMpd.contains("manifest_hd", true) -> Qualities.P1080.value
            clearMpd.contains("manifest_hr", true) -> Qualities.P720.value
            clearMpd.contains("manifest_sd", true) -> qualityFromHeight(576).takeIf { it > 0 } ?: Qualities.P480.value
            else -> qualityFromHeight(bestMpdHeight(manifest.text)).takeIf { it > 0 } ?: Qualities.P1080.value
        }
        callback(
            newExtractorLink(name, "$chTitle · Diretta", clearMpd, ExtractorLinkType.DASH) {
                this.referer = "$MEDIASET_ORIGIN/"
                this.headers = hdrs + mapOf("Cookie" to "hdntl=$cookie")
                this.quality = q
            }
        )
        return true
    }

    private fun bestMpdHeight(mpdText: String): Int =
        MPD_HEIGHT_REGEX.findAll(mpdText).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0

    private fun streamUrlQualityHint(url: String): Int {
        val lower = url.lowercase()
        return when {
            lower.contains("/hd_") || lower.contains("_hd") -> Qualities.P1080.value
            lower.contains("/hr_") || lower.contains("_hr") -> Qualities.P720.value
            lower.contains("/sd_") || lower.contains("_sd") -> qualityFromHeight(576).takeIf { it > 0 } ?: Qualities.P480.value
            else -> Qualities.P1080.value
        }
    }

    internal data class SmilRef(val first: String, val pid: String, val aid: String, val smil: String = "")

    private suspend fun fetchSmilSrc(
        selectorUrl: String,
        bearer: String,
        formats: String,
        assetTypes: String,
        publicUrl: String?,
        headers: Map<String, String>,
        preferredGuid: String = ""
    ): SmilRef? {
        val qs = buildList {
            add("format=SMIL")
            add("auth=${enc(bearer)}")
            add("formats=${enc(formats)}")
            add("assetTypes=${enc(assetTypes)}")
            add("balance=true")
            add("auto=true")
            add("tracking=true")
            add("delivery=Streaming")
            if (!publicUrl.isNullOrBlank()) add("publicUrl=${enc(publicUrl)}")
        }.joinToString("&")
        val sep = if (selectorUrl.contains('?')) "&" else "?"
        val smil = runCatching { net.get(selectorUrl + sep + qs, headers = headers, timeout = 20).text }.getOrNull() ?: return null
        return parseSmilDocument(smil, preferredGuid)?.copy(smil = smil)
    }

    internal fun parseSmilDocument(smil: String, preferredGuid: String = ""): SmilRef? {
        val doc = Jsoup.parse(smil, "", Parser.xmlParser())
        val containers = doc.select("par").ifEmpty { doc.select("switch, body") }

        var best: SmilRef? = null
        var bestScore = -1
        for (par in containers) {
            val tdRaw = par.selectFirst("param[name=trackingData]")?.attr("value").orEmpty()
            val tracking = tdRaw.split('|').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i > 0) part.substring(0, i) to part.substring(i + 1) else null
            }.toMap()
            val pid = tracking["pid"].orEmpty()
            val aid = tracking["aid"].orEmpty()
            val pgidMatch = preferredGuid.isNotBlank() && tracking["pgid"].equals(preferredGuid, ignoreCase = true)

            for (el in par.select("ref, video")) {
                val src = el.attr("src").trim()
                if (!src.contains(".mpd", true) && !src.contains(".m3u8", true)) continue
                val q = qualityFromText("${el.attr("title")} $src")
                val score = (if (pgidMatch) 100 else 0) + q + (if (src.contains("/hd_", true)) 10 else 0)
                if (score > bestScore) {
                    bestScore = score
                    best = SmilRef(src, pid, aid)
                }
            }
        }
        return best
    }

    @Suppress("unused")
    private fun b64url(hex: String): String {
        val clean = hex.trim().replace("-", "")
        val bytes = ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    companion object {
        private const val MEDIASET_ORIGIN = "https://mediasetinfinity.mediaset.it"
        private const val WITTY_ORIGIN = "https://www.wittytv.it"
        private const val WITTY_API = "$WITTY_ORIGIN/wp-json/wittytv-api-app/v1"
        private const val IMG_BY_PREFIX = "https://img-prod-api2.mediasetplay.mediaset.it/api/images/by/v5/ita/by"
        private const val SERIES_FEED = "https://feed.entertainment.tv.theplatform.eu/f/PR1GhC/mediaset-prod-all-series-v2"
        private const val PROGRAMS_FEED = "https://feed.entertainment.tv.theplatform.eu/f/PR1GhC/mediaset-prod-all-programs-v2"
        private const val ACCOUNT_ID = "2702976343"

        private val SERIES_FIELDS = listOf(
            "guid", "title", "plprogram\$year", "plprogram\$tags",
            "mediasetprogram\$pageUrl", "mediasetprogram\$channelsRights",
            "updated", "mediasetprogram\$currentSeason"
        ).joinToString(",")

        private val FEED_CARD_FIELDS = listOf(
            "guid", "title", "plprogram\$year", "plprogram\$programType",
            "plprogram\$seriesId", "plprogram\$thumbnails",
            "mediasetprogram\$brandTitle", "mediasetprogram\$editorialType",
            "mediasetprogram\$videoPageUrl", "mediasetprogram\$channelsRights"
        ).joinToString(",")

        private val FEED_DETAIL_FIELDS = listOf(
            "guid", "title", "description", "plprogram\$longDescription",
            "plprogram\$year", "plprogram\$programType", "plprogram\$tvSeasonNumber",
            "plprogram\$tvSeasonEpisodeNumber", "plprogram\$seriesId",
            "plprogram\$thumbnails", "mediasetprogram\$brandTitle",
            "mediasetprogram\$duration", "mediasetprogram\$genres",
            "mediasetprogram\$editorialType", "mediasetprogram\$publishInfo_lastPublished",
            "mediasetprogram\$videoPageUrl", "mediasetprogram\$channelsRights"
        ).joinToString(",")

        private val EPISODE_FIELDS = listOf(
            "guid", "title", "description", "plprogram\$tvSeasonNumber",
            "plprogram\$tvSeasonEpisodeNumber", "mediasetprogram\$publishInfo_lastPublished",
            "mediasetprogram\$editorialType", "mediasetprogram\$duration",
            "mediasetprogram\$tvLinearSeasonTitle", "mediasetprogram\$subBrandTitle",
            "mediasetprogram\$subBrandDescription", "mediasetprogram\$subBrandId"
        ).joinToString(",")

        private const val LOGIN_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/idm/anonymous/login/v2.0"
        private const val PLAYBACK_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/playback/check/v2.0"
        private const val ALIVE_NOWNEXT_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/alive/nownext/v1.0"
        private const val LICENSE_URL = "https://widevine.entitlement.theplatform.eu/wv/web/ModularDrm/getRawWidevineLicense"
        private const val CLEAR_HLS_ASSET_TYPES =
            "HD,browser,geoIT|geoNo:HD,geoIT|geoNo:HD:" +
                "HR,browser,geoIT|geoNo:HR,geoIT|geoNo:" +
                "SD,browser,geoIT|geoNo:SS,browser,geoIT|geoNo"
        private const val CLEAR_HD_DASH_ASSET_TYPES = "HD,browser,geoIT|geoNo:HD,geoIT|geoNo:HD"
        private const val DEFAULT_ASSET_TYPES =
            "HR,browser,widevine,geoIT|geoNo:HR,browser,geoIT|geoNo:" +
                "SD,browser,widevine,geoIT|geoNo:SD,browser,geoIT|geoNo:" +
                "SS,browser,widevine,geoIT|geoNo:SS,browser,geoIT|geoNo"

        private val MPD_HEIGHT_REGEX = Regex("""\bheight=["'](\d+)["']""", RegexOption.IGNORE_CASE)
        private val MPD_KID_REGEX = Regex("""cenc:default_KID=["']([0-9A-Fa-f-]+)["']""", RegexOption.IGNORE_CASE)
        private val DASH_RES_REGEX = Regex("""^(https?://.*/)(hd|hr|sd)(_(?:wv|no)_mpl\.mpd.*)$""", RegexOption.IGNORE_CASE)
        private val SMIL_TEXTSTREAM_REGEX = Regex("""<textstream\s+([^>]+?)/?>""", RegexOption.IGNORE_CASE)
        private val SMIL_MPD_REGEX = Regex("""<(?:video|ref)\s+[^>]*src=["']([^"']+\.mpd[^"']*)["']""", RegexOption.IGNORE_CASE)

        private const val ROW_LIMIT = 30
        private const val CINEMA_LIMIT = 78
        private const val SECTION_TTL_MS = 6 * 60 * 60_000L
        private const val WITTY_TTL_MS = 30 * 60_000L
        private const val FEED_PAGE_SIZE = 500
        private const val FULL_EPISODE_LIMIT = 5000
        private const val CLIP_LIMIT = 3000
        private const val UNFILTERED_LIMIT = 1000

        private val GUID_REGEX = Regex("(?:^|[^A-Za-z0-9])(F[A-Z0-9]{15})(?=$|[^A-Za-z0-9])", RegexOption.IGNORE_CASE)
        private val SERIES_ID_SUFFIX = Regex("(?:^|_)(SE\\d{6,})$", RegexOption.IGNORE_CASE)
        private val CLIP_GUID_SUFFIX = Regex("C\\d{2}$")

        private val GUID_PAGE_PATTERNS = listOf(
            Regex("""guIDcurrentGlobal\s*=\s*["']([A-Z0-9]+)["']""", RegexOption.IGNORE_CASE),
            Regex("""programGuid(?:=|%3D)(F[A-Z0-9]{15})""", RegexOption.IGNORE_CASE),
            Regex("""(?:^|[^A-Za-z0-9])(F[A-Z0-9]{15})(?=$|[^A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        )

        private val WITTY_MONTHS = mapOf(
            "gennaio" to 1, "febbraio" to 2, "marzo" to 3, "aprile" to 4,
            "maggio" to 5, "giugno" to 6, "luglio" to 7, "agosto" to 8,
            "settembre" to 9, "ottobre" to 10, "novembre" to 11, "dicembre" to 12
        )

        fun rowKey(name: String): String =
            name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
    }
}
