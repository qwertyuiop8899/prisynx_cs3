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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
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
        LiveChannel("C5", "Canale 5", "canale5"),
        LiveChannel("I1", "Italia 1", "italia1"),
        LiveChannel("R4", "Rete 4", "rete4"),
        LiveChannel("LB", "20 Mediaset", "20mediaset"),
        LiveChannel("KI", "Iris", "iris"),
        LiveChannel("KA", "La5", "la5"),
        LiveChannel("B6", "Cine34", "cine34"),
        LiveChannel("FU", "Focus", "focus"),
        LiveChannel("LT", "Top Crime", "topcrime"),
        LiveChannel("I2", "Italia 2", "italia2"),
        LiveChannel("KQ", "Mediaset Extra", "mediasetextra"),
        LiveChannel("TS", "Twentyseven", "twentyseven"),
        LiveChannel("KB", "Boing", "kids"),
        LiveChannel("LA", "Cartoonito", "kids")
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
        net.get(url, headers = mapOf("User-Agent" to UA_PC, "Referer" to "$origin/"), timeout = 25).text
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
        val doc = Jsoup.parse(htmlText, MEDIASET_ORIGIN)
        val out = mutableListOf<CatalogEntry>()
        val seen = mutableSetOf<String>()

        for (a in doc.select("a[href]")) {
            val href = a.attr("href").trim()
            if (!href.startsWith("/")) continue
            val isSe = SE_ID_REGEX.containsMatchIn(href)
            val isFilm = (href.startsWith("/movie/") || href.startsWith("/video/")) && GUID_REGEX.containsMatchIn(href)
            if (!isSe && !isFilm) continue

            val fullUrl = MEDIASET_ORIGIN + href.substringBefore('?').substringBefore('#')
            if (!seen.add(fullUrl)) continue

            val poster = pickCardPoster(a)
            val imgEl = a.selectFirst("img")
            val rawTitle = a.attr("title").ifBlank {
                imgEl?.attr("alt").orEmpty().ifBlank { a.text().trim() }
            }.ifBlank { titleFromSlug(href) }
            val cleanTitle = cleanCardTitle(rawTitle).ifBlank { titleFromSlug(href) }
            if (cleanTitle.isBlank()) continue

            poster?.let { posterCache[fullUrl] = it }
            out.add(
                CatalogEntry(
                    title = cleanTitle,
                    url = fullUrl,
                    isSeries = isSe,
                    poster = poster,
                    section = section
                )
            )
        }
        return out
    }

    private fun parseWittyCards(htmlText: String): List<CatalogEntry> {
        val doc = Jsoup.parse(htmlText, WITTY_ORIGIN)
        val out = mutableListOf<CatalogEntry>()
        val seen = mutableSetOf<String>()
        for (a in doc.select("a[href]")) {
            val href = absUrl(a.attr("href"), WITTY_ORIGIN)
            if (!href.startsWith(WITTY_ORIGIN)) continue
            val path = runCatching { URI(href).path.trim('/') }.getOrNull().orEmpty()
            if (path.isBlank() || path.contains('.') || path in WITTY_SKIP_PATHS) continue
            val segs = path.split('/').filter { it.isNotBlank() }
            // Keep only top-level show pages (/uomini-e-donne/, /amici/, /temptation-island/),
            // not random single clips linked on the homepage.
            if (segs.size != 1) continue
            val normUrl = "$WITTY_ORIGIN/${segs[0]}/"
            if (!seen.add(normUrl)) continue
            val poster = pickCardPoster(a)
            val imgEl = a.selectFirst("img")
            val title = a.attr("title").ifBlank {
                imgEl?.attr("alt").orEmpty().ifBlank { a.text().trim() }
            }.ifBlank { titleFromSlug(segs.last()) }
            val cleanTitle = cleanCardTitle(title)
            if (cleanTitle.length < 2) continue
            poster?.let { posterCache[normUrl] = it }
            out.add(
                CatalogEntry(
                    title = cleanTitle,
                    url = normUrl,
                    isSeries = true,
                    poster = poster,
                    section = "WittyTV"
                )
            )
        }
        return out
    }

    private fun cleanCardTitle(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim().take(120)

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
            val ptvJob = async { getHtml("$MEDIASET_ORIGIN/programmitv")?.let { parseSectionCards(it, "Programmi TV") }.orEmpty() }
            val ficJob = async { getHtml("$MEDIASET_ORIGIN/fiction")?.let { parseSectionCards(it, "Fiction e Serie TV") }.orEmpty() }
            val cinJob = async { getHtml("$MEDIASET_ORIGIN/cinema")?.let { parseSectionCards(it, "Cinema") }.orEmpty() }
            val wittyJob = async {
                if (!MediasetSettings.showWitty) emptyList()
                else getHtml("$WITTY_ORIGIN/", WITTY_ORIGIN)?.let { parseWittyCards(it) }.orEmpty()
            }
            val sitemapJob = async {
                val xml = getHtml("$MEDIASET_ORIGIN/sitemapSeries_0.xml") ?: return@async emptyList()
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

            addAll(ptvJob.await())
            addAll(ficJob.await())
            addAll(cinJob.await())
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
            for (sec in listOf("Programmi TV", "Fiction e Serie TV", "Cinema", "WittyTV")) {
                val cards = entries.filter { it.section == sec }.take(30).map { entryToCard(it) }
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
        val title = ldJson?.path("name")?.asText("")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore("|")?.trim()
            ?: titleFromSlug(url)
        val poster = ldJson?.path("image")?.path("url")?.asText("")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        val description = ldJson?.path("description")?.asText("")?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.ifBlank { null }

        val seMatch = SE_ID_REGEX.find(url)
        val directGuid = GUID_REGEX.find(url)?.groupValues?.get(1)?.uppercase()
        if (directGuid != null && seMatch == null) {
            return newMovieLoadResponse(title, url, TvType.Movie, "mediaset:vod:$directGuid|$origin") {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = description
            }
        }

        val currentFull = extractMediasetEpisodes(htmlText, seasonNumber = 1, includeClips = false)
        val currentClips = if (MediasetSettings.showClips) {
            extractMediasetEpisodes(htmlText, seasonNumber = 0, includeClips = true).filter { it.season == 0 }
        } else emptyList()

        // Fetch up to 4 previous seasons (sub-tabs matching ,ST... without ,sb...) in parallel
        val seasonNamesList = mutableListOf<SeasonData>()
        if (currentFull.isNotEmpty()) seasonNamesList.add(SeasonData(1, "Stagione Attuale"))
        val extraSeasonEpisodes = if (seMatch != null) {
            val seId = seMatch.groupValues[1]
            val subTabs = extractSeasonTabUrls(htmlText, seId, url).take(4)
            coroutineScope {
                subTabs.mapIndexed { idx, (subUrl, label) ->
                    val sNum = idx + 2
                    async {
                        val subHtml = withTimeoutOrNull(8_000L) { getHtml(subUrl, MEDIASET_ORIGIN) } ?: return@async null
                        val eps = extractMediasetEpisodes(subHtml, seasonNumber = sNum, includeClips = false)
                        if (eps.isEmpty()) null else Triple(sNum, label, eps)
                    }
                }.awaitAll().filterNotNull()
            }
        } else emptyList()

        val allEpisodes = mutableListOf<Episode>()
        allEpisodes.addAll(currentFull)
        for ((sNum, sLabel, eps) in extraSeasonEpisodes) {
            seasonNamesList.add(SeasonData(sNum, sLabel))
            allEpisodes.addAll(eps)
        }
        if (currentClips.isNotEmpty()) {
            seasonNamesList.add(SeasonData(0, "Clip e Servizi"))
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

    internal fun extractSeasonTabUrls(htmlText: String, seId: String, baseUrl: String): List<Pair<String, String>> {
        val currentNorm = baseUrl.substringBefore('?').substringBefore('#').trimEnd('/')
        val basePath = runCatching { URI(currentNorm).path.trim('/') }.getOrDefault("")
        val showPrefix = basePath.split('/').take(2).joinToString("/").substringBefore("_$seId")
        val out = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        val seenSt = mutableSetOf<String>()
        val pat = Regex("""(/programmi-tv/[^"'\s\\<>]+_${Regex.escape(seId)},(ST\d{12}))""")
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

    internal fun extractMediasetEpisodes(
        htmlText: String,
        seasonNumber: Int = 1,
        includeClips: Boolean = MediasetSettings.showClips
    ): List<Episode> {
        val next = extractNextPayload(htmlText)
        val fullEpisodes = mutableListOf<Episode>()
        val clips = mutableListOf<Episode>()
        val seenGuids = mutableSetOf<String>()

        // 1. Rich metadata from __next_f payload (cardTitle sits BEFORE "guid", url sits AFTER)
        for (m in JSON_GUID_REGEX.findAll(next)) {
            val guid = m.groupValues[1].uppercase()
            if (!seenGuids.add(guid)) continue
            val pre = next.substring(maxOf(0, m.range.first - 1200), m.range.first)
            val post = next.substring(m.range.last + 1, minOf(next.length, m.range.last + 1800))

            val epType = readFirstJsonString(post, "editorialType")
            val isClip = epType.contains("clip", true) || CLIP_GUID_SUFFIX.containsMatchIn(guid)
            if (isClip && !includeClips) continue
            if (!isClip && seasonNumber == 0) continue

            val epUrl = JSON_URL_REGEX.find(post)?.groupValues?.get(1).orEmpty()
            val slugTitle = epUrl.takeIf { it.isNotBlank() }?.let { titleFromSlug(it) }.orEmpty()
            val cardTitle = readLastJsonString(pre, "cardTitle")
            val epMeta = readLastJsonString(pre, "cardEditorialMetadataV2")
            val epDesc = readFirstJsonString(post, "description")
            val finalTitle = cardTitle.ifBlank { slugTitle }.ifBlank { guid }
            val epOrigin = if (epUrl.contains("wittytv.it", true)) WITTY_ORIGIN else MEDIASET_ORIGIN

            val ep = newEpisode("mediaset:vod:$guid|$epOrigin", {
                this.name = if (epMeta.isNotBlank() && !finalTitle.contains(epMeta)) "$finalTitle ($epMeta)" else finalTitle
                this.season = if (isClip) 0 else seasonNumber
                this.episode = if (isClip) clips.size + 1 else fullEpisodes.size + 1
                this.description = epDesc.ifBlank { null }
            }, fix = false)
            if (isClip) clips.add(ep) else fullEpisodes.add(ep)
        }

        // 2. Supplement with anchor href containing a video GUID (Mediaset /video/ or wittytv.it)
        val doc = Jsoup.parse(htmlText, MEDIASET_ORIGIN)
        for (a in doc.select("a[href]")) {
            val href = a.attr("href")
            if (!href.contains("/video/") && !href.contains("wittytv.it/")) continue
            val guid = GUID_REGEX.find(href)?.groupValues?.get(1)?.uppercase() ?: continue
            if (!seenGuids.add(guid)) continue
            val isClip = CLIP_GUID_SUFFIX.containsMatchIn(guid)
            if (isClip && !includeClips) continue
            if (!isClip && seasonNumber == 0) continue
            val label = a.text().trim().ifBlank { titleFromSlug(href) }
            val epOrigin = if (href.contains("wittytv.it", true)) WITTY_ORIGIN else MEDIASET_ORIGIN
            val ep = newEpisode("mediaset:vod:$guid|$epOrigin", {
                this.name = label
                this.season = if (isClip) 0 else seasonNumber
                this.episode = if (isClip) clips.size + 1 else fullEpisodes.size + 1
            }, fix = false)
            if (isClip) clips.add(ep) else fullEpisodes.add(ep)
        }

        return fullEpisodes + clips
    }

    internal suspend fun loadWittyPage(url: String, htmlText: String): LoadResponse {
        val doc = Jsoup.parse(htmlText, WITTY_ORIGIN)
        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore("|")?.trim()
            ?: titleFromSlug(url)
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
        val desc = doc.selectFirst("meta[property=og:description]")?.attr("content")?.ifBlank { null }

        val pathSegs = runCatching { URI(url).path.trim('/').split('/').filter { it.isNotBlank() } }.getOrDefault(emptyList())
        val showPath = pathSegs.firstOrNull().orEmpty()
        val epLinks = doc.select("a[href]")
            .map { absUrl(it.attr("href"), WITTY_ORIGIN) to it.text().trim() }
            .filter { (href, _) ->
                showPath.isNotBlank() && href.startsWith("$WITTY_ORIGIN/$showPath/") && href.trimEnd('/') != url.trimEnd('/')
            }
            .distinctBy { it.first }

        // Top-level WittyTV show pages (/temptation-island/, /uomini-e-donne/) contain featured clip GUIDs,
        // so always treat them as TvSeries when episode/video links exist.
        if (pathSegs.size <= 1 && epLinks.isNotEmpty()) {
            val eps = epLinks.take(40).mapIndexed { i, (href, label) ->
                newEpisode("mediaset:witty:$href", {
                    this.name = label.ifBlank { titleFromSlug(href) }
                    this.season = 1
                    this.episode = i + 1
                }, fix = false)
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.plot = desc
                this.seasonNames = listOf(SeasonData(1, "WittyTV"))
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
            return resolveGuid(guid, originFor(match.url), isLive = false, label = match.title, pageUrl = match.url, callback = callback)
        }
        val eps = if (originFor(match.url) == WITTY_ORIGIN) {
            (loadWittyPage(match.url, htmlText) as? com.lagradost.cloudstream3.TvSeriesLoadResponse)?.episodes.orEmpty()
        } else {
            extractMediasetEpisodes(htmlText, seasonNumber = 1, includeClips = false)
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
            return resolveGuid(code, MEDIASET_ORIGIN, isLive = true, label = code, pageUrl = "", callback = callback)
        }
        if (cleanData.startsWith("mediaset:vod:")) {
            val payload = cleanData.removePrefix("mediaset:vod:")
            val guid = payload.substringBefore('|').trim().uppercase()
            val origin = payload.substringAfter('|', MEDIASET_ORIGIN).ifBlank { MEDIASET_ORIGIN }
            return resolveGuid(guid, origin, isLive = false, label = "Mediaset", pageUrl = "", callback = callback)
        }
        if (cleanData.startsWith("mediaset:witty:")) {
            val pageUrl = cleanData.removePrefix("mediaset:witty:").trim()
            val htmlText = getHtml(pageUrl, WITTY_ORIGIN) ?: return false
            val guid = extractGuid(htmlText) ?: return false
            return resolveGuid(guid, WITTY_ORIGIN, isLive = false, label = "WittyTV", pageUrl = pageUrl, callback = callback)
        }
        if (ownsUrl(cleanData)) {
            val origin = originFor(cleanData)
            val htmlText = getHtml(cleanData, origin) ?: return false
            val guid = extractGuid(htmlText) ?: return false
            return resolveGuid(guid, origin, isLive = false, label = "Mediaset", pageUrl = cleanData, callback = callback)
        }
        return super.loadLinks(data, isCasting, subtitleCallback, callback)
    }

    private suspend fun resolveGuid(
        idOrCode: String,
        origin: String,
        isLive: Boolean,
        label: String,
        pageUrl: String,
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
        val hlsUrl = fetchSmilSrc(
            selectorUrl = selectorUrl,
            bearer = session.bearer,
            formats = "M3U",
            assetTypes = "HR,browser,geoIT|geoNo:SD,browser,geoIT|geoNo:SS,browser,geoIT|geoNo",
            publicUrl = publicUrl,
            headers = mediaHdrs
        )?.first
        if (!hlsUrl.isNullOrBlank() && !hlsUrl.contains("sampleaes", true) && !hlsUrl.contains("fairplay", true)) {
            val master = runCatching { net.get(hlsUrl, headers = mediaHdrs, timeout = 15).text }.getOrNull().orEmpty()
            val firstVariant = master.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            val sampleText = if (firstVariant != null && !master.contains("#EXT-X-KEY")) {
                runCatching { net.get(absUrl(firstVariant, hlsUrl), headers = mediaHdrs, timeout = 15).text }.getOrNull().orEmpty()
            } else master
            if (master.contains("#EXTM3U") && !sampleText.contains("#EXT-X-KEY") && !sampleText.contains("SAMPLE-AES", true)) {
                val q = qualityFromHeight(bestHeight(master)).takeIf { it > 0 } ?: Qualities.P1080.value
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

        // 2. DASH (clear MPD OR native Widevine CENC MPD OR ClearKey MPD)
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
            val (mpdUrl, pid, aid) = dashRef
            val mpdText = runCatching { net.get(mpdUrl, headers = mediaHdrs, timeout = 15).text }.getOrNull().orEmpty()
            val hasWidevine = mpdText.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed", true) ||
                mpdText.contains("<ContentProtection", true)
            val hasClearKey = mpdText.contains("e2719d58-a985-b3c9-781a-b030af78d30e", true)

            if (!hasWidevine && !hasClearKey && mpdText.isNotBlank()) {
                callback(
                    newExtractorLink(name, "$label · DASH", mpdUrl, ExtractorLinkType.DASH) {
                        this.headers = mediaHdrs
                        this.referer = "$origin/"
                        this.quality = Qualities.P1080.value
                    }
                )
                emitted++
            } else if (hasWidevine && pid.isNotBlank() && aid.isNotBlank()) {
                val licenseUrl = "$LICENSE_URL?releasePid=${enc(pid)}" +
                    "&account=${enc("http://access.auth.theplatform.com/data/Account/$aid")}" +
                    "&schema=1.0&token=${enc(session.bearer)}"
                callback(
                    newDrmExtractorLink(
                        source = name,
                        name = "$label · DASH Widevine",
                        url = mpdUrl,
                        type = ExtractorLinkType.DASH,
                        uuid = WIDEVINE_DRM_UUID
                    ) {
                        this.licenseUrl = licenseUrl
                        this.headers = mediaHdrs
                        this.referer = "$origin/"
                        this.quality = Qualities.P1080.value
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

    internal data class SmilRef(val first: String, val pid: String, val aid: String)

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
        return parseSmilDocument(smil, preferredGuid)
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
        private const val LOGIN_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/idm/anonymous/login/v2.0"
        private const val PLAYBACK_URL = "https://api-ott-prod-fe.mediaset.net/PROD/play/playback/check/v2.0"
        private const val LICENSE_URL = "https://widevine.entitlement.theplatform.eu/wv/web/ModularDrm/getRawWidevineLicense"
        private const val DEFAULT_ASSET_TYPES =
            "HR,browser,widevine,geoIT|geoNo:HR,browser,geoIT|geoNo:" +
                "SD,browser,widevine,geoIT|geoNo:SD,browser,geoIT|geoNo:" +
                "SS,browser,widevine,geoIT|geoNo:SS,browser,geoIT|geoNo"

        private const val INDEX_TTL_MS = 30 * 60_000L
        private const val ROWS_TTL_MS = 20 * 60_000L

        private val GUID_REGEX = Regex("\\b(F[A-Z0-9]{15})\\b", RegexOption.IGNORE_CASE)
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
            Regex("""\b(F[A-Z0-9]{15})\b""", RegexOption.IGNORE_CASE)
        )

        private val WITTY_SKIP_PATHS = setOf(
            "video", "programmi", "casting", "cookie-policy", "privacy-policy", "contatti"
        )
    }
}
