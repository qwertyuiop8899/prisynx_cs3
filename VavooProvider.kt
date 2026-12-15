package prisynx.providers

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LiveSearchResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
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
import java.util.UUID

/**
 * Native Vavoo Live TV Provider for CloudStream.
 *
 * Implements client-side authentication via Vypn app ping (no external IP-switching proxy needed),
 * channel cover mapping from TvVoo, and direct HLS .m3u8 playback.
 */
class VavooProvider : MainAPI() {
    override var mainUrl = "https://vavoo.to"
    override var name = "Vavoo Live"
    override val supportedTypes = setOf(TvType.Live)
    override var lang = "it"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val vpnStatus = VPNStatus.None

    companion object {
        private const val VAP_PING = "https://www.vypn.net/api/app/ping"
        private const val VAVOO_CATALOG = "https://vavoo.to/mediahubmx-catalog.json"
        private const val VAVOO_RESOLVE = "https://vavoo.to/mediahubmx-resolve.json"

        private const val TVVOO_COVER_MAP_URL =
            "https://raw.githubusercontent.com/qwertyuiop8899/tvvoo/main/src/tvvoo-cover-maps.generated.json"
        private const val TVVOO_FALLBACK_LOGO =
            "https://raw.githubusercontent.com/qwertyuiop8899/tvvoo/main/public/tvvoo.png"

        private const val PING_UA =
            "electron-fetch/1.0 electron (+https://github.com/arantes555/electron-fetch)"
        private const val API_UA = "okhttp/4.11.0"
        private const val RESOLVE_UA = "MediaHubMX/2"
        private const val STREAM_UA = "VAVOO/2.6"

        private val json: ObjectMapper = jacksonObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

        private var cachedSig: String? = null
        private var sigExpiryMs: Long = 0

        private var coverMap: Map<String, String>? = null
        private var cachedChannels: List<VavooChannel> = emptyList()
    }

    // --- Authentication ---
    private suspend fun getSignature(): String? {
        val now = System.currentTimeMillis()
        if (cachedSig != null && now < sigExpiryMs) {
            return cachedSig
        }

        return try {
            val uniqueId = UUID.randomUUID().toString().replace("-", "").take(16)
            val body = mapOf(
                "token" to "",
                "reason" to "app-focus",
                "locale" to "de",
                "theme" to "dark",
                "metadata" to mapOf(
                    "device" to mapOf("type" to "phone", "uniqueId" to uniqueId),
                    "os" to mapOf("name" to "android", "version" to "14", "abis" to listOf("arm64-v8a"), "host" to "android"),
                    "app" to mapOf("platform" to "android"),
                    "version" to mapOf("package" to "net.vypn.app", "binary" to "1.4.1", "js" to "1.4.1")
                ),
                "appFocusTime" to 0,
                "playerActive" to false,
                "playDuration" to 0,
                "devMode" to false,
                "hasAddon" to true,
                "castConnected" to false,
                "package" to "net.vypn.app",
                "version" to "1.4.1",
                "process" to "app",
                "firstAppStart" to (now - 86400000),
                "lastAppStart" to now,
                "ipLocation" to null,
                "adblockEnabled" to true,
                "migrationApplied" to false,
                "migrationTargetInstalled" to false,
                "proxy" to mapOf("supported" to listOf("ss"), "engine" to "Mu", "ssVersion" to "2022", "enabled" to false, "autoServer" to true, "id" to ""),
                "iap" to mapOf("supported" to false, "error" to "")
            )

            val resp = app.post(
                VAP_PING,
                json = body,
                headers = mapOf(
                    "User-Agent" to PING_UA,
                    "Content-Type" to "application/json; charset=utf-8",
                    "Accept" to "application/json",
                    "Accept-Language" to "de"
                )
            ).text

            val tree = json.readTree(resp)
            val sig = tree.path("addonSig").asText("").ifBlank { null }
            if (sig != null) {
                cachedSig = sig
                sigExpiryMs = now + (90 * 60 * 1000) // Valid for 90 minutes
            }
            sig
        } catch (e: Exception) {
            null
        }
    }

    // --- Cover Mapping from TvVoo ---
    private suspend fun getCoverMap(): Map<String, String> {
        coverMap?.let { return it }
        return try {
            val resp = app.get(TVVOO_COVER_MAP_URL).text
            val tree = json.readTree(resp)
            val itaMapNode = tree.path("ita_portrait_map")
            val map = mutableMapOf<String, String>()
            itaMapNode.fields().forEach { (k, v) ->
                map[k] = v.asText()
            }
            coverMap = map
            map
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun normalizeSlug(name: String): String =
        name.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')

    private fun resolveChannelCover(channelName: String, fallbackLogo: String?, map: Map<String, String>): String {
        val slug = normalizeSlug(channelName)
        map[slug]?.let { return it }
        val stripped = slug.replace(Regex("-(d|mpd|fhd|hd|sd|c)$"), "")
        map[stripped]?.let { return it }
        return fallbackLogo?.takeIf { it.isNotBlank() } ?: TVVOO_FALLBACK_LOGO
    }

    // --- Catalog ---
    private suspend fun fetchItalyChannels(): List<VavooChannel> {
        val sig = getSignature() ?: return emptyList()
        val covers = getCoverMap()

        val reqBody = mapOf(
            "language" to "de",
            "region" to "AT",
            "catalogId" to "iptv",
            "id" to "iptv",
            "adult" to false,
            "search" to "",
            "sort" to "name",
            "filter" to mapOf("group" to "Italy"),
            "cursor" to 0,
            "clientVersion" to "3.1.0"
        )

        return try {
            val resp = app.post(
                VAVOO_CATALOG,
                json = reqBody,
                headers = mapOf(
                    "User-Agent" to API_UA,
                    "Content-Type" to "application/json; charset=utf-8",
                    "Accept" to "application/json",
                    "mediahubmx-signature" to sig
                )
            ).text

            val tree = json.readTree(resp)
            val items = tree.path("items")
            val list = mutableListOf<VavooChannel>()
            items.forEach { node ->
                val chName = node.path("name").asText("")
                val chUrl = node.path("url").asText("")
                val nativeLogo = node.path("logo").asText("").ifBlank { null }
                if (chName.isNotBlank() && chUrl.isNotBlank()) {
                    val cover = resolveChannelCover(chName, nativeLogo, covers)
                    list.add(VavooChannel(name = chName, url = chUrl, logo = cover))
                }
            }
            cachedChannels = list
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val channels = if (cachedChannels.isEmpty()) fetchItalyChannels() else cachedChannels

        // Group into intuitive categories based on name keywords
        val entertainment = mutableListOf<SearchResponse>()
        val cinema = mutableListOf<SearchResponse>()
        val sport = mutableListOf<SearchResponse>()
        val documentari = mutableListOf<SearchResponse>()
        val bambini = mutableListOf<SearchResponse>()
        val altri = mutableListOf<SearchResponse>()

        channels.forEach { ch ->
            val card = newLiveSearchResponse(ch.name, ch.url) {
                this.posterUrl = ch.logo
            }
            val lower = ch.name.lowercase()
            when {
                lower.contains("sky cinema") || lower.contains("cinema") || lower.contains("movie") -> cinema.add(card)
                lower.contains("sport") || lower.contains("calcio") || lower.contains("dazn") || lower.contains("motogp") || lower.contains("f1") -> sport.add(card)
                lower.contains("doc") || lower.contains("discovery") || lower.contains("history") || lower.contains("nat geo") -> documentari.add(card)
                lower.contains("cartoon") || lower.contains("boing") || lower.contains("disney") || lower.contains("nick") -> bambini.add(card)
                lower.contains("rai") || lower.contains("mediaset") || lower.contains("canale 5") || lower.contains("italia 1") || lower.contains("la7") -> entertainment.add(card)
                else -> altri.add(card)
            }
        }

        val rows = listOfNotNull(
            HomePageList("Nazionali & Intrattenimento", entertainment).takeIf { entertainment.isNotEmpty() },
            HomePageList("Cinema", cinema).takeIf { cinema.isNotEmpty() },
            HomePageList("Sport", sport).takeIf { sport.isNotEmpty() },
            HomePageList("Documentari", documentari).takeIf { documentari.isNotEmpty() },
            HomePageList("Bambini & Ragazzi", bambini).takeIf { bambini.isNotEmpty() },
            HomePageList("Tutti i Canali", altri).takeIf { altri.isNotEmpty() }
        )

        return newHomePageResponse(rows, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val channels = if (cachedChannels.isEmpty()) fetchItalyChannels() else cachedChannels
        val cleanQuery = query.trim().lowercase()
        return channels.filter { it.name.lowercase().contains(cleanQuery) }.map { ch ->
            newLiveSearchResponse(ch.name, ch.url) {
                this.posterUrl = ch.logo
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val channels = if (cachedChannels.isEmpty()) fetchItalyChannels() else cachedChannels
        val channel = channels.find { it.url == url } ?: VavooChannel(url.substringAfterLast("/"), url, TVVOO_FALLBACK_LOGO)

        return newLiveStreamLoadResponse(channel.name, url, url) {
            this.posterUrl = channel.logo
            this.plot = "Canale Live TV da Vavoo.\nRiproduzione diretta in streaming HLS."
            this.tags = listOf("Live", "Vavoo", "Italia")
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val sig = getSignature() ?: return false
        val resolveBody = mapOf(
            "language" to "de",
            "region" to "AT",
            "url" to data,
            "clientVersion" to "3.1.0"
        )

        return try {
            val resp = app.post(
                VAVOO_RESOLVE,
                json = resolveBody,
                headers = mapOf(
                    "User-Agent" to RESOLVE_UA,
                    "Content-Type" to "application/json; charset=utf-8",
                    "Accept" to "application/json",
                    "mediahubmx-signature" to sig
                )
            ).text

            val tree = json.readTree(resp)
            val streamUrl = if (tree.isArray && tree.size() > 0) {
                tree[0].path("url").asText("").ifBlank { null }
            } else null

            if (streamUrl != null) {
                callback(
                    newExtractorLink(
                        source = this.name,
                        name = "Vavoo Live HLS",
                        url = streamUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.headers = mapOf("User-Agent" to STREAM_UA)
                        this.quality = Qualities.P1080.value
                    }
                )
                true
            } else {
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    data class VavooChannel(
        @JsonProperty("name") val name: String,
        @JsonProperty("url") val url: String,
        @JsonProperty("logo") val logo: String?
    )
}
