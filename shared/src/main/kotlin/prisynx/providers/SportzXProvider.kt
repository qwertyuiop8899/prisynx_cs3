package prisynx.providers

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Prerelease
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import prisynx.providers.sportzx.SportzXEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * CloudStream Provider for SportzX Live Sports.
 *
 * Supports live events categorized by sport, multiple alternative broadcast channels per event,
 * native ClearKey DASH hardware decryption via ExoPlayer, and header-gated HLS streams.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class, Prerelease::class)
class SportzXProvider : MainAPI() {
    override var mainUrl = "https://es.bandspx.com"
    override var name = "SportzX Live"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "it"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val vpnStatus = VPNStatus.None

    companion object {
        private const val PREFIX = "sportzx:"
        private const val FALLBACK_POSTER =
            "https://raw.githubusercontent.com/qwertyuiop8899/tvvoo/main/public/tvvoo.png"

        private var cachedEvents: List<SportzXEngine.SportzEvent> = emptyList()
        private var lastFetchTime: Long = 0
    }

    private suspend fun getEvents(): List<SportzXEngine.SportzEvent> {
        val now = System.currentTimeMillis()
        if (cachedEvents.isNotEmpty() && now - lastFetchTime < 90_000) {
            return cachedEvents
        }
        val list = SportzXEngine.fetchEvents()
        if (list.isNotEmpty()) {
            cachedEvents = list
            lastFetchTime = now
        }
        return list
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val events = getEvents()

        val liveList = mutableListOf<SearchResponse>()
        val motorsList = mutableListOf<SearchResponse>()
        val footballList = mutableListOf<SearchResponse>()
        val tennisList = mutableListOf<SearchResponse>()
        val basketballList = mutableListOf<SearchResponse>()
        val combatList = mutableListOf<SearchResponse>()
        val upcomingList = mutableListOf<SearchResponse>()
        val otherList = mutableListOf<SearchResponse>()

        events.forEach { ev ->
            val card = newLiveSearchResponse(
                if (ev.isLive) "🔴 ${ev.title}" else ev.title,
                "$PREFIX${ev.id}"
            ) {
                this.posterUrl = ev.image ?: FALLBACK_POSTER
            }

            if (ev.isLive) liveList.add(card) else upcomingList.add(card)

            val cat = ev.category.lowercase()
            when {
                cat.contains("motor") || cat.contains("f1") || cat.contains("motogp") || cat.contains("racing") -> motorsList.add(card)
                cat.contains("football") || cat.contains("soccer") || cat.contains("calcio") -> footballList.add(card)
                cat.contains("tennis") -> tennisList.add(card)
                cat.contains("basketball") || cat.contains("basket") || cat.contains("nba") -> basketballList.add(card)
                cat.contains("combat") || cat.contains("ufc") || cat.contains("boxe") || cat.contains("mma") -> combatList.add(card)
                else -> otherList.add(card)
            }
        }

        val rows = listOfNotNull(
            HomePageList("🔴 In Onda Adesso (Live Now)", liveList).takeIf { liveList.isNotEmpty() },
            HomePageList("🏎️ Motori (F1, MotoGP, WEC)", motorsList).takeIf { motorsList.isNotEmpty() },
            HomePageList("⚽ Calcio", footballList).takeIf { footballList.isNotEmpty() },
            HomePageList("🎾 Tennis", tennisList).takeIf { tennisList.isNotEmpty() },
            HomePageList("🏀 Basket", basketballList).takeIf { basketballList.isNotEmpty() },
            HomePageList("🥊 Sport da Combattimento", combatList).takeIf { combatList.isNotEmpty() },
            HomePageList("📅 Prossimi Eventi", upcomingList).takeIf { upcomingList.isNotEmpty() },
            HomePageList("Tutti gli Eventi", otherList).takeIf { otherList.isNotEmpty() }
        )

        return newHomePageResponse(rows, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim().lowercase()
        return getEvents().filter {
            it.title.lowercase().contains(clean) ||
                it.category.lowercase().contains(clean) ||
                it.eventName.lowercase().contains(clean)
        }.map { ev ->
            newLiveSearchResponse(
                if (ev.isLive) "🔴 ${ev.title}" else ev.title,
                "$PREFIX${ev.id}"
            ) {
                this.posterUrl = ev.image ?: FALLBACK_POSTER
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val eventId = url.removePrefix(PREFIX)
        val ev = getEvents().find { it.id == eventId }

        val title = ev?.title ?: "Evento Sportivo #$eventId"
        val timeFormatted = ev?.let {
            val sdf = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALIAN)
            sdf.format(Date(it.startTime))
        } ?: ""

        val plotText = buildString {
            if (ev?.isLive == true) append("🔴 EVENTO IN CORSO (LIVE)\n\n")
            if (ev?.eventName?.isNotBlank() == true) append("🏆 Dettagli: ${ev.eventName}\n")
            if (ev?.category?.isNotBlank() == true) append("🏷️ Categoria: ${ev.category}\n")
            if (timeFormatted.isNotBlank()) append("🕒 Orario inizio: $timeFormatted\n")
            append("\nCanali disponibili selezionabili direttamente nel player video.")
        }

        return newLiveStreamLoadResponse(title, url, url) {
            this.posterUrl = ev?.image ?: FALLBACK_POSTER
            this.plot = plotText
            this.tags = listOfNotNull(
                if (ev?.isLive == true) "Live Now" else "Upcoming",
                ev?.category
            )
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val eventId = data.removePrefix(PREFIX)
        val channels = try {
            SportzXEngine.fetchChannels(eventId)
        } catch (e: Exception) {
            emptyList()
        }

        if (channels.isEmpty()) return false

        var emitted = 0
        channels.forEach { ch ->
            val rawLink = ch.link?.trim() ?: return@forEach
            val parsed = SportzXEngine.parseLink(rawLink)
            if (parsed.url.isBlank()) return@forEach

            val channelTitle = ch.title?.trim() ?: "Canale ${emitted + 1}"
            val api = ch.api?.trim() ?: ""
            val isClearKey = api.contains(":")
            val isDash = parsed.url.contains(".mpd", ignoreCase = true)

            val reqHeaders = mutableMapOf<String, String>()
            reqHeaders["User-Agent"] = parsed.headers["user-agent"] ?: SportzXEngine.BROWSER_UA
            val explicitRef = parsed.headers["referer"]
            if (!explicitRef.isNullOrBlank()) {
                reqHeaders["Referer"] = explicitRef
                reqHeaders["Origin"] = explicitRef
            } else {
                when {
                    parsed.url.contains("vivo155.com", ignoreCase = true) -> {
                        reqHeaders["Referer"] = "https://player.online909.com/"
                        reqHeaders["Origin"] = "https://player.online909.com/"
                    }
                    parsed.url.contains("hereisman.net", ignoreCase = true) -> {
                        reqHeaders["Referer"] = "https://gooz.aapmains.net"
                        reqHeaders["Origin"] = "https://gooz.aapmains.net"
                    }
                }
            }

            if (isClearKey && isDash) {
                // ClearKey DASH Stream: native ExoPlayer local decryption
                val parts = api.split(":")
                val kid = parts.getOrNull(0)?.trim()
                val key = parts.getOrNull(1)?.trim()

                if (!kid.isNullOrEmpty() && !key.isNullOrEmpty()) {
                    callback(
                        newDrmExtractorLink(
                            source = this.name,
                            name = "$channelTitle · DASH [ClearKey]",
                            url = parsed.url,
                            type = ExtractorLinkType.DASH,
                            uuid = CLEARKEY_DRM_UUID
                        ) {
                            this.kid = kid
                            this.key = key
                            this.kty = "oct"
                            this.headers = reqHeaders
                            this.quality = Qualities.P1080.value
                        }
                    )
                    emitted++
                }
            } else {
                // Direct HLS (.m3u8) or plain MP4
                val type = if (isDash) ExtractorLinkType.DASH
                else if (parsed.url.contains(".m3u8", ignoreCase = true)) ExtractorLinkType.M3U8
                else ExtractorLinkType.VIDEO

                callback(
                    newExtractorLink(
                        source = this.name,
                        name = "$channelTitle · ${if (type == ExtractorLinkType.M3U8) "HLS" else "Stream"}",
                        url = parsed.url,
                        type = type
                    ) {
                        this.headers = reqHeaders
                        this.quality = Qualities.P1080.value
                    }
                )
                emitted++
            }
        }

        return emitted > 0
    }
}
