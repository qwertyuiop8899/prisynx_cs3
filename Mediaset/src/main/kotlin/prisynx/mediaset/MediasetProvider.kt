package prisynx.mediaset

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Prerelease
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
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.UA_PC
import prisynx.providers.core.absUrl
import prisynx.providers.core.enc
import prisynx.providers.core.json
import prisynx.providers.core.net
import prisynx.providers.core.normalizeTitle
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Mediaset Infinity (mediasetinfinity.mediaset.it).
 *
 * Live channels are published as clear (non encrypted) signed DASH streams by
 * ThePlatform, so they play directly in the CloudStream player. On demand
 * content is protected with Widevine: the extension asks for an anonymous
 * `beToken`, resolves the SMIL manifest with it and forwards the Widevine
 * license URL to the player, which performs the actual challenge.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class, Prerelease::class)
class MediasetProvider : TmdbProvider("Mediaset Infinity", "https://mediasetinfinity.mediaset.it") {
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Live)
    override val supportsMovies = true
    override val supportsTv = true

    // ------------------------------------------------------------ endpoints

    private val site = "https://mediasetinfinity.mediaset.it"
    private val feed = "https://feed.entertainment.tv.theplatform.eu/f/PR1GhC/mediaset-prod-all-programs-v2"
    private val api = "https://api-ott-prod-fe.mediaset.net/PROD/play"
    private val licenseUrl = "https://widevine.entitlement.theplatform.eu/wv/web/ModularDrm/getRawWidevineLicense"
    private val accountId = "2702976343"

    private val wittyOrigin = "https://www.wittytv.it"
    private val wittyApi = "$wittyOrigin/wp-json/wittytv-api-app/v1"

    private val assetTypes =
        "HD,browser,widevine,geoIT|geoNo:HD,browser,geoIT|geoNo:HD,geoIT|geoNo:" +
            "SD,browser,widevine,geoIT|geoNo:SD,browser,geoIT|geoNo:SD,geoIT|geoNo"

    private val feedFields = listOf(
        "guid",
        "title",
        "description",
        "plprogram\$programType",
        "plprogram\$seriesId",
        "plprogram\$tvSeasonNumber",
        "plprogram\$tvSeasonEpisodeNumber",
        "plprogram\$thumbnails",
        "plprogram\$year",
        "plprogram\$longDescription",
        "mediasetprogram\$editorialType",
        "mediasetprogram\$videoPageUrl",
        "mediasetprogram\$pageUrl",
        "mediasetprogram\$brandTitle",
        "mediasetprogram\$brandId",
        "mediasetprogram\$duration",
        "mediasetprogram\$genres",
        "mediasetprogram\$channelsRights",
        "mediasetprogram\$publishInfo_lastPublished",
        "mediasetprogram\$subBrandTitle",
        "mediasetprogram\$subBrandId",
        "mediasetprogram\$tvLinearSeasonTitle"
    ).joinToString(",")

    /** Lighter field set for home/search cards (descriptions are loaded later). */
    private val cardFields = listOf(
        "guid",
        "title",
        "plprogram\$programType",
        "plprogram\$seriesId",
        "plprogram\$thumbnails",
        "plprogram\$year",
        "mediasetprogram\$editorialType",
        "mediasetprogram\$videoPageUrl",
        "mediasetprogram\$brandTitle",
        "mediasetprogram\$channelsRights",
        "mediasetprogram\$subBrandTitle",
        "mediasetprogram\$subBrandId"
    ).joinToString(",")

    /** Lean fields for episode lists: no thumbnails, keeps pages small. */
    private val episodeFields = listOf(
        "guid",
        "title",
        "description",
        "plprogram\$tvSeasonNumber",
        "plprogram\$tvSeasonEpisodeNumber",
        "mediasetprogram\$publishInfo_lastPublished",
        "mediasetprogram\$editorialType",
        "mediasetprogram\$duration",
        "mediasetprogram\$tvLinearSeasonTitle",
        "mediasetprogram\$subBrandTitle",
        "mediasetprogram\$subBrandDescription",
        "mediasetprogram\$subBrandId"
    ).joinToString(",")

    private val feedHeaders = mapOf(
        "User-Agent" to UA_PC,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$site/",
        "Origin" to site
    )

    private val wittyHeaders = mapOf(
        "User-Agent" to UA_PC,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$wittyOrigin/",
        "Origin" to wittyOrigin
    )

    private val cdnHeaders = mapOf(
        "User-Agent" to UA_PC,
        "Referer" to "$site/",
        "Origin" to site
    )

    // ------------------------------------------------------------ live channels

    private data class LiveChannel(
        val code: String,
        val label: String,
        val slug: String,
        val logo: String
    )

    private val channels = listOf(
        LiveChannel("C5", "Canale 5", "canale5", channelLogo("c5")),
        LiveChannel("I1", "Italia 1", "italia1", channelLogo("i1")),
        LiveChannel("R4", "Rete 4", "rete4", channelLogo("r4")),
        LiveChannel("LB", "20", "20mediaset", channelLogo("20")),
        LiveChannel("KI", "Iris", "iris", channelLogo("iris")),
        LiveChannel("KA", "La 5", "la5", channelLogo("la5")),
        LiveChannel("B6", "Cine34", "cine34", channelLogo("b6")),
        LiveChannel("FU", "Focus", "focus", channelLogo("focus")),
        LiveChannel("LT", "Top Crime", "topcrime", channelLogo("topcrime")),
        LiveChannel("I2", "Italia 2", "italia2", channelLogo("i2")),
        LiveChannel("KF", "Tgcom24", "video", channelLogo("tgcom")),
        LiveChannel("KQ", "Mediaset Extra", "mediasetextra", channelLogo("extra")),
        LiveChannel("KB", "Boing", "kids", channelLogo("kb")),
        LiveChannel("LA", "Cartoonito", "kids", channelLogo("la")),
        LiveChannel("U4", "Radio Norba TV", "radio-norba-tv", channelLogo("u4"))
    )

    private fun channelOf(code: String): LiveChannel? =
        channels.firstOrNull { it.code.equals(code, ignoreCase = true) }

    // ------------------------------------------------------------ native refs

    private sealed class NativeRef {
        data class Live(val code: String) : NativeRef()
        data class Video(val guid: String) : NativeRef()
        data class Series(val seriesId: String) : NativeRef()
        data class Witty(val url: String) : NativeRef()
    }

    private fun parseNative(value: String): NativeRef? {
        val clean = value.trim().substringBefore('?').substringBefore('#')
        val uri = try {
            URI(clean)
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host == "wittytv.it") {
            val first = uri.path.orEmpty().split('/').firstOrNull { it.isNotBlank() }
                ?: return null
            return NativeRef.Witty("$wittyOrigin/$first/")
        }
        if (host != "mediasetinfinity.mediaset.it" && host != "mediasetplay.mediaset.it") {
            return null
        }

        val parts = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null

        // Section pages use /<section>/<slug>_SE<id>: recognise the series id
        // before the generic /video and /programmi-tv branches.
        if (parts[0] != "diretta") {
            val seriesId = SERIES_ID_SUFFIX.find(parts.last())
                ?.groupValues?.get(1)
            if (seriesId != null) return NativeRef.Series(seriesId.uppercase())
        }

        when (parts[0]) {
            "diretta" -> {
                val last = parts.getOrNull(1) ?: return null
                val code = Regex("_c([A-Za-z0-9]{2})$").find(last)?.groupValues?.get(1)
                    ?: last.substringAfterLast('_').removePrefix("c")
                return code.takeIf { it.isNotBlank() }?.let { NativeRef.Live(it.uppercase()) }
            }
            "serie" -> {
                // Real pages are /serie/<slug>/<SE...>: scan the path for the id.
                val id = parts.drop(1).firstOrNull {
                    it.startsWith("SE", true) && it.length >= 3
                } ?: parts.getOrNull(1)
                return id?.takeIf { it.startsWith("SE", true) }
                    ?.let { NativeRef.Series(it.uppercase()) }
            }
            "video", "programmi-tv", "movie" -> {
                val last = parts.last()
                val guid = Regex("_([A-Za-z][0-9A-Za-z]{7,})$").find(last)
                    ?.groupValues?.get(1)
                    ?: last.substringAfterLast('_').takeIf { it.length >= 8 }
                return guid?.let { NativeRef.Video(it) }
            }
        }
        return null
    }

    private fun liveUrl(channel: LiveChannel) = "$site/diretta/${channel.slug}_c${channel.code}"

    private fun seriesUrl(seriesId: String) = "$site/serie/$seriesId"

    private fun videoUrlOf(node: JsonNode): String =
        absUrl(node.path("mediasetprogram\$videoPageUrl").asText(""), "$site/")

    private fun videoUrlForGuid(guid: String) = "$site/video/v_$guid"

    fun ownsUrl(url: String): Boolean = parseNative(url) != null

    // ------------------------------------------------------------ feed helpers

    private suspend fun feedQuery(
        query: String,
        timeout: Long = 30,
        fields: String = feedFields
    ): List<JsonNode> {
        val url = "$feed?form=json&$query&fields=${enc(fields)}"
        val body = try {
            net.get(url, headers = feedHeaders, timeout = timeout).text
        } catch (e: Exception) {
            return emptyList()
        }
        return runCatching {
            json.readTree(body).path("entries").toList()
        }.getOrDefault(emptyList())
    }

    private suspend fun fetchEntry(guid: String): JsonNode? = feedQuery(
        "range=1-1&byGuid=${enc(guid)}",
        timeout = 25
    ).firstOrNull()

    private suspend fun fetchSeries(seriesId: String): List<JsonNode> {
        val full = "http://data.entertainment.tv.theplatform.eu/entertainment/data/Program/guid/$accountId/$seriesId"
        val base = "sort=${enc("mediasetprogram\$publishInfo_lastPublished|desc")}" +
            "&bySeriesId=${enc(full)}"
        val episodes = feedQuery("range=1-100&byProgramType=episode&$base")
            .filter { isPlayable(it) && !isTrailer(it) && isWantedProgram(it) }
        if (episodes.isNotEmpty()) return episodes
        // Some brands do not expose programType=episode: fall back to the full series.
        return feedQuery("range=1-100&$base")
            .filter { isPlayable(it) && !isTrailer(it) && isWantedProgram(it) }
    }

    // ------------------------------------------------------------ text helpers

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
            val url = value.path("plprogram\$url").asText("")
                .ifBlank { value.path("url").asText("") }
            if (url.isNotBlank()) return url
        }
        for (value in thumbs) {
            val url = value.path("plprogram\$url").asText("")
                .ifBlank { value.path("url").asText("") }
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

    private fun descriptionOf(node: JsonNode): String =
        text(node, "plprogram\$longDescription", "description")

    private fun yearOf(node: JsonNode): Int? =
        node.path("plprogram\$year").asText("").trim().toIntOrNull()
            ?: node.path("plprogram\$year").asInt(0).takeIf { it > 0 }

    private fun durationOf(node: JsonNode): Int? =
        node.path("mediasetprogram\$duration").asInt(0)
            .takeIf { it > 0 }
            ?.let { (it / 60).coerceAtLeast(1) }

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
        node.path("guid").asText("").trim().ifBlank {
            text(node, "id").substringAfterLast('/')
        }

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

    /**
     * The feed mixes full episodes/movies with short promos, "anticipazioni"
     * and other extras. Only keep playable editorial content in the catalogue.
     */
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

    /**
     * Mediaset marks subscription-only content with SVOD rights only. Those
     * items answer playback/check without a mediaSelector, so they would show
     * up as dead cards. Keep only entries that can be played anonymously.
     */
    private fun isPlayable(node: JsonNode): Boolean {
        // With a logged-in account token the subscription catalogue is fair game.
        if (MediasetSettings.hasToken) return true
        val rights = node.path("mediasetprogram\$channelsRights")
        if (rights.isMissingNode || rights.isNull) return true
        val values = when {
            rights.isArray -> rights.map { it.asText("").trim() }
            rights.isTextual -> listOf(rights.asText("").trim())
            else -> emptyList()
        }.filter { it.isNotBlank() }
        if (values.isEmpty()) return true
        return values.any {
            it.equals("AVOD", true) || it.endsWith("_AVOD", true)
        }
    }

    // ------------------------------------------------------------ catalogue

    private data class RowSpec(val label: String, val query: String)

    /**
     * One catalogue section as published by Mediaset Infinity. `sections` are
     * the first path segment of `mediasetprogram$pageUrl` (for example
     * `/fiction/...` or `/serie-tv/...`), so the rows mirror the sections of
     * the official site without parsing any HTML.
     */
    private data class SectionSpec(
        val label: String,
        val sections: Set<String>,
        val seriesLimit: Int,
        val videoLimit: Int,
        val videoQuery: String,
        val videoPerSeries: Int,
        val videosFirst: Boolean = false,
        val groupEpisodesBySeries: Boolean = false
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

    /**
     * Official section order and mix, matching qwerty's parsing of the
     * Mediaset Infinity pages: every section has series cards plus the newest
     * individual full episodes/movies shown by the site.
     */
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
            videosFirst = true,
            groupEpisodesBySeries = true
        ),
        SectionSpec(
            "Kids",
            setOf("kids"),
            52, 24,
            "byTags=${enc("Kids|Cartoni")}&sort=${enc("updated|desc")}",
            6
        )
    )

    private val cinemaQuery =
        "byProgramType=movie&sort=${enc("updated|desc")}"

    /** Used only when the series feed cannot be reached (offline / throttled). */
    private val fallbackRows = listOf(
        RowSpec("Programmi TV", "byTags=${enc("Intrattenimento")}&sort=${enc("updated|desc")}"),
        RowSpec("Fiction e Serie TV", "byTags=${enc("Fiction")}&sort=${enc("updated|desc")}"),
        RowSpec("Documentari", "byTags=${enc("Documentari")}&sort=${enc("updated|desc")}"),
        RowSpec("Kids", "byTags=${enc("Kids")}&sort=${enc("updated|desc")}")
    )

    // ------------------------------------------------------------ series index

    private val seriesFeed =
        "https://feed.entertainment.tv.theplatform.eu/f/PR1GhC/mediaset-prod-all-series-v2"

    private val seriesFields = listOf(
        "guid",
        "title",
        "plprogram\$year",
        "plprogram\$tags",
        "mediasetprogram\$pageUrl",
        "mediasetprogram\$channelsRights",
        "updated",
        "mediasetprogram\$currentSeason"
    ).joinToString(",")

    @Volatile
    private var sectionCache: List<SectionSeries>? = null

    @Volatile
    private var sectionCacheAt = 0L

    /**
     * The whole Mediaset Infinity series catalogue (the feed equivalent of
     * qwerty's sitemap index). Two pages cover every series currently online;
     * the lean field set keeps the payload around 1 MB.
     */
    private suspend fun seriesIndex(): List<SectionSeries> {
        val now = System.currentTimeMillis()
        sectionCache?.let { cached ->
            if (now - sectionCacheAt < SECTION_TTL_MS) return cached
        }
        val out = mutableListOf<SectionSeries>()
        var start = 1
        while (start <= 2001) {
            val url = "$seriesFeed?form=json&range=$start-${start + 999}" +
                "&fields=${enc(seriesFields)}"
            val body = try {
                net.get(url, headers = feedHeaders, timeout = 30).text
            } catch (e: Exception) {
                break
            }
            val entries = runCatching {
                json.readTree(body).path("entries").toList()
            }.getOrDefault(emptyList())
            if (entries.isEmpty()) break
            for (node in entries) {
                val id = guidOf(node)
                val title = node.path("title").asText("").trim()
                if (id.isBlank() || title.isBlank()) continue
                // Keep the full catalogue index like qwerty: the series card is
                // only a container, playability is checked per episode later.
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

    /**
     * Approximates the order of the official carousels: on-air / prime time /
     * top content first, newest content inside each group. This keeps the rows
     * close to qwerty's schedule while still using only feed metadata.
     */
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
        val season = node.path("mediasetprogram\$currentSeason").path("default")
            .asText("").trim()
        if (season.isBlank()) return ""
        return "https://img-prod-api2.mediasetplay.mediaset.it/api/images/mst/v5/ita/" +
            "$season/image_vertical/264/396"
    }

    private fun pageUrlOf(node: JsonNode): String {
        val raw = node.path("mediasetprogram\$pageUrl").asText("").trim()
        return when {
            raw.isBlank() -> ""
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http") -> raw
            raw.startsWith("/") -> "$site$raw"
            else -> "$site/$raw"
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

    private fun seriesCard(item: SectionSeries): SearchResponse {
        val native = item.pageUrl.contains("mediasetinfinity.mediaset.it") ||
            item.pageUrl.contains("mediasetplay.mediaset.it")
        val url = if (native) item.pageUrl else seriesUrl(item.id)
        return newTvSeriesSearchResponse(item.title, url, TvType.TvSeries, fix = false) {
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
        // Episodes grouped into series cards at the front of the row already
        // represent those series; do not show the same series twice.
        val seenUrls = videos.mapNotNull { it.url }.toMutableSet()
        val uniqueSeries = series.filter { seenUrls.add(it.url) }
        val cards = if (spec.videosFirst) videos + uniqueSeries else uniqueSeries + videos
        return if (cards.isEmpty()) null else HomePageList(spec.label, cards)
    }

    /**
     * A single full episode/movie card, like the video cards parsed by qwerty
     * from the section pages. Clips and promos stay out of the catalogue.
     */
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

    private fun fallbackSeriesCard(seriesId: String, node: JsonNode): SearchResponse? {
        val title = brandTitleOf(node).ifBlank { node.path("title").asText("").trim() }
        if (title.isBlank()) return null
        return newTvSeriesSearchResponse(title, seriesUrl(seriesId), TvType.TvSeries, fix = false) {
            posterUrl = posterOf(node).takeIf { it.isNotBlank() }
            year = yearOf(node)
        }
    }

    private suspend fun buildSectionVideos(
        spec: SectionSpec,
        sectionById: Map<String, String>,
        seriesById: Map<String, SectionSeries>
    ): List<SearchResponse> {
        if (spec.videoLimit <= 0) return emptyList()
        val range = (spec.videoLimit * 2).coerceAtMost(100)
        val entries = feedQuery(
            "range=1-$range&${spec.videoQuery}",
            timeout = 25,
            fields = cardFields
        )
        val cards = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val groupedSeries = mutableSetOf<String>()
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
            val programType = node.path("plprogram\$programType").asText("").trim().lowercase()
            if (spec.groupEpisodesBySeries && seriesId.isNotBlank() && programType == "episode") {
                if (!groupedSeries.add(seriesId)) continue
                val card = seriesById[seriesId]?.let { seriesCard(it) }
                    ?: fallbackSeriesCard(seriesId, node)
                    ?: continue
                cards.add(card)
                perSeries[key] = used + 1
            } else {
                val card = videoCard(node) ?: continue
                if (!seen.add(guidOf(node))) continue
                cards.add(card)
                perSeries[key] = used + 1
            }
            if (cards.size >= spec.videoLimit) break
        }
        return cards
    }

    private fun liveCard(channel: LiveChannel): SearchResponse =
        newLiveSearchResponse(channel.label, liveUrl(channel), TvType.Live, fix = false) {
            posterUrl = channel.logo
        }

    private fun catalogKey(node: JsonNode): String {
        val series = seriesSuffix(node)
        return if (series.isNotBlank()) "s:$series" else "g:${guidOf(node)}"
    }

    private fun catalogCard(node: JsonNode, requirePlayable: Boolean = true): SearchResponse? {
        val title = node.path("title").asText("").trim()
        if (title.isBlank() || isTrailer(node) || !isWantedProgram(node)) return null
        if (requirePlayable && !isPlayable(node)) return null
        val poster = posterOf(node)
        val year = yearOf(node)
        val series = seriesSuffix(node)
        if (series.isNotBlank()) {
            return newTvSeriesSearchResponse(
                brandTitleOf(node),
                seriesUrl(series),
                TvType.TvSeries,
                fix = false
            ) {
                posterUrl = poster.takeIf { it.isNotBlank() }
                this.year = year
            }
        }
        val videoUrl = videoUrlOf(node).ifBlank { videoUrlForGuid(guidOf(node)) }
        return newMovieSearchResponse(title, videoUrl, TvType.Movie, fix = false) {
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
            val entries = feedQuery(
                "range=$start-$end&${spec.query}",
                timeout = 25,
                fields = cardFields
            )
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
     * Catalogue rows (live channels + the official on demand sections), also
     * used by the PriSynx hub. The series rows are built from the full series
     * feed and grouped exactly like the Mediaset Infinity sections; the cinema
     * row uses movie entries, always sorted by publication date descending.
     */
    suspend fun catalogueRows(
        includeWitty: Boolean = MediasetSettings.showWitty,
        enabledKeys: Set<String>? = null
    ): List<HomePageList> = coroutineScope {
        fun enabled(label: String): Boolean =
            enabledKeys == null || rowKey(label) in enabledKeys
        val live = if (enabled("Dirette TV")) {
            HomePageList(
                "Dirette TV",
                channels.map { liveCard(it) }
            )
        } else {
            null
        }
        val activeSections = sectionSpecs.filter { enabled(it.label) }
        val wantCinema = enabled("Cinema")
        val wantWitty = includeWitty && enabled("WittyTV")
        val needSeries = activeSections.isNotEmpty()
        val indexJob = async {
            if (!needSeries) return@async emptyList()
            try {
                seriesIndex()
            } catch (e: Exception) {
                emptyList()
            }
        }
        val cinemaJob = async {
            if (!wantCinema) return@async null
            try {
                buildRow(RowSpec("Cinema", cinemaQuery), CINEMA_LIMIT, requirePlayable = false)
            } catch (e: Exception) {
                null
            }
        }
        val wittyJob = async {
            if (!wantWitty) return@async null
            try {
                wittyRow()
            } catch (e: Exception) {
                null
            }
        }
        val index = indexJob.await()
        val cinema = cinemaJob.await()
        val witty = wittyJob.await()
        val sectionById = index.associate { it.id to it.section }
        val seriesById = index.associateBy { it.id }
        // Fetch the individual videos one section at a time: four parallel
        // 1 MB JSON pages would defeat the whole point of the feed rewrite.
        val sectionVideos = if (index.isNotEmpty()) {
            activeSections.associateWith { spec ->
                try {
                    buildSectionVideos(spec, sectionById, seriesById)
                } catch (e: Exception) {
                    emptyList()
                }
            }
        } else {
            emptyMap()
        }
        val fallback = if (index.isEmpty()) {
            fallbackRows.filter { enabled(it.label) }.map { spec ->
                async {
                    try {
                        buildRow(spec)
                    } catch (e: Exception) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        } else {
            emptyList()
        }
        buildList {
            live?.let { add(it) }
            if (index.isNotEmpty()) {
                for (spec in sectionSpecs) {
                    if (spec in activeSections) {
                        sectionRow(spec, index, sectionVideos[spec].orEmpty())?.let { add(it) }
                    }
                    // Cinema sits between Fiction and Documentari, like the site.
                    if (spec.label == "Fiction e Serie TV") cinema?.let { add(it) }
                }
            } else {
                fallback.take(2).forEach { add(it) }
                cinema?.let { add(it) }
                fallback.drop(2).forEach { add(it) }
            }
            witty?.let { add(it) }
        }
    }

    // ------------------------------------------------------------ WittyTV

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

    @Volatile
    private var wittyCards: List<SearchResponse>? = null

    @Volatile
    private var wittyCardsAt = 0L

    private suspend fun wittyJson(path: String): JsonNode? {
        val url = "$wittyApi/$path"
        val body = try {
            net.get(url, headers = wittyHeaders, timeout = 25).text
        } catch (e: Exception) {
            return null
        }
        return runCatching { json.readTree(body) }.getOrNull()
    }

    /**
     * WittyTV's app API exposes the same JSON catalogue as the official app:
     * no HTML is parsed. The home feed only provides the program cards, while
     * every show page is loaded through `resolve` + `content?postid=`.
     */
    private suspend fun wittySeriesCards(): List<SearchResponse> {
        val now = System.currentTimeMillis()
        wittyCards?.let { cached ->
            if (now - wittyCardsAt < WITTY_TTL_MS) return cached
        }
        val root = wittyJson("hp") ?: return wittyCards.orEmpty()
        val cards = mutableListOf<SearchResponse>()
        for (group in root.path("groups")) {
            if (!group.path("type").asText("").equals("series-collection", true)) continue
            for (item in group.path("items")) {
                val title = item.path("title").asText("").trim()
                val link = item.path("link").asText("").trim()
                if (title.isBlank() || !link.startsWith(wittyOrigin, true)) continue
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
            wittyCards = cards
            wittyCardsAt = now
        }
        return cards
    }

    private suspend fun wittyRow(): HomePageList? {
        val cards = try {
            wittySeriesCards()
        } catch (e: Exception) {
            emptyList()
        }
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
        val clips = items.filterNot { it.isFull }
        val split = fulls.isNotEmpty() && clips.isNotEmpty() && MediasetSettings.showClips
        val order = compareByDescending<WittyItem> { it.published > 0L }
            .thenByDescending { it.published }
        val episodes = mutableListOf<Episode>()
        val seasons = mutableListOf<SeasonData>()

        fun emit(list: List<WittyItem>, season: Int) {
            list.sortedWith(order).forEachIndexed { index, item ->
                episodes.add(newEpisode(videoUrlForGuid(item.guid), {
                    this.name = wittyEpisodeLabel(item)
                    this.season = season
                    this.episode = index + 1
                    this.date = item.published.takeIf { it > 0L }
                    this.posterUrl = item.poster.takeIf { it.isNotBlank() }
                    this.runTime = item.minutes
                }, fix = false))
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
        val clean = value.trim()
            .replace('\u00a0', ' ')
            .replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return 0L
        val match = Regex("(\\d{1,2})\\s+([A-Za-z\\u00C0-\\u024F]+)\\s+(\\d{4})")
            .find(clean) ?: return 0L
        val day = match.groupValues[1].toIntOrNull() ?: return 0L
        val month = WITTY_MONTHS[match.groupValues[2].lowercase()] ?: return 0L
        val year = match.groupValues[3].toIntOrNull() ?: return 0L
        return runCatching {
            java.util.Calendar.getInstance(TimeZone.getTimeZone("Europe/Rome")).apply {
                clear()
                set(year, month - 1, day, 12, 0, 0)
            }.timeInMillis
        }.getOrDefault(0L)
    }

    private fun wittyDurationLabel(raw: String): String {
        if (raw.isBlank()) return ""
        if (raw.contains("PUNTATA", true)) return "Puntata"
        val minutes = Regex("(\\d+)\\s*MIN", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.get(1)
        return when {
            raw.contains("<") -> "<1m"
            minutes != null -> "${minutes}m"
            else -> raw
        }
    }

    private fun wittyMinutes(raw: String): Int? {
        if (raw.contains("PUNTATA", true)) return null
        return Regex("(\\d+)\\s*MIN", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun wittyEpisodeLabel(item: WittyItem): String =
        listOf(item.date, item.duration, item.title.replace(Regex("\\s+"), " ").trim())
            .filter { it.isNotBlank() }
            .joinToString(" ")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val rows = try {
            catalogueRows()
        } catch (e: Exception) {
            emptyList()
        }
        return newHomePageResponse(rows, false)
    }

    // ------------------------------------------------------------ search

    private suspend fun nativeSearch(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val entries = feedQuery("range=1-100&q=${enc(query)}", timeout = 20, fields = cardFields)
        val cards = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (entry in entries) {
            val card = catalogCard(entry, requirePlayable = false) ?: continue
            if (seen.add(catalogKey(entry))) cards.add(card)
        }
        // qwerty's catalogue index: series that have no recent episode never
        // show up in the program feed search, so add matches from the full
        // series feed as well (deduplicated by title).
        val wanted = normalizeTitle(query)
        if (wanted.isNotBlank()) {
            val seenNames = cards.map { normalizeTitle(it.name) }.toMutableSet()
            val indexCards = try {
                seriesIndex().asSequence()
                    .filter { matchesQuery(it.title, wanted) }
                    .sortedByDescending { it.updated }
                    .take(20)
                    .map { seriesCard(it) }
                    .filter { seenNames.add(normalizeTitle(it.name)) }
                    .toList()
            } catch (e: Exception) {
                emptyList()
            }
            cards.addAll(indexCards)
            // WittyTV shows share the Mediaset assets, but a Mediaset series
            // with the same normalized title wins (qwerty's dedupe rule).
            val wittyCards = try {
                if (MediasetSettings.showWitty) {
                    wittySeriesCards()
                        .asSequence()
                        .filter { matchesQuery(it.name, wanted) }
                        .filter { seenNames.add(normalizeTitle(it.name)) }
                        .take(20)
                        .toList()
                } else {
                    emptyList()
                }
            } catch (e: Exception) {
                emptyList()
            }
            cards.addAll(wittyCards)
        }
        return cards
    }

    private fun matchesQuery(title: String, wanted: String): Boolean {
        val norm = normalizeTitle(title)
        if (norm.isBlank()) return false
        if (norm == wanted || norm.contains(wanted)) return true
        val tokens = wanted.split(' ').filter { it.isNotBlank() }
        return tokens.isNotEmpty() && tokens.all { norm.contains(it) }
    }

    /** Mediaset only search (no TMDB fallback), used by the PriSynx hub. */
    internal suspend fun searchNative(query: String): List<SearchResponse> = nativeSearch(query)

    override suspend fun search(query: String): List<SearchResponse> = nativeSearch(query)

    // ------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse {
        return when (val ref = parseNative(url)) {
            is NativeRef.Live -> loadLive(ref, url)
            is NativeRef.Series -> loadSeries(ref, url)
                ?: throw ErrorLoadingException("Serie non disponibile")
            is NativeRef.Video -> loadVideo(ref, url)
                ?: throw ErrorLoadingException("Video non disponibile")
            is NativeRef.Witty -> loadWittyPage(ref, url)
                ?: throw ErrorLoadingException("WittyTV non disponibile")
            null -> super.load(url)
        }
    }

    private suspend fun loadLive(ref: NativeRef.Live, url: String): LoadResponse {
        val channel = channelOf(ref.code) ?: throw ErrorLoadingException("Canale non disponibile")
        val response = fetchNowNext(ref.code)
        val program = response?.path("response")?.path("currentListing")?.path("program")
        val nowTitle = program?.path("mediasetprogram\$brandTitle")?.asText("")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: program?.path("title")?.asText("")?.trim()?.takeIf { it.isNotBlank() }
        val plot = program?.path("description")?.asText("")?.trim().orEmpty()
        return newLiveStreamLoadResponse(
            name = if (nowTitle.isNullOrBlank()) channel.label else "${channel.label} · $nowTitle",
            url = url,
            dataUrl = url
        ) {
            posterUrl = channel.logo
            this.plot = plot.takeIf { it.isNotBlank() }
        }
    }

    private suspend fun loadVideo(ref: NativeRef.Video, url: String): LoadResponse? {
        val node = fetchEntry(ref.guid)
            ?: return loadVideoByPage(url)
        return movieResponse(node, url)
    }

    /**
     * Fallback for real website pages that do not carry their GUID in the
     * path: scrape the page for the `guIDcurrentGlobal` value used by the site.
     */
    private suspend fun loadVideoByPage(url: String): LoadResponse? {
        val html = try {
            net.get(url, headers = cdnHeaders, timeout = 25).text
        } catch (e: Exception) {
            return null
        }
        val guid = Regex("guIDcurrentGlobal\\s*=\\s*\"([^\"]+)\"").find(html)
            ?.groupValues?.get(1) ?: return null
        val node = fetchEntry(guid) ?: return null
        return movieResponse(node, videoUrlForGuid(guid))
    }

    private suspend fun movieResponse(node: JsonNode, url: String): LoadResponse {
        val title = text(node, "title", "mediasetprogram\$brandTitle").ifBlank { "Mediaset Infinity" }
        return newMovieLoadResponse(title, url, TvType.Movie, dataUrl = url) {
            posterUrl = posterOf(node).takeIf { it.isNotBlank() }
            backgroundPosterUrl = backgroundOf(node).takeIf { it.isNotBlank() }
            plot = descriptionOf(node).takeIf { it.isNotBlank() }
            year = yearOf(node)
            duration = durationOf(node)
            tags = tagsOf(node).takeIf { it.isNotEmpty() }
        }
    }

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

    private suspend fun fetchSeriesMeta(seriesId: String): SeriesMeta? {
        val fields = listOf(
            "guid",
            "title",
            "description",
            "plprogram\$year",
            "plprogram\$tags",
            "mediasetprogram\$pageUrl",
            "plprogram\$thumbnails"
        ).joinToString(",")
        val url = "$seriesFeed?form=json&range=1-1&byGuid=${enc(seriesId)}" +
            "&fields=${enc(fields)}"
        val body = try {
            net.get(url, headers = feedHeaders, timeout = 25).text
        } catch (e: Exception) {
            return null
        }
        val node = runCatching {
            json.readTree(body).path("entries").firstOrNull()
        }.getOrNull() ?: return null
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

    private fun parseFeedEpisode(
        node: JsonNode,
        order: Int,
        fallbackSeason: Int = 1
    ): FeedEpisode? {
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
            seasonTitle = node.path("mediasetprogram\$tvLinearSeasonTitle")
                .asText("").trim(),
            number = if (rawNumber > 0) rawNumber else Int.MAX_VALUE,
            published = published,
            duration = node.path("mediasetprogram\$duration").asInt(0),
            description = descriptionOf(node).takeIf { it.isNotBlank() },
            isClip = isClip,
            subBrandTitle = node.path("mediasetprogram\$subBrandTitle").asText("").trim(),
            subBrandDescription = node.path("mediasetprogram\$subBrandDescription")
                .asText("").trim(),
            subBrandId = node.path("mediasetprogram\$subBrandId").asText("").trim(),
            order = order
        )
    }

    private suspend fun feedPage(
        query: String,
        timeout: Long = 25
    ): Pair<Int, List<JsonNode>> {
        val url = "$feed?form=json&$query&fields=${enc(episodeFields)}"
        val body = try {
            net.get(url, headers = feedHeaders, timeout = timeout).text
        } catch (e: Exception) {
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
        val sid = "http://data.entertainment.tv.theplatform.eu/entertainment/data/Program/" +
            "guid/$accountId/$seriesId"
        val base = "bySeriesId=${enc(sid)}" +
            "&byCustomValue=${enc("{editorialType}{$editorial}")}" +
            "&sort=${enc(sort)}"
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

    private suspend fun fetchUnfiltered(
        seriesId: String,
        seen: MutableSet<String>
    ): List<FeedEpisode> {
        val sid = "http://data.entertainment.tv.theplatform.eu/entertainment/data/Program/" +
            "guid/$accountId/$seriesId"
        val (_, batch) = feedPage(
            "range=1-$UNFILTERED_LIMIT&bySeriesId=${enc(sid)}" +
                "&sort=${enc("updated|desc")}",
            timeout = 30
        )
        val out = mutableListOf<FeedEpisode>()
        batch.forEachIndexed { index, node ->
            val item = parseFeedEpisode(node, index) ?: return@forEachIndexed
            if (seen.add(item.guid)) out.add(item)
        }
        return out
    }

    /**
     * Feed equivalent of qwerty's `fetchFeedSeries`: full episodes are grouped
     * by season, specials/LIS and clips are split into separate seasons, and
     * the order is newest-first for programs and chronological for scripted shows.
     */
    private suspend fun fetchSeriesEpisodes(
        seriesId: String,
        newestFirst: Boolean
    ): SeriesFeed? {
        val seen = mutableSetOf<String>()
        // Programs publish several episodes per day: read the newest full
        // episodes first so the cap keeps recent editions (and their specials)
        // instead of the oldest ones. Scripted shows stay chronological.
        val fullSort = if (newestFirst) {
            ":publishInfo_lastPublished|desc,tvSeasonEpisodeNumber|desc"
        } else {
            ":publishInfo_lastPublished|asc,tvSeasonEpisodeNumber|asc"
        }
        var full = fetchEditorial(
            seriesId, "Full Episode",
            fullSort,
            FULL_EPISODE_LIMIT, seen
        )
        var clips = if (MediasetSettings.showClips) {
            fetchEditorial(
                seriesId, "Clip",
                ":publishInfo_lastPublished|desc",
                CLIP_LIMIT, seen
            )
        } else {
            emptyList()
        }

        if (full.isEmpty() && clips.isEmpty()) {
            val all = fetchUnfiltered(seriesId, seen)
            val fullFromAll = all.filter { !it.isClip }.toMutableList()
            val clipsFromAll = if (MediasetSettings.showClips) all.filter { it.isClip } else emptyList()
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
                episodes.add(newEpisode(videoUrlForGuid(item.guid), {
                    this.name = episodeLabel(item)
                    this.season = season
                    this.episode = index + 1
                    this.date = item.published.takeIf { it > 0L }
                    this.description = item.description
                }, fix = false))
            }
        }

        for (seasonNumber in seasonNumbers) {
            val items = grouped[seasonNumber].orEmpty()
            val chrono = items.sortedWith(asc)
            val years = chrono.mapNotNull {
                yearInRome(it.published).takeIf { year -> year > 0 }
            }
            val yearLabel = when {
                years.isEmpty() -> ""
                years.first() == years.last() -> "${years.first()}"
                else -> "${years.first()}/${years.last()}"
            }
            val rawName = chrono.firstOrNull { it.seasonTitle.isNotBlank() }
                ?.seasonTitle.orEmpty()
            val extra = when {
                rawName.contains("aut", true) -> "Autunno"
                rawName.contains("estate", true) -> "Estate"
                else -> ""
            }
            val label = buildString {
                append("Stagione ").append(seasonNumber)
                val info = listOf(extra, yearLabel)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                if (info.isNotBlank()) append(" (").append(info).append(')')
            }
            seasons.add(SeasonData(seasonNumber, label))
            val sorted = if (newestFirst) items.sortedWith(desc) else chrono
            sorted.forEachIndexed { index, item ->
                episodes.add(newEpisode(videoUrlForGuid(item.guid), {
                    this.name = episodeLabel(item)
                    this.season = seasonNumber
                    this.episode = index + 1
                    this.date = item.published.takeIf { it > 0L }
                    this.description = item.description
                }, fix = false))
            }
        }

        // Full episodes that are not regular editions stay reachable from the
        // same series card, outside the "clips" toggle.
        emitExtra("Speciali", specials)
        emitExtra("LIS", lis)

        // Clips and services are split by sub-brand; unknown ones keep the
        // historical single season.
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
        return listOf(date, duration, title)
            .filter { it.isNotBlank() }
            .joinToString(" ")
    }

    private fun formatDurationShort(seconds: Int): String {
        if (seconds <= 0) return ""
        val mins = ((seconds + 30) / 60).coerceAtLeast(1)
        return if (mins >= 60) {
            "${mins / 60}h${(mins % 60).toString().padStart(2, '0')}m"
        } else {
            "${mins}m"
        }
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
        val meta = try {
            fetchSeriesMeta(ref.seriesId)
        } catch (e: Exception) {
            null
        }
        val pageUrl = meta?.pageUrl?.takeIf { it.isNotBlank() } ?: url
        val newestFirst = !isScriptedSeries(pageUrl)
        val feed = try {
            fetchSeriesEpisodes(ref.seriesId, newestFirst)
        } catch (e: Exception) {
            null
        }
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

    // ------------------------------------------------------------ anonymous token

    @Volatile
    private var beToken: String? = null

    @Volatile
    private var beTokenAt: Long = 0L

    private fun apiHeaders(token: String? = null): Map<String, String> = buildMap {
        put("User-Agent", UA_PC)
        put("Accept", "application/json, text/plain, */*")
        put("Origin", site)
        put("Referer", "$site/")
        if (token != null) put("Authorization", "Bearer $token")
    }

    private suspend fun anonymousToken(): String? {
        val now = System.currentTimeMillis()
        val cached = beToken
        if (cached != null && now - beTokenAt < TOKEN_TTL_MS) return cached
        val body = json.writeValueAsString(
            mapOf("client_id" to "client_id", "appName" to "embed//mediasetplay-embed")
        )
        val text = try {
            net.post(
                "$api/idm/anonymous/login/v2.0",
                headers = apiHeaders() + ("Content-Type" to "application/json"),
                data = null,
                requestBody = body.toRequestBody("application/json".toMediaTypeOrNull()),
                timeout = 25
            ).text
        } catch (e: Exception) {
            return cached
        }
        val fresh = runCatching {
            json.readTree(text).path("response").path("beToken").asText("")
        }.getOrDefault("")
        if (fresh.isNotBlank()) {
            beToken = fresh
            beTokenAt = now
        }
        return fresh.ifBlank { cached }
    }

    // ------------------------------------------------------------ playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return when (val ref = parseNative(data)) {
            is NativeRef.Live -> resolveLive(ref.code, subtitleCallback, callback)
            is NativeRef.Video -> playVod(ref.guid, subtitleCallback, callback)
            is NativeRef.Series -> false
            is NativeRef.Witty -> false
            null -> {
                val guid = Regex("^[A-Za-z][0-9A-Za-z]{7,}$").find(data.trim())?.value
                if (guid != null) playVod(guid, subtitleCallback, callback)
                else super.loadLinks(data, isCasting, subtitleCallback, callback)
            }
        }
    }

    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val titles = listOf(meta.title, meta.originalTitle)
            .filter { it.isNotBlank() }
            .distinct()
        for (title in titles) {
            val entries = feedQuery("range=1-20&q=${enc(title)}", timeout = 25, fields = cardFields)
            if (entries.isEmpty()) continue
            if (ref.isTv) {
                val series = bestSeries(entries, title)
                if (series != null) {
                    val episodes = fetchSeries(series.substringAfterLast('/'))
                    val numbered = episodes.any {
                        it.path("plprogram\$tvSeasonEpisodeNumber").asInt(0) > 0
                    }
                    val target = episodes.firstOrNull { ep ->
                        ep.path("plprogram\$tvSeasonNumber").asInt(-1) == ref.season &&
                            ep.path("plprogram\$tvSeasonEpisodeNumber").asInt(-1) == ref.episode
                    } ?: episodes.firstOrNull().takeIf { !numbered }
                    val guid = target?.let { guidOf(it) }.orEmpty()
                    if (guid.isNotBlank()) return playVod(guid, subtitleCallback, callback)
                }
            } else {
                val movie = bestMovie(entries, title)
                val guid = movie?.let { guidOf(it) }.orEmpty()
                if (guid.isNotBlank()) return playVod(guid, subtitleCallback, callback)
            }
        }
        return false
    }

    private fun bestSeries(entries: List<JsonNode>, title: String): String? {
        val wanted = normalizeTitle(title)
        val candidates = entries.filter {
            seriesSuffix(it).isNotBlank() && isWantedProgram(it) && isPlayable(it) &&
                !isTrailer(it)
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
            seriesSuffix(it).isBlank() && isWantedProgram(it) && isPlayable(it) &&
                !isTrailer(it)
        }
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { node ->
            val value = normalizeTitle(
                node.path("title").asText("").ifBlank { brandTitleOf(node) }
            )
            value.isNotBlank() && (value == wanted || value.contains(wanted) || wanted.contains(value))
        }
    }

    private suspend fun playVod(
        guid: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val account = MediasetAuth.refreshIfNeeded()
        if (account.isNotBlank()) {
            if (playVodWithToken(guid, account, subtitleCallback, callback)) return true
            println("Mediaset: token account non valido o contenuto non abilitato, provo anonimo")
        }
        val anonymous = anonymousToken() ?: return false
        return playVodWithToken(guid, anonymous, subtitleCallback, callback)
    }

    private suspend fun playVodWithToken(
        guid: String,
        authToken: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val request = json.writeValueAsString(mapOf("contentId" to guid, "streamType" to "VOD"))
        val check = try {
            net.post(
                "$api/playback/check/v2.0",
                headers = apiHeaders(authToken) + ("Content-Type" to "application/json"),
                data = null,
                requestBody = request.toRequestBody("application/json".toMediaTypeOrNull()),
                timeout = 30
            ).text
        } catch (e: Exception) {
            return false
        }

        val selector = runCatching {
            json.readTree(check).path("response").path("mediaSelector")
        }.getOrNull() ?: return false
        // Newer answers use a generic SMIL gate in `url` and the real media
        // link in `publicUrl`; older answers only carry the specific link.
        val media = selector.path("publicUrl").asText("").trim()
            .ifBlank {
                selector.path("trackingMediaRequest").asText("").trim()
                    .substringBefore('?')
            }
            .ifBlank { selector.path("url").asText("").trim() }
        if (media.isBlank()) {
            println("Mediaset: playback/check senza mediaSelector per $guid")
            return false
        }

        val smilUrl = "$media?auto=true&balance=true&format=SMIL&formats=MPEG-DASH,MPEG4,M3U" +
            "&tracking=true&assetTypes=${enc(assetTypes)}&auth=${enc(authToken)}"
        val smil = fetchSmil(smilUrl) ?: run {
            println("Mediaset: SMIL non raggiungibile per $guid")
            return false
        }

        val tracking = Regex("<param\\s+name=\"trackingData\"\\s+value=\"([^\"]*)\"")
            .find(smil)?.groupValues?.get(1).orEmpty()
        val pid = Regex("(?:^|\\|)pid=([^|]+)").find(tracking)?.groupValues?.get(1)?.trim()
        val aid = Regex("(?:^|\\|)aid=([^|]+)").find(tracking)?.groupValues?.get(1)?.trim()

        val rawMpd = Regex("<video\\s+src=\"([^\"]+_wv_[^\"]*\\.mpd[^\"]*)\"").find(smil)
            ?.groupValues?.get(1)
            ?: Regex("<video\\s+src=\"([^\"]+\\.mpd[^\"]*)\"").find(smil)
                ?.groupValues?.get(1)
            ?: run {
                println("Mediaset: nessun MPD nella SMIL per $guid")
                return false
            }
        // Some selectors only authorize SD/HR while the CDN publishes the same
        // CENC asset at HD: upgrade when the content keys match.
        val (mpd, mpdText) = bestDash(rawMpd)
        val widevine = widevineOf(mpd, mpdText)

        addSubtitles(smil, subtitleCallback)

        if (!widevine) {
            // Some on demand assets are clear (dashrcclean / *_no_mpl.mpd):
            // no license is needed and even stable players can play them.
            callback(
                newExtractorLink(
                    source = name,
                    name = "$name · DASH",
                    url = mpd,
                    type = ExtractorLinkType.DASH
                ) {
                    this.referer = "$site/"
                    this.headers = cdnHeaders
                    this.quality = qualityOfDash(mpd, mpdText)
                }
            )
            return true
        }

        if (pid.isNullOrBlank() || aid.isNullOrBlank()) return false

        val license = "$licenseUrl?releasePid=${enc(pid)}" +
            "&account=${enc("http://access.auth.theplatform.com/data/Account/$aid")}" +
            "&schema=1.0&token=${enc(authToken)}"

        callback(
            newDrmExtractorLink(
                source = name,
                name = "$name · DASH 🔐",
                url = mpd,
                type = ExtractorLinkType.DASH,
                uuid = WIDEVINE_DRM_UUID
            ) {
                this.licenseUrl = license
                this.referer = "$site/"
                this.headers = cdnHeaders
                this.quality = qualityOfDash(mpd, mpdText)
            }
        )
        return true
    }

    /**
     * The selector sometimes only authorizes SD/HR, while the CDN publishes the
     * very same CENC asset at HD. Try the higher resolutions, but keep the
     * authorized `releasePid`: the upgrade is only safe when the content keys
     * (KIDs) match, otherwise the license would be issued for another asset.
     */
    private suspend fun bestDash(url: String): Pair<String, String?> {
        val match = DASH_RES_REGEX.find(url) ?: return url to fetchMpd(url)
        val prefix = match.groupValues[1]
        val current = match.groupValues[2].lowercase()
        val suffix = match.groupValues[3]
        val original = fetchMpd(url)
        for (resolution in DASH_PRIORITY) {
            if (resolution == current) break
            val candidate = "$prefix$resolution$suffix"
            val text = fetchMpd(candidate) ?: continue
            if (text.contains("GEOLOCK", true)) continue
            if (original != null && !kidsCompatible(original, text)) continue
            return candidate to text
        }
        return url to original
    }

    private suspend fun fetchMpd(url: String): String? = try {
        val response = net.get(url, headers = cdnHeaders, timeout = 15)
        if (response.code in 200..299 && response.text.contains("<MPD", true)) response.text else null
    } catch (e: Exception) {
        null
    }

    private fun kidsOf(mpd: String): Set<String> =
        MPD_KID_REGEX.findAll(mpd)
            .map { it.groupValues[1].replace("-", "").lowercase() }
            .toSet()

    private fun kidsCompatible(original: String, upgraded: String): Boolean {
        val a = kidsOf(original)
        val b = kidsOf(upgraded)
        if (a.isEmpty() || b.isEmpty()) return true
        return b.any { it in a }
    }

    private fun widevineOf(url: String, mpdText: String?): Boolean {
        if (url.contains("_wv_", true)) return true
        val text = mpdText ?: return false
        val widevine = text.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", true)
        if (widevine) return true
        val clearKey = text.contains("e2719d58-a985-b3c9-781a-b030af78d30e", true)
        return !clearKey && text.contains("<ContentProtection", true)
    }

    private fun qualityOfDash(url: String, mpdText: String? = null): Int {
        val height = mpdText?.let { text ->
            MPD_HEIGHT_REGEX.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
        } ?: 0
        if (height > 0) return when {
            height >= 1080 -> 1080
            height >= 720 -> 720
            height >= 480 -> 480
            else -> 360
        }
        return when {
            url.contains("manifest_hd", true) || url.contains("_hd_", true) -> 1080
            url.contains("manifest_hr", true) || url.contains("_hr_", true) -> 720
            url.contains("manifest_sd", true) || url.contains("_sd_", true) -> 480
            else -> 0
        }
    }

    private fun addSubtitles(smil: String, callback: (SubtitleFile) -> Unit) {
        val seen = mutableSetOf<String>()
        for (tag in Regex("<textstream\\s+([^>]+?)/?>").findAll(smil)) {
            val attrs = tag.groupValues[1]
            val url = Regex("src=\"([^\"]+)\"").find(attrs)?.groupValues?.get(1) ?: continue
            if (!url.endsWith(".srt", true)) continue
            if (!seen.add(url)) continue
            val lang = Regex("(?:xml:)?lang=\"([^\"]*)\"").find(attrs)
                ?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: "it"
            callback(SubtitleFile(lang, url))
        }
    }

    // ------------------------------------------------------------ live playback

    private suspend fun fetchNowNext(code: String): JsonNode? {
        val url = "$api/alive/nownext/v1.0?channelId=${enc(code)}"
        return try {
            json.readTree(net.get(url, headers = apiHeaders(), timeout = 20).text)
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun resolveLive(
        code: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val channel = channelOf(code) ?: run {
            println("Mediaset live: canale sconosciuto $code")
            return false
        }
        val response = fetchNowNext(code) ?: run {
            println("Mediaset live: now/next non disponibile per $code")
            return false
        }
        val stations = response.path("response").path("stations")
        val station = if (stations.isObject) {
            stations.fields().asSequence().map { it.value }.firstOrNull()
        } else {
            null
        } ?: run {
            println("Mediaset live: nessuna stazione per $code")
            return false
        }

        var clearMpd = ""
        var clearHd = ""
        val tuning = station.path("tuningInstruction")
            .path("urn:theplatform:tv:location:any")
        if (tuning.isArray) {
            for (entry in tuning) {
                if (entry.path("protectionScheme").asText("").isNotBlank()) continue
                val link = entry.path("publicUrls").firstOrNull()?.asText("").orEmpty()
                if (link.isBlank()) continue
                val smil = fetchSmil("$link?formats=MPEG-DASH&format=SMIL") ?: continue
                val candidate = Regex("<video\\s+src=\"([^\"]+\\.mpd[^\"]*)\"")
                    .find(smil)?.groupValues?.get(1) ?: continue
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
            val mediaPid = station.path("mediaPid")
                .path("urn:theplatform:tv:location:any").asText("").trim()
            if (mediaPid.isNotBlank()) {
                val link = "https://link.api.eu.theplatform.com/s/PR1GhC/$mediaPid"
                val smil = fetchSmil("$link?formats=MPEG-DASH&format=SMIL")
                clearMpd = smil?.let {
                    Regex("<video\\s+src=\"([^\"]+\\.mpd[^\"]*)\"")
                        .find(it)?.groupValues?.get(1)
                }.orEmpty()
            }
        }
        if (clearMpd.isBlank()) {
            println("Mediaset live: nessun flusso clear per $code")
            return false
        }

        val manifest = try {
            net.get(clearMpd, headers = cdnHeaders, timeout = 20)
        } catch (e: Exception) {
            return false
        }
        // NiceHttp's cookie parser splits on '=' and would truncate the token
        // (the value itself contains '='). The CDN also returns the full token
        // in the plain `hdntl` response header, so prefer that one.
        val cookie = manifest.headers["hdntl"]?.trim()?.takeIf { it.isNotBlank() }
            ?: manifest.headers.values("Set-Cookie").firstNotNullOfOrNull { header ->
                Regex("(?:^|;\\s*)hdntl=([^;]+)").find(header)
                    ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
            }
            ?: manifest.cookies["hdntl"]?.trim()?.takeIf { it.length > 20 }
        if (cookie.isNullOrBlank()) {
            println("Mediaset live: cookie hdntl assente per $code")
            return false
        }

        val headers = cdnHeaders + mapOf("Cookie" to "hdntl=$cookie")
        val quality = when {
            clearMpd.contains("manifest_hd", true) -> 1080
            clearMpd.contains("manifest_hr", true) -> 720
            clearMpd.contains("manifest_sd", true) -> 480
            else -> 0
        }
        callback(
            newExtractorLink(
                source = name,
                name = "${channel.label} · Diretta 🔴",
                url = clearMpd,
                type = ExtractorLinkType.DASH
            ) {
                // Clear stream: no DRM, the player just reads the signed DASH.
                this.referer = "$site/"
                this.headers = headers
                this.quality = quality
            }
        )
        return true
    }

    private suspend fun fetchSmil(url: String): String? = try {
        net.get(url, headers = cdnHeaders, timeout = 25).text
    } catch (e: Exception) {
        null
    }

    companion object {
        /** Stable hub key for a Mediaset row name, e.g. "Dirette TV" -> dirette_tv. */
        fun rowKey(name: String): String =
            name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

        private const val TOKEN_TTL_MS = 45 * 60_000L
        const val ROW_LIMIT = 30
        const val CINEMA_LIMIT = 78
        const val SECTION_TTL_MS = 6 * 60 * 60_000L
        const val WITTY_TTL_MS = 30 * 60_000L
        const val FEED_PAGE_SIZE = 500
        const val FULL_EPISODE_LIMIT = 5000
        const val CLIP_LIMIT = 3000
        const val UNFILTERED_LIMIT = 1000
        val SERIES_ID_SUFFIX = Regex("(?:^|_)(SE\\d{6,})$", RegexOption.IGNORE_CASE)
        val CLIP_GUID_SUFFIX = Regex("C\\d{2}$")
        val DASH_PRIORITY = listOf("hd", "hr", "sd")
        val DASH_RES_REGEX = Regex("^(https?://.*/)(hd|hr|sd)(_(?:wv|no)_mpl\\.mpd.*)$")
        val MPD_KID_REGEX = Regex("default_KID=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
        val MPD_HEIGHT_REGEX = Regex("\\bheight=\"(\\d+)\"", RegexOption.IGNORE_CASE)
        val WITTY_MONTHS = mapOf(
            "gennaio" to 1, "febbraio" to 2, "marzo" to 3, "aprile" to 4,
            "maggio" to 5, "giugno" to 6, "luglio" to 7, "agosto" to 8,
            "settembre" to 9, "ottobre" to 10, "novembre" to 11, "dicembre" to 12
        )
    }
}

private fun channelLogo(file: String) =
    "https://static2.mediasetplay.mediaset.it/Mediaset_Italia_Production_-_Main/$file.png"
