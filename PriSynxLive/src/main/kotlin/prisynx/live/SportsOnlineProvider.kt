package prisynx.live

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * SportsOnline (sportsonline.st): parses prog.txt + 247.txt and resolves
 * `_econfig` HLS streams reusing [MatchoraEngine.resolveEconfig].
 */
class SportsOnlineProvider : MainAPI() {
    override var mainUrl = BASE
    override var name = "SportsOnline"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "it"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val vpnStatus = VPNStatus.None

    private data class EventLink(val label: String, val url: String, val isItalian: Boolean)
    private data class EventItem(
        val id: String,
        val day: String,
        val time: String,
        val title: String,
        val links: List<EventLink>
    )

    companion object {
        const val BASE = "https://sportsonline.st"
        private const val PROG_URL = "$BASE/prog.txt"
        private const val CHANNELS_247_URL = "https://sportsonliinne.click/247.txt"
        private const val DATA_PREFIX = "https://sportsonline.st/_cs/"
        private const val FALLBACK_POSTER = "https://i.imgur.com/TAF0zkn.jpeg"
        private const val CACHE_TTL_MS = 120_000L

        private val DAYS = setOf("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY")
        private val LANG_LINE_RE = Regex("^([A-Z]{2,5}\\d+)\\s+(.+)$")
        private val EVENT_LINE_RE = Regex("^(\\d{1,2}:\\d{2})\\s+(.+?)\\s*\\|\\s*(https?://\\S+)$")
        private val CH247_LINE_RE = Regex("^(.+?)\\s+-\\s+(https?://\\S+)$")

        @Volatile
        private var cache: Pair<Long, Pair<List<EventItem>, List<EventItem>>>? = null
        private val byId = ConcurrentHashMap<String, EventItem>()

        private val http by lazy {
            (runCatching { app.baseClient }.getOrNull() ?: OkHttpClient()).newBuilder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        private fun getText(url: String): String? {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", MatchoraEngine.UA)
                .header("Referer", "$BASE/")
                .build()
            return try {
                http.newCall(req).execute().use { res ->
                    if (res.code in 200..299) res.body?.string()?.removePrefix("\uFEFF") else null
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private suspend fun fetchSchedule(): Pair<List<EventItem>, List<EventItem>> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cache?.takeIf { now - it.first < CACHE_TTL_MS }?.let { return@withContext it.second }

        val progText = getText("$PROG_URL?v=$now").orEmpty()
        val ch247Text = getText(CHANNELS_247_URL).orEmpty()

        val langByCode = HashMap<String, String>()
        var currentDay = "Oggi"
        val grouped = LinkedHashMap<String, Pair<Triple<String, String, String>, MutableList<EventLink>>>()

        for (raw in progText.lineSequence()) {
            val line = raw.trim()
            if (line.isBlank()) continue
            val upper = line.uppercase()
            if (upper in DAYS) {
                currentDay = line.lowercase().replaceFirstChar { it.uppercase() }
                langByCode.clear()
                continue
            }
            LANG_LINE_RE.matchEntire(line)?.let { m ->
                langByCode[m.groupValues[1].uppercase()] = m.groupValues[2].trim()
                return@let
            }
            val em = EVENT_LINE_RE.matchEntire(line) ?: continue
            val time = em.groupValues[1]
            val title = em.groupValues[2].trim()
            val url = em.groupValues[3].trim()
            val slug = url.substringAfterLast('/').substringBefore('.').uppercase()
            val lang = langByCode[slug].orEmpty()
            val isIt = lang.contains("ITALIAN", ignoreCase = true)
            val label = buildString {
                append(slug.ifBlank { "HD" })
                if (lang.isNotBlank()) append(" · ").append(lang)
                if (isIt) append(" 🇮🇹")
            }
            val key = "${currentDay.lowercase()}|$time|${title.lowercase()}"
            val entry = grouped.getOrPut(key) {
                Triple(currentDay, time, title) to mutableListOf()
            }
            if (entry.second.none { it.url == url }) {
                entry.second.add(EventLink(label, url, isIt))
            }
        }

        val events = grouped.entries.mapIndexed { idx, (_, pair) ->
            val (meta, links) = pair
            val sortedLinks = links.sortedByDescending { it.isItalian }
            val item = EventItem(
                id = "ev_$idx",
                day = meta.first,
                time = meta.second,
                title = meta.third,
                links = sortedLinks
            )
            byId[item.id] = item
            item
        }

        val channels247 = ch247Text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val m = CH247_LINE_RE.matchEntire(line) ?: return@mapNotNull null
                val name = m.groupValues[1].trim()
                val url = m.groupValues[2].trim()
                val isIt = name.contains("ITAL", ignoreCase = true)
                name to EventLink(name, url, isIt)
            }
            .mapIndexed { idx, (name, link) ->
                val item = EventItem(
                    id = "ch_$idx",
                    day = "24/7",
                    time = "LIVE",
                    title = name,
                    links = listOf(link)
                )
                byId[item.id] = item
                item
            }
            .toList()

        val result = events to channels247
        if (events.isNotEmpty() || channels247.isNotEmpty()) {
            cache = now to result
        }
        result
    }

    private fun card(item: EventItem): SearchResponse {
        val flag = if (item.links.any { it.isItalian }) " 🇮🇹" else ""
        val prefix = if (item.time == "LIVE") "📺" else "🕒 ${item.time}"
        return newLiveSearchResponse("$prefix · ${item.title}$flag", "$DATA_PREFIX${item.id}", TvType.Live, false) {
            posterUrl = FALLBACK_POSTER
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val (events, channels247) = fetchSchedule()
        val rows = mutableListOf<HomePageList>()
        val itaEvents = events.filter { ev -> ev.links.any { it.isItalian } }
        if (LiveSettings.soItalian && itaEvents.isNotEmpty()) {
            rows += HomePageList("🇮🇹 Sport in Italiano (SportsOnline)", itaEvents.map(::card), false)
        }
        if (LiveSettings.soAllDays) {
            events.groupBy { it.day }.forEach { (day, list) ->
                if (list.isNotEmpty()) {
                    rows += HomePageList("📅 $day (SportsOnline)", list.map(::card), false)
                }
            }
        }
        if (LiveSettings.soChannels247 && channels247.isNotEmpty()) {
            rows += HomePageList("📺 Canali 24/7 (SportsOnline)", channels247.map(::card), false)
        }
        return newHomePageResponse(rows, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return emptyList()
        val (events, channels247) = fetchSchedule()
        return (events + channels247)
            .filter { it.title.lowercase().contains(q) || it.day.lowercase().contains(q) }
            .map(::card)
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfter(DATA_PREFIX, "").trim()
        if (byId[id] == null) fetchSchedule()
        val item = byId[id]
        val title = item?.title ?: "Evento SportsOnline"
        val plot = item?.let {
            "${it.day} · ${it.time}\nServer disponibili: ${it.links.joinToString(", ") { l -> l.label }}"
        } ?: "Evento live su SportsOnline"
        return newLiveStreamLoadResponse(title, url, id) {
            this.posterUrl = FALLBACK_POSTER
            this.plot = plot
            this.tags = listOfNotNull("Live", "SportsOnline", item?.day)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = data.trim()
        if (byId[id] == null) fetchSchedule()
        val item = byId[id] ?: return false
        var emitted = false
        coroutineScope {
            item.links.take(8).map { link ->
                async(Dispatchers.IO) {
                    val stream = MatchoraEngine.resolveEconfig(link.url, "$BASE/") ?: return@async null
                    link to stream
                }
            }.awaitAll().filterNotNull().forEach { (link, stream) ->
                callback(
                    newExtractorLink(
                        source = name,
                        name = "${link.label} · SportsOnline",
                        url = stream.m3u8Url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.quality = Qualities.Unknown.value
                        this.referer = stream.referer
                        this.headers = mapOf(
                            "User-Agent" to MatchoraEngine.UA,
                            "Referer" to stream.referer,
                            "Origin" to stream.origin,
                            "Accept" to "*/*"
                        )
                    }
                )
                emitted = true
            }
        }
        return emitted
    }
}
