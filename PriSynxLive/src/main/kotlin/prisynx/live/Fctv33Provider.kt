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
import okhttp3.Interceptor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class Fctv33Provider : MainAPI() {
    override var mainUrl = "https://www.fctv33go.skin"
    override var name = "FCTV33 Live"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "it"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val vpnStatus = VPNStatus.None

    companion object {
        private const val PREFIX = "https://www.fctv33go.skin/_cs/"
        private const val FALLBACK_POSTER =
            "https://i.imgur.com/TAF0zkn.jpeg"
        private val ROME = TimeZone.getTimeZone("Europe/Rome")
        private fun fmt(t: Long) =
            SimpleDateFormat("HH:mm", Locale.ITALIAN).apply { timeZone = ROME }.format(Date(t))
    }

    private fun isLiveNow(m: Fctv33Engine.FctvMatch, now: Long = System.currentTimeMillis()): Boolean =
        m.startMs > 0L && now >= m.startMs && (now - m.startMs) < 4L * 3600_000L

    private fun card(m: Fctv33Engine.FctvMatch): SearchResponse {
        val live = isLiveNow(m)
        val prefix = if (live) "🔴" else "🕒"
        val label = if (m.startMs > 0) "$prefix ${fmt(m.startMs)} · ${m.title}" else "$prefix ${m.title}"
        return newLiveSearchResponse(label, "$PREFIX${m.sportType}/${m.id}", TvType.Live, false) {
            posterUrl = FALLBACK_POSTER
        }
    }

    private fun parseRef(url: String): Pair<Int, String> {
        val parts = url.substringAfter(PREFIX, "").split('/', limit = 2)
        return (parts.getOrNull(0)?.toIntOrNull() ?: 1) to parts.getOrElse(1) { "" }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val rows = Fctv33Engine.fetchLiveMatches()
            .groupBy { it.sportName }
            .entries
            .sortedByDescending { if (it.key == "Calcio") 10000 else it.value.size }
            .map { (sport, list) ->
                val emoji = when (sport) {
                    "Calcio" -> "⚽"
                    "Basket" -> "🏀"
                    "Tennis" -> "🎾"
                    "Motori" -> "🏎️"
                    "Football" -> "🏈"
                    "Hockey" -> "🏒"
                    "Combattimento" -> "🥊"
                    else -> "🏆"
                }
                val sorted = list.sortedBy { if (it.startMs > 0L) it.startMs else Long.MAX_VALUE }
                HomePageList("$emoji $sport", sorted.map(::card), false)
            }
        return newHomePageResponse(rows, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return Fctv33Engine.fetchLiveMatches().filter {
            it.title.lowercase().contains(q) || it.league.lowercase().contains(q) || it.sportName.lowercase().contains(q)
        }.map(::card)
    }

    override suspend fun load(url: String): LoadResponse {
        val (st, id) = parseRef(url)
        val m = Fctv33Engine.fetchLiveMatches().find { it.id == id && it.sportType == st }
        val title = m?.title ?: "FCTV33 Live $id"
        return newLiveStreamLoadResponse(title, url, url) {
            posterUrl = FALLBACK_POSTER
            plot = buildString {
                if (m != null && isLiveNow(m)) append("🔴 IN DIRETTA ORA<br>")
                else if (m != null && m.startMs > 0) append("🕒 INIZIO ${fmt(m.startMs)}<br>")
                if (!m?.league.isNullOrBlank()) append("🏆 ${m!!.league}<br>")
                append("📺 ${m?.sportName ?: "Sport"}")
            }
            tags = listOfNotNull("Live", m?.sportName, m?.league?.takeIf { it.isNotBlank() })
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (st, id) = parseRef(data)
        val channels = Fctv33Engine.fetchMatchChannels(id, st)
        var emitted = 0
        for (ch in channels.take(15)) {
            val resolved = Fctv33Engine.resolveStream(id, ch.streamId, st, ch.siteType) ?: continue
            callback(
                newExtractorLink(
                    source = name,
                    name = "${ch.name} · HLS",
                    url = resolved.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = resolved.referer
                    this.headers = resolved.headers
                    this.quality = Qualities.P1080.value
                }
            )
            emitted++
        }
        return emitted > 0
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor =
        Fctv33Engine.segmentInterceptor()
}
