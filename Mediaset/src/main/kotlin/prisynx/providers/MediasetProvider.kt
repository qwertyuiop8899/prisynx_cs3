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
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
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
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Mediaset Infinity & WittyTV provider.
 *
 * Dual catalogue:
 *  - Inherits [TmdbProvider] so TMDB movies/series resolve against Mediaset via [resolve].
 *  - Exposes its own native catalogue ([catalogueRows] / [searchNative]) for programs,
 *    clips, movies and live channels not on TMDB (e.g. Le Iene, Uomini e Donne).
 *
 * Playback supports:
 *  - Clear HLS / DASH streams without DRM (clips/services).
 *  - Native Android Widevine CENC DASH via [WIDEVINE_DRM_UUID].
 *  - Optional EasyProxy fallback (pywidevine + clearkey server-side decryption).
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
        val logo: String? = null
    ) {
        val url: String get() = "$MEDIASET_ORIGIN/diretta/${slug}_c$code"
    }

    private data class CatalogEntry(
        val title: String,
        val url: String,
        val isSeries: Boolean,
        val poster: String? = null,
        val section: String = ""
    )

    private data class AuthSession(
        val bearer: String,
        val headers: Map<String, String>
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

    private var indexCache: List<CatalogEntry> = emptyList()
    private var indexCachedAt: Long = 0L

    private var rowsCache: List<HomePageList> = emptyList()
    private var rowsCachedAt: Long = 0L

    private val posterCache = ConcurrentHashMap<String, String>()
    private val titleCache = ConcurrentHashMap<String, String>()

    fun ownsUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.contains("mediaset:", ignoreCase = true)) return true
        val host = runCatching { URI(trimmed).host?.lowercase() }.getOrNull().orEmpty()
        return host == "mediasetinfinity.mediaset.it" ||
            host == "www.mediasetinfinity.mediaset.it" ||
            host == "wittytv.it" ||
            host == "www.wittytv.it"
    }

    private fun originFor(url: String): String {
        val host = runCatching { URI(url.trim()).host?.lowercase() }.getOrNull().orEmpty()
        return if (host.endsWith("wittytv.it")) WITTY_ORIGIN else MEDIASET_ORIGIN
    }

    private fun webHeaders(origin: String = MEDIASET_ORIGIN): Map<String, String> = mapOf(
        "User-Agent" to UA_PC,
        "Referer" to "$origin/",
        "Origin" to origin
    )

    private suspend fun getHtml(url: String, origin: String = originFor(url)): String? = try {
        net.get(url, headers = mapOf("User-Agent" to UA_PC, "Referer" to "$origin/"), timeout = 25).textLarge
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------ catalog & index

    internal fun extractNextPayload(htmlText: String): String {
        val sb = StringBuilder()
        val marker = "self.__next_f.push("
        var pos = 0
        while (true) {
            val start = htmlText.indexOf(marker, pos)
            if (start < 0) break
            val argStart = start + marker.length
            val qStart = htmlText.indexOf('"', argStart)
            if (qStart < 0 || qStart - argStart > 16) {
                pos = argStart
                continue
            }
            var i = qStart + 1
            var escaped = false
            while (i < htmlText.length) {
                val c = htmlText[i]
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    break
                }
                i++
            }
            if (i >= htmlText.length) break
            val strLiteral = htmlText.substring(qStart, i + 1)
            val decoded = runCatching { json.readTree(strLiteral).asText("") }.getOrNull()
            if (!decoded.isNullOrBlank()) {
                sb.append(decoded)
            }
            pos = i + 1
        }
        return sb.toString()
    }

    private fun pickCardPoster(a: Element): String? {
        val srcSet = a.selectFirst("picture source[srcset], picture source[srcSet], img[srcset]")
            ?.let { it.attr("srcset").ifBlank { it.attr("srcSet") } }
            .orEmpty()
        if (srcSet.isNotBlank()) {
            val best = srcSet.split(',')
                .map { it.trim().substringBefore(' ') }
                .lastOrNull { it.startsWith("http") }
            if (!best.isNullOrBlank()) return best
        }
        val img = a.selectFirst("img") ?: return null
        return img.attr("src").takeIf { it.startsWith("http") }
            ?: img.attr("data-src").takeIf { it.startsWith("http") }
    }

    private fun parseSectionCards(htmlText: String, section: String): List<CatalogEntry> {
        val compact = HTML_BLOAT_REGEX.replace(htmlText, "")
        val doc = Jsoup.parse(compact, MEDIASET_ORIGIN)
        val merged = LinkedHashMap<String, CatalogEntry>()

        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            if (!href.startsWith("/")) continue
            val isSe = SE_ID_REGEX.containsMatchIn(href)
            val isFilm = (href.startsWith("/movie/") || href.startsWith("/video/")) && GUID_REGEX.containsMatchIn(href)
            if (!isSe && !isFilm) continue

            val fullUrl = MEDIASET_ORIGIN + href.substringBefore('?').substringBefore('#')
            val poster = pickCardPoster(a)
            val imgEl = a.selectFirst("img")
            val rawTitle = a.attr("title").ifBlank {
                imgEl?.attr("alt").orEmpty().ifBlank { a.text().trim() }
            }
            val cleanTitle = cleanCardTitle(rawTitle)
            val prev = merged[fullUrl]
            val finalPoster = prev?.poster ?: poster
            val finalTitle = when {
                prev == null -> cleanTitle.ifBlank { titleFromSlug(href) }
                isGenericCtaTitle(prev.title) && cleanTitle.isNotBlank() && !isGenericCtaTitle(cleanTitle) -> cleanTitle
                prev.poster == null && poster != null && cleanTitle.isNotBlank() -> cleanTitle
                else -> prev.title
            }
            if (finalTitle.isBlank()) continue

            finalPoster?.let { posterCache[fullUrl] = it }
            merged[fullUrl] = CatalogEntry(
                title = finalTitle,
                url = fullUrl,
                isSeries = isSe,
                poster = finalPoster,
                section = section
            )
        }
        return merged.values.toList()
    }

    private fun isGenericCtaTitle(title: String): Boolean {
        val low = title.trim().lowercase()
        return low.isBlank() || low == "guarda" || low == "scopri" || low == "scopri di più" || low == "play"
    }

    private fun parseWittyCards(htmlText: String): List<CatalogEntry> {
        val doc = Jsoup.parse(htmlText, WITTY_ORIGIN)
        val labelByUrl = LinkedHashMap<String, String>()
        val merged = LinkedHashMap<String, CatalogEntry>()

        // 1. Collect human titles from header/menu (<span class="label">...</span>)
        for (a in doc.select("a[href]")) {
            val href = absUrl(a.attr("href"), WITTY_ORIGIN)
            if (!href.startsWith(WITTY_ORIGIN)) continue
            val path = runCatching { URI(href).path.trim('/') }.getOrNull().orEmpty()
            val segs = path.split('/').filter { it.isNotBlank() }
            if (segs.size != 1 || segs[0] in WITTY_SKIP_PATHS || path.contains('.')) continue
            val normUrl = "$WITTY_ORIGIN/${segs[0]}/"
            val labelText = a.selectFirst("span.label")?.text()?.trim()
                ?: a.attr("title").trim().ifBlank { a.text().trim() }
            val clean = cleanCardTitle(labelText)
            if (clean.length >= 2 && !labelByUrl.containsKey(normUrl)) {
                labelByUrl[normUrl] = clean
            }
        }

        // 2. Collect real show cards that carry a program poster (.poster-program-image img)
        for (a in doc.select("a[href]")) {
            val href = absUrl(a.attr("href"), WITTY_ORIGIN)
            if (!href.startsWith(WITTY_ORIGIN)) continue
            val path = runCatching { URI(href).path.trim('/') }.getOrNull().orEmpty()
            if (path.isBlank() || path.contains('.')) continue
            val segs = path.split('/').filter { it.isNotBlank() }
            if (segs.size != 1 || segs[0] in WITTY_SKIP_PATHS) continue
            val normUrl = "$WITTY_ORIGIN/${segs[0]}/"

            val gridImg = a.selectFirst("div.poster-program-image img, div.poster-program-image")
            val poster = gridImg?.let {
                val el = if (it.tagName() == "img") it else it.selectFirst("img")
                el?.attr("src")?.takeIf { s -> s.startsWith("http") }
                    ?: el?.attr("data-src")?.takeIf { s -> s.startsWith("http") }
            } ?: pickCardPoster(a)
            if (gridImg == null && poster == null) continue

            val imgEl = a.selectFirst("img")
            val candidateTitle = cleanCardTitle(
                labelByUrl[normUrl]
                    ?: a.attr("title").ifBlank { imgEl?.attr("alt").orEmpty() }.ifBlank { titleFromSlug(segs[0]) }
            ).ifBlank { titleFromSlug(segs[0]) }
            val prev = merged[normUrl]
            val finalPoster = prev?.poster ?: poster
            val finalTitle = if (prev != null && prev.title.length >= candidateTitle.length) prev.title else candidateTitle
            finalPoster?.let { posterCache[normUrl] = it }
            merged[normUrl] = CatalogEntry(
                title = finalTitle,
                url = normUrl,
                isSeries = true,
                poster = finalPoster,
                section = "WittyTV"
            )
        }
        return merged.values.toList()
    }

    private fun cleanCardTitle(raw: String): String =
        Parser.unescapeEntities(raw, false).replace(Regex("\\s+"), " ").trim().take(120)

    internal fun titleFromSlug(path: String): String {
        val noExt = path.trimEnd('/').substringAfterLast('/')
        val base = if (GUID_REGEX.matches(noExt)) {
            path.trimEnd('/').substringBeforeLast('/').substringAfterLast('/')
        } else {
            noExt.substringBefore("_SE").substringBefore("_F")
        }
        return base.replace('-', ' ').trim().split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ") { w ->
            w.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }

    private suspend fun buildIndex(force: Boolean = false): List<CatalogEntry> {
        val now = System.currentTimeMillis()
        if (!force && indexCache.isNotEmpty() && now - indexCachedAt < INDEX_TTL_MS) return indexCache

        val merged = LinkedHashMap<String, CatalogEntry>()
        fun addAll(items: List<CatalogEntry>) {
            for (item in items) {
                val existing = merged[item.url]
                if (existing == null || (existing.poster == null && item.poster != null)) {
                    merged[item.url] = item
                }
            }
        }

        coroutineScope {
            val ptvUrls = listOf(
                "$MEDIASET_ORIGIN/programmitv",
                "$MEDIASET_ORIGIN/browse/prima-serata_e5db2faff1de1c4001a7d05b7",
                "$MEDIASET_ORIGIN/browse/daytime_e5db2fbb8a0e845001c3dc88a",
                "$MEDIASET_ORIGIN/browse/i-programmi-e-le-serie-tv-del-momento_e5bd980f11de1c4001911d7d4"
            )
            val ficUrls = listOf(
                "$MEDIASET_ORIGIN/fiction",
                "$MEDIASET_ORIGIN/browse/le-fiction-da-rivedere_e6347e37929fbc80017497878"
            )
            val gate = Semaphore(2)
            val ptvJobs = ptvUrls.map { u -> async { gate.withPermit { getHtml(u)?.let { parseSectionCards(it, "Programmi TV") }.orEmpty() } } }
            val ficJobs = ficUrls.map { u -> async { gate.withPermit { getHtml(u)?.let { parseSectionCards(it, "Fiction e Serie TV") }.orEmpty() } } }
            val cinJob = async { gate.withPermit { getHtml("$MEDIASET_ORIGIN/cinema")?.let { parseSectionCards(it, "Cinema") }.orEmpty() } }
            val docJob = async { gate.withPermit { getHtml("$MEDIASET_ORIGIN/documentari")?.let { parseSectionCards(it, "Documentari") }.orEmpty() } }
            val kidJob = async { gate.withPermit { getHtml("$MEDIASET_ORIGIN/kids")?.let { parseSectionCards(it, "Kids") }.orEmpty() } }
            val wittyJob = async {
                if (!MediasetSettings.showWitty) emptyList()
                else gate.withPermit { getHtml("$WITTY_ORIGIN/", WITTY_ORIGIN)?.let { parseWittyCards(it) }.orEmpty() }
            }
            val sitemapJob = async {
                val xml = gate.withPermit { getHtml("$MEDIASET_ORIGIN/sitemapSeries_0.xml") } ?: return@async emptyList()
                LOC_REGEX.findAll(xml).mapNotNull { m ->
                    val loc = m.groupValues[1].trim()
                    if (!SE_ID_REGEX.containsMatchIn(loc)) return@mapNotNull null
                    CatalogEntry(
                        title = titleCache[loc] ?: titleFromSlug(loc),
                        url = loc,
                        isSeries = true,
                        poster = posterCache[loc],
                        section = "Catalogo Mediaset"
                    )
                }.toList()
            }

            for (j in ptvJobs) addAll(j.await())
            for (j in ficJobs) addAll(j.await())
            addAll(cinJob.await())
            addAll(docJob.await())
            addAll(kidJob.await())
            addAll(wittyJob.await())
            addAll(sitemapJob.await())
        }

        val list = merged.values.toList()
        if (list.isNotEmpty()) {
            indexCache = list
            indexCachedAt = now
        }
        return list.ifEmpty { indexCache }
    }

    private fun entryToCard(entry: CatalogEntry, labelSuffix: String = ""): SearchResponse {
        val displayTitle = if (labelSuffix.isNotBlank()) "${entry.title} $labelSuffix" else entry.title
        return if (entry.isSeries) {
            newTvSeriesSearchResponse(displayTitle, entry.url, TvType.TvSeries, fix = false) {
                posterUrl = entry.poster
            }
        } else {
            newMovieSearchResponse(displayTitle, entry.url, TvType.Movie, fix = false) {
                posterUrl = entry.poster
            }
        }
    }

    suspend fun catalogueRows(): List<HomePageList> {
        val now = System.currentTimeMillis()
        if (rowsCache.isNotEmpty() && now - rowsCachedAt < ROWS_TTL_MS) return rowsCache

        val entries = buildIndex()
        val rows = buildList {
            if (MediasetSettings.showLive) {
                val liveCards = liveChannels.map { ch ->
                    newLiveSearchResponse(ch.title, ch.url, TvType.Live, fix = false) {
                        posterUrl = ch.logo
                    }
                }
                add(HomePageList("Dirette TV", liveCards))
            }
            for (sec in listOf("Programmi TV", "Fiction e Serie TV", "Cinema", "Documentari", "Kids", "WittyTV")) {
                val cards = entries.filter { it.section == sec }.map { entryToCard(it) }
                if (cards.isNotEmpty()) add(HomePageList(sec, cards))
            }
        }
        if (rows.isNotEmpty()) {
            rowsCache = rows
            rowsCachedAt = now
        }
        return rows.ifEmpty { rowsCache }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val nativeRows = if (page <= 1) {
            catalogueRows().map { HomePageList("Mediaset · ${it.name}", it.list, it.isHorizontalImages) }
        } else emptyList()
        val tmdbRows = super.getMainPage(page, request)
        val combined = if (page <= 1) nativeRows + tmdbRows.items else tmdbRows.items
        return newHomePageResponse(combined, tmdbRows.hasNext)
    }

    // ------------------------------------------------------------ search

    private suspend fun enrichEntry(entry: CatalogEntry): CatalogEntry {
        val cachedPoster = entry.poster?.takeIf { it.isNotBlank() } ?: posterCache[entry.url]
        val cachedTitle = titleCache[entry.url]
        if (cachedPoster != null && cachedTitle != null) {
            return entry.copy(title = cachedTitle, poster = cachedPoster)
        }
        val html = withTimeoutOrNull(3_000L) { getHtml(entry.url, originFor(entry.url)) }
            ?: return entry.copy(title = cachedTitle ?: entry.title, poster = cachedPoster)
        val ogPoster = OG_IMAGE_REGEX.find(html)?.groupValues?.get(1)?.takeIf { it.startsWith("http") } ?: cachedPoster
        val ogTitle = OG_TITLE_REGEX.find(html)?.groupValues?.get(1)
            ?.let { Parser.unescapeEntities(it, false) }
            ?.substringBefore("|")?.trim()?.takeIf { it.length >= 2 }
        if (ogPoster != null) posterCache[entry.url] = ogPoster
        if (ogTitle != null) titleCache[entry.url] = ogTitle
        return entry.copy(title = ogTitle ?: cachedTitle ?: entry.title, poster = ogPoster)
    }

    suspend fun searchNative(query: String): List<SearchResponse> = coroutineScope {
        val q = normalizeTitle(query)
        if (q.isBlank()) return@coroutineScope emptyList()
        val qCompact = q.replace(" ", "")
        val tokens = q.split(' ').filter { it.isNotBlank() }
        val entries = buildIndex()

        val liveMatches = if (MediasetSettings.showLive) {
            liveChannels.filter { ch ->
                val norm = normalizeTitle(ch.title)
                tokens.all { norm.contains(it) }
            }.map { ch ->
                newLiveSearchResponse("${ch.title} [MS]", ch.url, TvType.Live, fix = false) {
                    posterUrl = ch.logo
                }
            }
        } else emptyList()

        val topMatches = entries.mapNotNull { entry ->
            val norm = normalizeTitle(entry.title)
            val normCompact = norm.replace(" ", "")
            val slugNorm = normalizeTitle(entry.url.substringAfterLast('/'))
            val baseScore = when {
                norm == q || normCompact == qCompact -> 100
                norm.startsWith(q) || normCompact.startsWith(qCompact) -> 80
                tokens.all { norm.contains(it) } -> 65
                tokens.all { slugNorm.contains(it) } -> 55
                else -> 0
            }
            if (baseScore == 0) return@mapNotNull null
            // Prefer Mediaset Infinity series (_SE...) over WittyTV highlights when both exist
            val bonus = if (entry.url.contains("_SE")) 30 else if (entry.isSeries) 10 else 0
            (baseScore + bonus) to entry
        }.sortedByDescending { it.first }
            .take(20)
            .map { it.second }

        val enriched = topMatches.mapIndexed { idx, entry ->
            async {
                if (idx < 8 && (entry.poster.isNullOrBlank() || !titleCache.containsKey(entry.url))) {
                    enrichEntry(entry)
                } else {
                    entry.copy(
                        title = titleCache[entry.url] ?: entry.title,
                        poster = entry.poster ?: posterCache[entry.url]
                    )
                }
            }
        }.awaitAll()

        // Deduplicate same normalized title: keep the higher-ranked (Mediaset _SE wins over WittyTV)
        val seenNames = mutableSetOf<String>()
        val unique = enriched.filter { seenNames.add(normalizeTitle(it.title) + ":" + it.isSeries) }

        liveMatches + unique.map { entryToCard(it, "[MS]") }
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        if (query.isBlank()) return@coroutineScope emptyList()
        val nativeJob = async { runCatching { searchNative(query) }.getOrDefault(emptyList()) }
        val tmdbJob = async { runCatching { super.search(query) }.getOrDefault(emptyList()) }
        nativeJob.await() + tmdbJob.await()
    }

    // ------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse {
        if (!ownsUrl(url)) return super.load(url)

        val liveMatch = LIVE_CODE_REGEX.find(url)
        if (liveMatch != null) {
            val code = liveMatch.groupValues[1].uppercase()
            val ch = liveChannels.firstOrNull { it.code == code }
            val title = ch?.title ?: "Diretta $code"
            return newLiveStreamLoadResponse(title, url, "mediaset:live:$code") {
                posterUrl = ch?.logo
            }
        }

        val origin = originFor(url)
        val htmlText = getHtml(url, origin)
            ?: throw ErrorLoadingException("Mediaset: impossibile caricare la pagina")

        if (origin == WITTY_ORIGIN) {
            return loadWittyPage(url, htmlText)
        }

        val doc = Jsoup.parse(htmlText, MEDIASET_ORIGIN)
        val ldJson = parseJsonLd(doc)
        val title = (ldJson?.path("name")?.asText("")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore("|")?.trim()
            ?: titleFromSlug(url)).let { Parser.unescapeEntities(it, false) }
        val poster = ldJson?.path("image")?.path("url")?.asText("")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        val description = (ldJson?.path("description")?.asText("")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.ifBlank { null })
            ?.let { Parser.unescapeEntities(it, false) }

        val seMatch = SE_ID_REGEX.find(url)
        val directGuid = GUID_REGEX.find(url)?.groupValues?.get(1)?.uppercase()
        if (directGuid != null && seMatch == null) {
            return newMovieLoadResponse(title, url, TvType.Movie, "mediaset:vod:$directGuid|$origin") {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = description
            }
        }

        if (seMatch != null) {
            val seId = seMatch.groupValues[1]
            val newestFirst = !isScriptedSeries(url)
            val feedRes = runCatching { fetchFeedSeries(seId, origin, newestFirst) }.getOrNull()
            if (feedRes != null && feedRes.first.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, feedRes.first) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = poster
                    this.plot = description
                    if (feedRes.second.isNotEmpty()) this.seasonNames = feedRes.second
                }
            }
        }

        val newestFirst = !isScriptedSeries(url)
        val rawFull = extractMediasetEpisodes(htmlText, seasonNumber = 1, includeClips = false, newestFirst = newestFirst)
        val subTabs = if (seMatch != null) {
            extractSeasonTabUrls(htmlText, seMatch.groupValues[1], url).take(4)
        } else emptyList()
        val extraSeasonEpisodes = if (subTabs.isNotEmpty()) {
            coroutineScope {
                subTabs.mapIndexed { idx, (subUrl, label) ->
                    val sNum = idx + 2
                    async {
                        val subHtml = withTimeoutOrNull(8_000L) { getHtml(subUrl, MEDIASET_ORIGIN) } ?: return@async null
                        val eps = extractMediasetEpisodes(subHtml, seasonNumber = sNum, includeClips = false, newestFirst = newestFirst)
                        if (eps.isEmpty()) null else Triple(sNum, label, eps)
                    }
                }.awaitAll().filterNotNull()
            }
        } else emptyList()

        // Use a positive season number for clips: CloudStream maps season == 0 to R.string.no_season
        // ("Nessuna stagione") and ignores SeasonData(0, "Clip e Servizi").
        val clipSeasonNum = (extraSeasonEpisodes.maxOfOrNull { it.first } ?: 1) + 1
        val currentClips = if (MediasetSettings.showClips) {
            extractMediasetEpisodes(
                htmlText,
                seasonNumber = clipSeasonNum,
                includeClips = true,
                newestFirst = true,
                clipSeasonNumber = clipSeasonNum
            ).filter { it.season == clipSeasonNum }
        } else emptyList()

        val seasonNamesList = mutableListOf<SeasonData>()
        val allEpisodes = mutableListOf<Episode>()
        if (rawFull.isNotEmpty()) {
            seasonNamesList.add(SeasonData(1, "Stagione Attuale"))
            allEpisodes.addAll(rawFull)
        }
        if (newestFirst && currentClips.isNotEmpty()) {
            seasonNamesList.add(SeasonData(clipSeasonNum, "Clip e Servizi"))
            allEpisodes.addAll(currentClips)
        }
        for ((sNum, sLabel, eps) in extraSeasonEpisodes) {
            seasonNamesList.add(SeasonData(sNum, sLabel))
            allEpisodes.addAll(eps)
        }
        if (!newestFirst && currentClips.isNotEmpty()) {
            seasonNamesList.add(SeasonData(clipSeasonNum, "Clip e Servizi"))
            allEpisodes.addAll(currentClips)
        }

        if (allEpisodes.isEmpty()) {
            val fallbackGuid = extractGuid(htmlText)
                ?: throw ErrorLoadingException("Mediaset: nessun video trovato per $title")
            return newMovieLoadResponse(title, url, TvType.Movie, "mediaset:vod:$fallbackGuid|$origin") {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = description
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, allEpisodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = description
            if (seasonNamesList.isNotEmpty()) this.seasonNames = seasonNamesList
        }
    }

    private fun parseJsonLd(doc: org.jsoup.nodes.Document): JsonNode? {
        for (script in doc.select("script[type=application/ld+json]")) {
            val node = runCatching { json.readTree(script.data()) }.getOrNull() ?: continue
            if (node.isObject && node.has("name")) return node
            if (node.isArray && node.size() > 0) return node.get(0)
        }
        return null
    }

    private fun readLastJsonString(text: String, key: String): String {
        val marker = "\"$key\":\""
        val idx = text.lastIndexOf(marker)
        if (idx < 0) return ""
        return readJsonStringAt(text, idx + marker.length)
    }

    private fun readFirstJsonString(text: String, key: String): String {
        val marker = "\"$key\":\""
        val idx = text.indexOf(marker)
        if (idx < 0) return ""
        return readJsonStringAt(text, idx + marker.length)
    }

    private fun readJsonStringAt(text: String, start: Int): String {
        val sb = StringBuilder()
        var i = start
        var escaped = false
        while (i < text.length && sb.length < 400) {
            val c = text[i]
            if (escaped) {
                when (c) {
                    '"', '\\', '/' -> sb.append(c)
                    'n', 'r', 't' -> sb.append(' ')
                    else -> sb.append(c)
                }
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                break
            } else {
                sb.append(c)
            }
            i++
        }
        return sb.toString().trim()
    }

    private fun readFirstJsonInt(text: String, key: String): Int {
        val marker = "\"$key\":"
        val idx = text.indexOf(marker)
        if (idx < 0) return 0
        var i = idx + marker.length
        while (i < text.length && text[i] == ' ') i++
        val start = i
        while (i < text.length && text[i].isDigit()) i++
        return if (i > start) text.substring(start, i).toIntOrNull() ?: 0 else 0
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

    private fun parseDurationText(raw: String): String {
        val s = raw.trim()
        val m = Regex("""(\d+)\s*MIN""", RegexOption.IGNORE_CASE).find(s)
        if (m != null) {
            val mins = m.groupValues[1].toIntOrNull() ?: 0
            if (mins > 0) return formatDurationShort(mins * 60)
        }
        return ""
    }

    private fun formatEpochDate(ms: Long): String {
        if (ms <= 0L) return ""
        return runCatching {
            SimpleDateFormat("dd/MM/yy", Locale.ITALY).apply {
                timeZone = TimeZone.getTimeZone("Europe/Rome")
            }.format(java.util.Date(ms))
        }.getOrDefault("")
    }

    private fun extractYearRome(ms: Long): Int {
        if (ms <= 0L) return 0
        return runCatching {
            SimpleDateFormat("yyyy", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("Europe/Rome")
            }.format(java.util.Date(ms)).toIntOrNull() ?: 0
        }.getOrDefault(0)
    }

    private fun parseIsoPublish(iso: String): Pair<Long, String> {
        val trimmed = iso.trim()
        if (trimmed.length < 10) return 0L to ""
        return runCatching {
            val cleaned = trimmed.replace(Regex("""\.\d+Z$"""), "Z")
            val parser = SimpleDateFormat(
                if (cleaned.endsWith("Z")) "yyyy-MM-dd'T'HH:mm:ss'Z'" else "yyyy-MM-dd'T'HH:mm:ss",
                Locale.US
            ).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val dt = parser.parse(cleaned.take(20)) ?: return@runCatching 0L to ""
            dt.time to formatEpochDate(dt.time)
        }.getOrDefault(0L to "")
    }

    private fun parseWittyTime(rawTime: String): Pair<Long, String> {
        val norm = Parser.unescapeEntities(rawTime, false)
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase()
        val m = Regex("""(\d{1,2})\s+([a-zàèéìòù]+)(?:\s+(\d{4}))?""").find(norm) ?: return 0L to ""
        val day = m.groupValues[1].toIntOrNull() ?: return 0L to ""
        val month = ITALIAN_MONTHS[m.groupValues[2]] ?: return 0L to ""
        val year = m.groupValues[3].toIntOrNull()
        val dd = day.toString().padStart(2, '0')
        val mm = month.toString().padStart(2, '0')
        if (year == null) return 0L to "$dd/$mm"
        val ms = runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("Europe/Rome")
            }.parse("$year-$mm-$dd")?.time ?: 0L
        }.getOrDefault(0L)
        return ms to "$dd/$mm/${(year % 100).toString().padStart(2, '0')}"
    }

    private fun formatEpisodeLabel(dateStr: String, durStr: String, rawTitle: String): String {
        val clean = Parser.unescapeEntities(rawTitle, false).replace(Regex("\\s+"), " ").trim()
        return listOf(dateStr, durStr, clean).filter { it.isNotBlank() }.joinToString(" ")
    }

    internal fun extractSeasonTabUrls(htmlText: String, seId: String, baseUrl: String): List<Pair<String, String>> {
        val currentNorm = baseUrl.substringBefore('?').substringBefore('#').trimEnd('/')
        val basePath = runCatching { URI(currentNorm).path.trim('/') }.getOrDefault("")
        val showPrefix = basePath.split('/').take(2).joinToString("/").substringBefore("_$seId")
        val out = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        val seenSt = mutableSetOf<String>()
        val pat = Regex("""(/(?:programmi-tv|fiction|documentari|kids|calcio-e-sport)/[^"'\s\\<>]+_${Regex.escape(seId)},(ST\d{12}))""")
        for (m in pat.findAll(htmlText)) {
            val path = m.groupValues[1]
            val stId = m.groupValues[2]
            if (path.contains(",sb")) continue
            val relSegs = path.trim('/').split('/')
            // Real season pages are /programmi-tv/<show>/<season>_SE...,ST... (3 segments, not 4-segment sub-tabs)
            if (relSegs.size != 3 || (showPrefix.isNotBlank() && !path.trim('/').startsWith("$showPrefix/"))) continue
            if (!seenSt.add(stId)) continue
            val full = (MEDIASET_ORIGIN + path).trimEnd('/')
            if (full == currentNorm || !seen.add(full)) continue
            val seg = relSegs[2].substringBefore("_$seId")
            val label = seg.replace('-', ' ')
                .replace(Regex("^(autunno|estate|primavera|inverno)(\\d{4})$", RegexOption.IGNORE_CASE)) {
                    "${it.groupValues[1].replaceFirstChar { c -> c.titlecase() }} ${it.groupValues[2]}"
                }
                .replace(Regex("^(\\d{4})(\\d{4})$")) { "${it.groupValues[1]}/${it.groupValues[2]}" }
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            out.add(full to label)
        }
        return out
    }

    private data class FeedItem(
        val guid: String,
        val title: String,
        val seasonNum: Int,
        val seasonTitle: String,
        val epNum: Int,
        val publishMs: Long,
        val dateStr: String,
        val durStr: String,
        val description: String?,
        val isClip: Boolean,
        val origIdx: Int
    )

    private fun isScriptedSeries(url: String): Boolean =
        url.contains("/fiction/", ignoreCase = true) ||
            url.contains("/serie-tv/", ignoreCase = true) ||
            url.contains("/microdrama/", ignoreCase = true) ||
            url.contains("/kids/", ignoreCase = true)

    private fun parseFeedEntry(node: JsonNode, origIdx: Int, fallbackSeason: Int = 1): FeedItem? {
        val guid = node.path("guid").asText("").trim().uppercase()
        if (guid.isBlank()) return null
        val epType = node.path("mediasetprogram\$editorialType").asText("")
        val isFullType = epType.equals("Full Episode", ignoreCase = true)
        val isPromo = epType.contains("promo", true) || epType.contains("trailer", true)
        val isClip = !isFullType && !isPromo && (
            epType.contains("clip", true) ||
                epType.contains("anticipazion", true) ||
                epType.contains("extra", true) ||
                CLIP_GUID_SUFFIX.containsMatchIn(guid)
            )
        if (isPromo) return null
        val rawSeason = node.path("tvSeasonNumber").asInt(0)
        val seasonNum = if (rawSeason > 0) rawSeason else fallbackSeason
        val seasonTitle = Parser.unescapeEntities(
            node.path("mediasetprogram\$tvLinearSeasonTitle").asText("").trim(),
            false
        )
        val epNum = node.path("tvSeasonEpisodeNumber").asInt(0).let { if (it > 0) it else Int.MAX_VALUE }
        val publishMs = node.path("mediasetprogram\$publishInfo_lastPublished").asLong(0L)
        val dateStr = if (publishMs > 0L) {
            formatEpochDate(publishMs)
        } else {
            parseIsoPublish(node.path("mediasetprogram\$publishInfo").path("last_published").asText("")).second
        }
        val durSec = node.path("mediasetprogram\$duration").asInt(0)
        val durStr = formatDurationShort(durSec)
        val rawTitle = node.path("title").asText("").trim().ifBlank { guid }
        val desc = node.path("description").asText("").trim().let {
            if (it.isBlank()) null else Parser.unescapeEntities(it, false)
        }
        return FeedItem(
            guid = guid,
            title = Parser.unescapeEntities(rawTitle, false),
            seasonNum = seasonNum,
            seasonTitle = seasonTitle,
            epNum = epNum,
            publishMs = publishMs,
            dateStr = dateStr,
            durStr = durStr,
            description = desc,
            isClip = isClip,
            origIdx = origIdx
        )
    }

    private suspend fun fetchFeedPage(url: String): Pair<Int, List<JsonNode>> = withTimeoutOrNull(22_000L) {
        runCatching {
            val txt = net.get(url, headers = mapOf("User-Agent" to UA_PC, "Accept" to "application/json"), timeout = 20).textLarge
            val root = json.readTree(txt)
            val total = root.path("totalResults").asInt(0)
            val entries = root.path("entries")
            total to (if (entries.isArray) entries.toList() else emptyList())
        }.getOrDefault(0 to emptyList())
    } ?: (0 to emptyList())

    private suspend fun fetchFeedBatch(url: String): List<JsonNode> = fetchFeedPage(url).second

    private suspend fun fetchAllClipNodes(sidParam: String): List<JsonNode> = coroutineScope {
        val clipParam = enc("{editorialType}{Clip}")
        val baseClipUrl = "$THEPLATFORM_FEED?bySeriesId=$sidParam&byCustomValue=$clipParam" +
            "&fields=$THEPLATFORM_FIELDS"
        val descBase = "$baseClipUrl&sort=:publishInfo_lastPublished%7Cdesc"

        // Default fast/lightweight mode: fetch only the 100 newest clips in a single small request.
        if (!MediasetSettings.unlimitedClips) {
            return@coroutineScope fetchFeedBatch("$descBase&range=1-100")
        }

        val (total, firstBatch) = fetchFeedPage("$descBase&count=true&range=1-1000")
        if (firstBatch.isEmpty()) return@coroutineScope emptyList()

        val all = mutableListOf<JsonNode>()
        all.addAll(firstBatch)

        // ThePlatform hard-caps search offsets at 10,000 items (returns HTTP 400 above 10000).
        // Fetch up to 10,000 newest descending, and if total > 10,000 also fetch the oldest tail ascending.
        val descCap = minOf(total, 10_000)
        if (descCap > firstBatch.size) {
            val gate = Semaphore(4)
            val ranges = (1001..descCap step 1000).map { start ->
                start to minOf(start + 999, descCap)
            }.toMutableList()
            val jobs = ranges.map { (start, end) ->
                async { gate.withPermit { fetchFeedBatch("$descBase&range=$start-$end") } }
            }.toMutableList()
            if (total > 10_000) {
                val ascRemaining = minOf(total - 10_000, 10_000)
                val ascBase = "$baseClipUrl&sort=:publishInfo_lastPublished%7Casc"
                for (start in 1..ascRemaining step 1000) {
                    val end = minOf(start + 999, ascRemaining)
                    jobs.add(async { gate.withPermit { fetchFeedBatch("$ascBase&range=$start-$end") } })
                }
            }
            for (batch in jobs.awaitAll()) all.addAll(batch)
        } else if (total == 0 && firstBatch.size >= 1000) {
            // Fallback pagination when totalResults was omitted by the feed (up to 10,000)
            var start = 1001
            while (start <= 9001) {
                val batch = fetchFeedBatch("$descBase&range=$start-${start + 999}")
                if (batch.isEmpty()) break
                all.addAll(batch)
                if (batch.size < 1000) break
                start += 1000
            }
        }
        all
    }

    private suspend fun fetchFeedSeries(seId: String, origin: String, newestFirst: Boolean = true): Pair<List<Episode>, List<SeasonData>> = coroutineScope {
        val seriesUri = "http://data.entertainment.tv.theplatform.eu/entertainment/data/Program/guid/2702976343/$seId"
        val sidParam = enc(seriesUri)
        val edFullParam = enc("{editorialType}{Full Episode}")
        val baseFullUrl = "$THEPLATFORM_FEED?bySeriesId=$sidParam&byCustomValue=$edFullParam" +
            "&fields=$THEPLATFORM_FIELDS&sort=:publishInfo_lastPublished%7Casc,tvSeasonEpisodeNumber%7Casc"

        val clipJob = if (MediasetSettings.showClips) {
            async { fetchAllClipNodes(sidParam) }
        } else null

        // Page 1 first; paginate further only when full (>= 500 items), up to 10 pages (5,000 eps)
        val fullNodes = mutableListOf<JsonNode>()
        var start = 1
        while (start <= 4501) {
            val batch = fetchFeedBatch("$baseFullUrl&range=$start-${start + 499}")
            if (batch.isEmpty()) break
            fullNodes.addAll(batch)
            if (batch.size < 500) break
            start += 500
        }

        // Fallback for programs whose full videos are tagged "Episode"/"Special"/"Extra" instead of "Full Episode"
        val clipNodes = clipJob?.await().orEmpty()
        val parsedFull = mutableListOf<FeedItem>()
        val parsedClips = mutableListOf<FeedItem>()
        val seenGuids = mutableSetOf<String>()

        if (fullNodes.isEmpty() && clipNodes.isEmpty()) {
            // Unfiltered fallback when neither Full Episode nor Clip is populated
            val allNodes = fetchFeedBatch(
                "$THEPLATFORM_FEED?bySeriesId=$sidParam&fields=$THEPLATFORM_FIELDS" +
                    "&sort=:publishInfo_lastPublished%7Cdesc&range=1-1000"
            )
            allNodes.forEachIndexed { i, n ->
                val item = parseFeedEntry(n, i) ?: return@forEachIndexed
                if (!seenGuids.add(item.guid)) return@forEachIndexed
                if (item.isClip) parsedClips.add(item) else parsedFull.add(item)
            }
            if (parsedFull.isEmpty() && parsedClips.isNotEmpty()) {
                parsedClips.forEach { parsedFull.add(it.copy(isClip = false)) }
                parsedClips.clear()
            }
        } else {
            fullNodes.forEachIndexed { i, n ->
                val item = parseFeedEntry(n, i) ?: return@forEachIndexed
                if (seenGuids.add(item.guid)) parsedFull.add(item.copy(isClip = false))
            }
            clipNodes.forEachIndexed { i, n ->
                val item = parseFeedEntry(n, i) ?: return@forEachIndexed
                if (seenGuids.add(item.guid)) parsedClips.add(item.copy(isClip = true))
            }
        }

        val episodesOut = mutableListOf<Episode>()
        val seasonsOut = mutableListOf<SeasonData>()
        val ascOrder = compareBy<FeedItem> { if (it.publishMs > 0L) 0 else 1 }
            .thenBy { it.publishMs }
            .thenBy { it.epNum }
            .thenBy { it.origIdx }
        val descOrder = compareBy<FeedItem> { if (it.publishMs > 0L) 0 else 1 }
            .thenByDescending { it.publishMs }
            .thenByDescending { if (it.epNum == Int.MAX_VALUE) 0 else it.epNum }
            .thenBy { it.origIdx }

        val grouped = parsedFull.groupBy { it.seasonNum }.toSortedMap()
        val orderedSeasonNums = if (newestFirst) grouped.keys.reversed() else grouped.keys.toList()
        // Positive non-zero season id so CloudStream renders the custom "Clip e Servizi" name
        // instead of replacing season 0 with R.string.no_season ("Nessuna stagione").
        val clipSeasonNum = (grouped.keys.maxOrNull() ?: 0) + 1
        var clipsEmitted = false

        fun emitClips() {
            if (clipsEmitted || !MediasetSettings.showClips || parsedClips.isEmpty()) return
            clipsEmitted = true
            seasonsOut.add(SeasonData(clipSeasonNum, "Clip e Servizi"))
            parsedClips.sortedWith(descOrder).forEachIndexed { idx, ep ->
                episodesOut.add(
                    newEpisode("mediaset:vod:${ep.guid}|$origin", {
                        this.name = formatEpisodeLabel(ep.dateStr, ep.durStr, ep.title)
                        this.season = clipSeasonNum
                        this.episode = idx + 1
                        this.date = ep.publishMs.takeIf { it > 0L }
                        this.description = ep.description
                    }, fix = false)
                )
            }
        }

        for ((seasonIdx, sNum) in orderedSeasonNums.withIndex()) {
            val items = grouped[sNum].orEmpty()
            val chrono = items.sortedWith(ascOrder)
            val years = chrono.mapNotNull { extractYearRome(it.publishMs).takeIf { y -> y > 0 } }
            val yLabel = when {
                years.isEmpty() -> ""
                years.first() == years.last() -> "${years.first()}"
                else -> "${years.first()}/${years.last()}"
            }
            val rawName = chrono.firstOrNull { it.seasonTitle.isNotBlank() }?.seasonTitle.orEmpty()
            val extraTag = when {
                rawName.contains("aut", ignoreCase = true) -> "Autunno"
                rawName.contains("estate", ignoreCase = true) -> "Estate"
                else -> ""
            }
            val sLabel = buildString {
                append("Stagione ").append(sNum)
                val info = listOf(extraTag, yLabel).filter { it.isNotBlank() }.joinToString(" ")
                if (info.isNotBlank()) append(" (").append(info).append(')')
            }
            seasonsOut.add(SeasonData(sNum, sLabel))
            val sorted = if (newestFirst) items.sortedWith(descOrder) else chrono
            sorted.forEachIndexed { idx, ep ->
                episodesOut.add(
                    newEpisode("mediaset:vod:${ep.guid}|$origin", {
                        this.name = formatEpisodeLabel(ep.dateStr, ep.durStr, ep.title)
                        this.season = sNum
                        this.episode = idx + 1
                        this.date = ep.publishMs.takeIf { it > 0L }
                        this.description = ep.description
                    }, fix = false)
                )
            }
            // Place "Clip e Servizi" right after the latest season for non-series programs
            if (newestFirst && seasonIdx == 0) {
                emitClips()
            }
        }

        emitClips()
        episodesOut to seasonsOut
    }

    internal data class RawEp(
        val data: String,
        val title: String,
        val dateStr: String,
        val durStr: String,
        val description: String?,
        val publishMs: Long,
        val isClip: Boolean,
        val origIdx: Int
    )

    internal fun extractMediasetEpisodes(
        htmlText: String,
        seasonNumber: Int = 1,
        includeClips: Boolean = MediasetSettings.showClips,
        newestFirst: Boolean = false,
        clipSeasonNumber: Int = 2
    ): List<Episode> {
        val next = extractNextPayload(htmlText)
        val fullItems = mutableListOf<RawEp>()
        val clipItems = mutableListOf<RawEp>()
        val seenGuids = mutableSetOf<String>()
        val matches = JSON_GUID_REGEX.findAll(next).toList()

        // 1. Rich metadata from __next_f payload (bound pre/post strictly between adjacent guid items)
        for ((idx, m) in matches.withIndex()) {
            val guid = m.groupValues[1].uppercase()
            if (!seenGuids.add(guid)) continue
            val prevEnd = if (idx > 0) matches[idx - 1].range.last + 1 else 0
            val nextStart = if (idx + 1 < matches.size) matches[idx + 1].range.first else next.length
            val pre = next.substring(maxOf(prevEnd, m.range.first - 1200), m.range.first)
            val post = next.substring(m.range.last + 1, minOf(nextStart, m.range.last + 2400))

            val epType = readFirstJsonString(post, "editorialType")
            val isPromo = epType.contains("promo", true) || epType.contains("trailer", true)
            if (isPromo) continue
            val isClip = epType.contains("clip", true) || epType.contains("anticipazion", true) ||
                epType.contains("extra", true) || CLIP_GUID_SUFFIX.containsMatchIn(guid)
            if (isClip && !includeClips) continue
            if (!isClip && seasonNumber == clipSeasonNumber && includeClips) continue

            val epUrl = JSON_URL_REGEX.find(post)?.groupValues?.get(1).orEmpty()
            val slugTitle = epUrl.takeIf { it.isNotBlank() }?.let { titleFromSlug(it) }.orEmpty()
            val cardTitle = readLastJsonString(pre, "cardTitle")
            val epMeta = readLastJsonString(pre, "cardEditorialMetadataV2")
            val epDesc = readFirstJsonString(post, "description")
            val durSec = readFirstJsonInt(post, "duration")
            val durStr = formatDurationShort(durSec).ifBlank {
                parseDurationText(readFirstJsonString(post, "durationString"))
            }
            val (publishMs, dateStr) = parseIsoPublish(readFirstJsonString(post, "lastPublishDate"))
            val cleanTitle = Parser.unescapeEntities(cardTitle.ifBlank { slugTitle }.ifBlank { guid }, false)
            val fullDesc = listOf(epMeta, Parser.unescapeEntities(epDesc, false)).filter { it.isNotBlank() }.joinToString(" · ")
                .ifBlank { null }
            val epOrigin = if (epUrl.contains("wittytv.it", true)) WITTY_ORIGIN else MEDIASET_ORIGIN

            val raw = RawEp(
                data = "mediaset:vod:$guid|$epOrigin",
                title = cleanTitle,
                dateStr = dateStr,
                durStr = durStr,
                description = fullDesc,
                publishMs = publishMs,
                isClip = isClip,
                origIdx = idx
            )
            if (isClip) clipItems.add(raw) else fullItems.add(raw)
        }

        // 2. Supplement with anchor href containing a video GUID (Mediaset /video/ or wittytv.it)
        val doc = Jsoup.parse(htmlText, MEDIASET_ORIGIN)
        var extraIdx = matches.size
        for (a in doc.select("a[href]")) {
            val href = a.attr("href")
            if (!href.contains("/video/") && !href.contains("wittytv.it/")) continue
            val guid = GUID_REGEX.find(href)?.groupValues?.get(1)?.uppercase() ?: continue
            if (!seenGuids.add(guid)) continue
            val isClip = CLIP_GUID_SUFFIX.containsMatchIn(guid)
            if (isClip && !includeClips) continue
            if (!isClip && seasonNumber == clipSeasonNumber && includeClips) continue
            val label = Parser.unescapeEntities(a.text().trim(), false).ifBlank { titleFromSlug(href) }
            val epOrigin = if (href.contains("wittytv.it", true)) WITTY_ORIGIN else MEDIASET_ORIGIN
            val raw = RawEp(
                data = "mediaset:vod:$guid|$epOrigin",
                title = label,
                dateStr = "",
                durStr = "",
                description = null,
                publishMs = 0L,
                isClip = isClip,
                origIdx = extraIdx++
            )
            if (isClip) clipItems.add(raw) else fullItems.add(raw)
        }

        val ascOrder = compareBy<RawEp> { if (it.publishMs > 0L) 0 else 1 }
            .thenBy { it.publishMs }
            .thenBy { it.origIdx }
        val descOrder = compareBy<RawEp> { if (it.publishMs > 0L) 0 else 1 }
            .thenByDescending { it.publishMs }
            .thenBy { it.origIdx }
        val sortedFull = fullItems.sortedWith(if (newestFirst) descOrder else ascOrder).mapIndexed { i, r ->
            newEpisode(r.data, {
                this.name = formatEpisodeLabel(r.dateStr, r.durStr, r.title)
                this.season = seasonNumber
                this.episode = i + 1
                this.date = r.publishMs.takeIf { it > 0L }
                this.description = r.description
            }, fix = false)
        }
        val sortedClips = clipItems.sortedWith(descOrder)
            .let { if (MediasetSettings.unlimitedClips) it else it.take(100) }
            .mapIndexed { i, r ->
            newEpisode(r.data, {
                this.name = formatEpisodeLabel(r.dateStr, r.durStr, r.title)
                this.season = clipSeasonNumber
                this.episode = i + 1
                this.date = r.publishMs.takeIf { it > 0L }
                this.description = r.description
            }, fix = false)
        }
        return sortedFull + sortedClips
    }

    internal suspend fun loadWittyPage(url: String, htmlText: String, newestFirst: Boolean = true): LoadResponse {
        val doc = Jsoup.parse(htmlText, WITTY_ORIGIN)
        val title = Parser.unescapeEntities(
            doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore("|")?.trim()
                ?: titleFromSlug(url),
            false
        )
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        val desc = doc.selectFirst("meta[property=og:description]")?.attr("content")
            ?.let { Parser.unescapeEntities(it, false) }?.ifBlank { null }

        val pathSegs = runCatching { URI(url).path.trim('/').split('/').filter { it.isNotBlank() } }.getOrDefault(emptyList())
        val showPath = pathSegs.firstOrNull().orEmpty()

        val byHref = LinkedHashMap<String, RawEp>()
        var idx = 0
        for (a in doc.select("a[href]")) {
            val href = absUrl(a.attr("href"), WITTY_ORIGIN).substringBefore('?').substringBefore('#')
            if (showPath.isBlank() || !href.startsWith("$WITTY_ORIGIN/$showPath/") || href.trimEnd('/') == url.trimEnd('/')) continue

            val slide = a.parent()
            val durRaw = slide?.selectFirst(".duration span, .duration")?.text()?.trim().orEmpty()
            val isFullFlag = durRaw.contains("PUNTATA", ignoreCase = true)
            val durStr = parseDurationText(durRaw).ifBlank { if (isFullFlag) "Puntata" else "" }
            val timeRaw = a.selectFirst("time")?.html()?.replace(Regex("<[^>]+>"), " ")
                ?: a.selectFirst("time")?.text().orEmpty()
            val (publishMs, dateStr) = parseWittyTime(timeRaw)
            val heading = a.selectFirst("h3, h2, .title")?.text()?.trim().orEmpty()
            val rawLabel = Parser.unescapeEntities(
                heading.ifBlank { a.text().trim() }.ifBlank { titleFromSlug(href) },
                false
            )

            val prev = byHref[href]
            val candidate = RawEp(
                data = "mediaset:witty:$href",
                title = rawLabel,
                dateStr = dateStr,
                durStr = durStr,
                description = null,
                publishMs = publishMs,
                isClip = !isFullFlag,
                origIdx = prev?.origIdx ?: idx++
            )
            if (prev == null ||
                (prev.dateStr.isBlank() && candidate.dateStr.isNotBlank()) ||
                (prev.durStr.isBlank() && candidate.durStr.isNotBlank()) ||
                (prev.title == titleFromSlug(href) && candidate.title.isNotBlank())
            ) {
                byHref[href] = candidate
            }
        }

        // Top-level WittyTV show pages (/temptation-island/, /uomini-e-donne/) contain featured clip GUIDs,
        // so always treat them as TvSeries when episode/video links exist.
        if (pathSegs.size <= 1 && byHref.isNotEmpty()) {
            val items = byHref.values.toList()
            val hasFull = items.any { !it.isClip }
            val hasClip = items.any { it.isClip }
            val splitSeasons = hasFull && hasClip && MediasetSettings.showClips

            val ascOrder = compareBy<RawEp> { if (it.publishMs > 0L) 0 else 1 }
                .thenBy { it.publishMs }
                .thenByDescending { it.origIdx }
            val descOrder = compareBy<RawEp> { if (it.publishMs > 0L) 0 else 1 }
                .thenByDescending { it.publishMs }
                .thenBy { it.origIdx }
            val order = if (newestFirst) descOrder else ascOrder

            val eps = mutableListOf<Episode>()
            val seasonList = mutableListOf<SeasonData>()
            if (splitSeasons) {
                val fulls = items.filter { !it.isClip }.sortedWith(order)
                val clips = items.filter { it.isClip }.sortedWith(descOrder)
                    .let { if (MediasetSettings.unlimitedClips) it else it.take(100) }
                seasonList.add(SeasonData(1, "Puntate Intere"))
                seasonList.add(SeasonData(2, "Clip e Servizi"))
                fulls.forEachIndexed { i, r ->
                    eps.add(newEpisode(r.data, {
                        this.name = formatEpisodeLabel(r.dateStr, r.durStr, r.title)
                        this.season = 1
                        this.episode = i + 1
                        this.date = r.publishMs.takeIf { it > 0L }
                    }, fix = false))
                }
                clips.forEachIndexed { i, r ->
                    eps.add(newEpisode(r.data, {
                        this.name = formatEpisodeLabel(r.dateStr, r.durStr, r.title)
                        this.season = 2
                        this.episode = i + 1
                        this.date = r.publishMs.takeIf { it > 0L }
                    }, fix = false))
                }
            } else {
                val filtered = if (!MediasetSettings.showClips && hasFull) items.filter { !it.isClip } else items
                seasonList.add(SeasonData(1, "WittyTV"))
                filtered.sortedWith(order).forEachIndexed { i, r ->
                    eps.add(newEpisode(r.data, {
                        this.name = formatEpisodeLabel(r.dateStr, r.durStr, r.title)
                        this.season = 1
                        this.episode = i + 1
                        this.date = r.publishMs.takeIf { it > 0L }
                    }, fix = false))
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = desc
                this.seasonNames = seasonList
            }
        }

        val pageGuid = extractGuid(htmlText)
        val data = if (pageGuid != null) "mediaset:vod:$pageGuid|$WITTY_ORIGIN" else "mediaset:witty:$url"
        return newMovieLoadResponse(title, url, TvType.Movie, data) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = desc
        }
    }

    // ------------------------------------------------------------ TMDB matching

    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val variants = listOfNotNull(meta.title, meta.originalTitle)
            .map { normalizeTitle(it) }
            .filter { it.isNotBlank() }
            .distinct()
        if (variants.isEmpty()) return false

        val entries = buildIndex()
        val match = entries
            .filter { entry ->
                val norm = normalizeTitle(entry.title)
                val compact = norm.replace(" ", "")
                variants.any { v ->
                    val vc = v.replace(" ", "")
                    norm == v || compact == vc || (norm.contains(v) && entry.isSeries == ref.isTv)
                }
            }
            .sortedByDescending { if (it.url.contains("_SE")) 1 else 0 }
            .firstOrNull() ?: return false

        val htmlText = getHtml(match.url, originFor(match.url)) ?: return false
        if (!ref.isTv) {
            val guid = extractGuid(htmlText) ?: return false
            return resolveGuid(guid, originFor(match.url), isLive = false, label = match.title, pageUrl = match.url, subtitleCallback = subtitleCallback, callback = callback)
        }
        val eps = if (originFor(match.url) == WITTY_ORIGIN) {
            (loadWittyPage(match.url, htmlText, newestFirst = false) as? com.lagradost.cloudstream3.TvSeriesLoadResponse)?.episodes.orEmpty()
        } else {
            extractMediasetEpisodes(htmlText, seasonNumber = 1, includeClips = false, newestFirst = false)
        }
        val idx = ((ref.episode ?: 1) - 1).coerceIn(0, maxOf(0, eps.size - 1))
        val target = eps.getOrNull(idx) ?: return false
        return loadLinks(target.data, false, subtitleCallback, callback)
    }

    // ------------------------------------------------------------ playback & DRM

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
                acctSel?.path("url")?.asText("")?.isNotBlank() == true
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
        if (cleanData.startsWith("mediaset:live:")) {
            val code = cleanData.removePrefix("mediaset:live:").trim().uppercase()
            if (resolveLiveClear(code, subtitleCallback, callback)) return true
            return resolveGuid(code, MEDIASET_ORIGIN, isLive = true, label = code, pageUrl = "", subtitleCallback = subtitleCallback, callback = callback)
        }
        if (cleanData.startsWith("mediaset:vod:")) {
            val payload = cleanData.removePrefix("mediaset:vod:")
            val guid = payload.substringBefore('|').trim().uppercase()
            val origin = payload.substringAfter('|', MEDIASET_ORIGIN).ifBlank { MEDIASET_ORIGIN }
            return resolveGuid(guid, origin, isLive = false, label = "Mediaset", pageUrl = "", subtitleCallback = subtitleCallback, callback = callback)
        }
        if (cleanData.startsWith("mediaset:witty:")) {
            val pageUrl = cleanData.removePrefix("mediaset:witty:").trim()
            val htmlText = getHtml(pageUrl, WITTY_ORIGIN) ?: return false
            val guid = extractGuid(htmlText) ?: return false
            return resolveGuid(guid, WITTY_ORIGIN, isLive = false, label = "WittyTV", pageUrl = pageUrl, subtitleCallback = subtitleCallback, callback = callback)
        }
        if (ownsUrl(cleanData)) {
            val origin = originFor(cleanData)
            val htmlText = getHtml(cleanData, origin) ?: return false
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
        val selectorUrl = selector.path("url").asText("")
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
                val q = qualityFromHeight(bestHeight(master)).takeIf { it > 0 }
                    ?: streamUrlQualityHint(hlsUrl)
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

        // 2. DASH (authorized HR/SD selector license + CDN hd_ upgrade for 1080p Widevine; clear DASH upgrades to 1080p HD)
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

            // If this is a clear stream under 1080p, check if an unencrypted HD (1080p) MPD exists.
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

            val dashQuality = qualityFromHeight(bestMpdHeight(mpdText)).takeIf { it > 0 }
                ?: streamUrlQualityHint(mpdUrl)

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
                // Upgrade (sd|hr)_wv_mpl.mpd -> hd_wv_mpl.mpd on the CDN while keeping the
                // authorized HR/SD releasePid: both manifests share the exact same CENC KID.
                val (hdMpdUrl, hdMpdText) = bestDash(mpdUrl, mediaHdrs)
                val canUpgradeHd = hdMpdUrl != mpdUrl && !hdMpdText.isNullOrBlank() &&
                    kidsCompatible(mpdText, hdMpdText)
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

        // 3. Optional EasyProxy fallback (uses pywidevine + EasyProxy server-side decryption to HLS)
        val proxy = MediasetSettings.easyProxyUrl
        if (proxy.isNotBlank() && !isLive) {
            val targetUrl = pageUrl.ifBlank { "$MEDIASET_ORIGIN/video/v/_$idOrCode" }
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

    private fun kidsCompatible(rawMpd: String, hdMpd: String): Boolean {
        val rawKids = extractMpdKids(rawMpd)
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

    private suspend fun resolveLiveClear(
        code: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val hdrs = webHeaders(MEDIASET_ORIGIN)
        val root = runCatching {
            json.readTree(net.get("$ALIVE_NOWNEXT_URL?channelId=${enc(code)}", headers = hdrs, timeout = 20).text)
        }.getOrNull() ?: return false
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
        private const val IMG_BY_PREFIX = "https://img-prod-api2.mediasetplay.mediaset.it/api/images/by/v5/ita/by"
        private const val THEPLATFORM_FEED = "https://feed.entertainment.tv.theplatform.eu/f/PR1GhC/mfe-ita-prod-all-programs-v3"
        private const val THEPLATFORM_FIELDS =
            "guid,title,description,tvSeasonNumber,tvSeasonEpisodeNumber," +
                "mediasetprogram\$duration,mediasetprogram\$editorialType," +
                "mediasetprogram\$publishInfo,mediasetprogram\$publishInfo_lastPublished," +
                "mediasetprogram\$tvLinearSeasonTitle"
        private const val LOGIN_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/idm/anonymous/login/v2.0"
        private const val PLAYBACK_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/playback/check/v2.0"
        private const val ALIVE_NOWNEXT_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/alive/nownext/v1.0"
        private const val LICENSE_URL = "https://widevine.entitlement.theplatform.eu/wv/web/ModularDrm/getRawWidevineLicense"
        private const val CLEAR_HLS_ASSET_TYPES =
            "HD,browser,geoIT|geoNo:HD,geoIT|geoNo:HD:" +
                "HR,browser,geoIT|geoNo:HR,geoIT|geoNo:" +
                "SD,browser,geoIT|geoNo:SS,browser,geoIT|geoNo"
        private const val CLEAR_HD_DASH_ASSET_TYPES =
            "HD,browser,geoIT|geoNo:HD,geoIT|geoNo:HD"
        private const val DEFAULT_ASSET_TYPES =
            "HR,browser,widevine,geoIT|geoNo:HR,browser,geoIT|geoNo:" +
                "SD,browser,widevine,geoIT|geoNo:SD,browser,geoIT|geoNo:" +
                "SS,browser,widevine,geoIT|geoNo:SS,browser,geoIT|geoNo"
        private val MPD_HEIGHT_REGEX = Regex("""\bheight=["'](\d+)["']""", RegexOption.IGNORE_CASE)
        private val MPD_KID_REGEX = Regex("""cenc:default_KID=["']([0-9A-Fa-f-]+)["']""", RegexOption.IGNORE_CASE)
        private val DASH_RES_REGEX = Regex("""^(https?://.*/)(hd|hr|sd)(_(?:wv|no)_mpl\.mpd.*)$""", RegexOption.IGNORE_CASE)
        private val SMIL_TEXTSTREAM_REGEX = Regex("""<textstream\s+([^>]+?)/?>""", RegexOption.IGNORE_CASE)
        private val SMIL_MPD_REGEX = Regex("""<(?:video|ref)\s+[^>]*src=["']([^"']+\.mpd[^"']*)["']""", RegexOption.IGNORE_CASE)

        private const val INDEX_TTL_MS = 30 * 60_000L
        private const val ROWS_TTL_MS = 20 * 60_000L
        private val HTML_BLOAT_REGEX = Regex("<(script|style|svg)\\b[^>]*>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE)

        private val GUID_REGEX = Regex("(?:^|[^A-Za-z0-9])(F[A-Z0-9]{15})(?=$|[^A-Za-z0-9])", RegexOption.IGNORE_CASE)
        private val CLIP_GUID_SUFFIX = Regex("C\\d{2}$")
        private val SE_ID_REGEX = Regex("_(SE\\d{12})\\b")
        private val LIVE_CODE_REGEX = Regex("_c([A-Z0-9]{2,4})\\b", RegexOption.IGNORE_CASE)
        private val LOC_REGEX = Regex("<loc>([^<]+)</loc>")
        private val OG_IMAGE_REGEX = Regex("<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        private val OG_TITLE_REGEX = Regex("<meta[^>]+property=[\"']og:title[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)

        private val JSON_GUID_REGEX = Regex(""""guid":"(F[A-Z0-9]{15})"""")
        private val JSON_URL_REGEX = Regex(""""url":"(https?://(?:mediasetinfinity\.mediaset\.it|www\.wittytv\.it)/[^"]*F[A-Z0-9]{15}[^"]*)"""")

        private val GUID_PAGE_PATTERNS = listOf(
            Regex("""guIDcurrentGlobal\s*=\s*["']([A-Z0-9]+)["']""", RegexOption.IGNORE_CASE),
            Regex("""programGuid(?:=|%3D)(F[A-Z0-9]{15})""", RegexOption.IGNORE_CASE),
            Regex("""(?:^|[^A-Za-z0-9])(F[A-Z0-9]{15})(?=$|[^A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        )

        private val WITTY_SKIP_PATHS = setOf(
            "video", "programmi", "casting", "casting-amici", "cookie-policy", "cookiepolicy",
            "privacy-policy", "privacy-informative", "privacy", "contatti", "chi-siamo",
            "lavora-con-noi", "termini-di-servizio", "regolamentazione-per-opere-web",
            "le-tue-liste", "livenow", "racconta-la-tua-storia", "televoto-tu-si-que-vales",
            "program-evidenza", "i-video-piu-visti-di-witty", "extra", "allievi", "ajax", "test-2"
        )

        private val ITALIAN_MONTHS = mapOf(
            "gennaio" to 1, "gen" to 1,
            "febbraio" to 2, "feb" to 2,
            "marzo" to 3, "mar" to 3,
            "aprile" to 4, "apr" to 4,
            "maggio" to 5, "mag" to 5,
            "giugno" to 6, "giu" to 6,
            "luglio" to 7, "lug" to 7,
            "agosto" to 8, "ago" to 8,
            "settembre" to 9, "set" to 9,
            "ottobre" to 10, "ott" to 10,
            "novembre" to 11, "nov" to 11,
            "dicembre" to 12, "dic" to 12
        )
    }
}
