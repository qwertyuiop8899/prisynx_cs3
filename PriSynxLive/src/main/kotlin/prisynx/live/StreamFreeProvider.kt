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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLDecoder
import java.net.URLEncoder

class StreamFreeProvider : MainAPI() {
    override var mainUrl = "https://strmfree.pk"
    override var name = "StreamFree Live"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "it"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val vpnStatus = VPNStatus.None

    companion object {
        private const val PREFIX = "https://strmfree.pk/_cs/"
        private const val FALLBACK_POSTER =
            "https://raw.githubusercontent.com/qwertyuiop8899/tvvoo/main/public/tvvoo.png"

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

        private fun encodeRef(ev: StreamFreeEngine.StreamFreeEvent) =
            "$PREFIX${enc(ev.category)}/${enc(ev.key)}"

        private fun parseRef(url: String): Pair<String, String> {
            val rest = url.substringAfter(PREFIX, "")
            val parts = rest.split('/', limit = 2)
            return if (parts.size == 2) dec(parts[0]) to dec(parts[1]) else "soccer" to dec(rest)
        }

        private fun catLabel(cat: String) = when (cat.lowercase()) {
            "soccer", "football" -> "⚽ Calcio"
            "basketball", "nba" -> "🏀 Basket"
            "motorsport", "f1", "motogp" -> "🏎️ Motori"
            "tennis" -> "🎾 Tennis"
            "nfl", "american-football" -> "🏈 Football"
            "hockey", "nhl" -> "🏒 Hockey"
            "ufc", "boxing", "mma", "fighting" -> "🥊 Combattimento"
            else -> "🏆 ${cat.replaceFirstChar { it.uppercase() }}"
        }
    }

    private fun card(ev: StreamFreeEventAlias): SearchResponse {
        val label = if (ev.isLive) "🔴 ${ev.title}" else ev.title
        return newLiveSearchResponse(label, encodeRef(ev), TvType.Live, false) {
            posterUrl = ev.poster ?: FALLBACK_POSTER
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val all = StreamFreeEngine.fetchEvents()
        val rows = mutableListOf<HomePageList>()
        val live = all.filter { it.isLive }
        if (live.isNotEmpty()) {
            rows += HomePageList("🔴 In Diretta Ora", live.map(::card), false)
        }
        all.groupBy { it.category }.entries
            .sortedByDescending { if (it.key.equals("soccer", true)) 10000 else it.value.size }
            .forEach { (cat, evs) -> rows += HomePageList(catLabel(cat), evs.map(::card), false) }
        return newHomePageResponse(rows, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return StreamFreeEngine.fetchEvents().filter {
            it.title.lowercase().contains(q) || it.category.lowercase().contains(q)
        }.map(::card)
    }

    override suspend fun load(url: String): LoadResponse {
        val (cat, key) = parseRef(url)
        val ev = StreamFreeEngine.fetchEvents().find { it.key == key }
        val title = ev?.title ?: key
        return newLiveStreamLoadResponse(title, url, url) {
            posterUrl = ev?.poster ?: FALLBACK_POSTER
            backgroundPosterUrl = ev?.poster
            plot = buildString {
                if (ev?.isLive == true) append("🔴 IN DIRETTA ORA<br>")
                append("🏆 ${ev?.category ?: cat}")
                if (!ev?.timeLabel.isNullOrBlank()) append("<br>🕒 ${ev!!.timeLabel}")
            }
            tags = listOfNotNull(if (ev?.isLive == true) "Live" else null, ev?.category ?: cat)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (cat, key) = parseRef(data)
        val streams = StreamFreeEngine.resolveStreams(key, cat)
        for (s in streams) {
            val q = when {
                s.label.contains("1080") -> Qualities.P1080.value
                s.label.contains("720") -> Qualities.P720.value
                else -> Qualities.P480.value
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = "${s.label} · HLS",
                    url = s.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = s.referer
                    this.headers = mapOf(
                        "User-Agent" to StreamFreeEngine.UA,
                        "Referer" to s.referer,
                        "Origin" to s.origin
                    )
                    this.quality = q
                }
            )
        }
        return streams.isNotEmpty()
    }
}

private typealias StreamFreeEventAlias = StreamFreeEngine.StreamFreeEvent
