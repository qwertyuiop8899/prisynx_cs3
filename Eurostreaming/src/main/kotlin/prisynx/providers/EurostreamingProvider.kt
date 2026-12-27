package prisynx.providers

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.FormBody
import prisynx.providers.core.GUARDOSERIE_DOMAINS_URL
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.UA_PC
import prisynx.providers.core.UP_UA
import prisynx.providers.core.decodeHtmlEntities
import prisynx.providers.core.domainOf
import prisynx.providers.core.enc
import prisynx.providers.core.fetchDomains
import prisynx.providers.core.linkType
import prisynx.providers.core.net
import prisynx.providers.core.normalizeTitle
import prisynx.providers.core.originOf
import prisynx.providers.core.qualityLabel
import prisynx.providers.core.resolveClickaStream
import prisynx.providers.core.resolveUprot
import prisynx.providers.core.slugify

/**
 * Eurostreaming: TV series only. Resolves MaxStream (uprot msf/msfi/msei and
 * msfld folders) plus MixDrop / Turbovid / DeltaBit behind clicka.cc + safego OCR.
 * Uses WordPress /tag/<slug>/ before /?s= because Cloudflare challenges /?s=.
 */
class EurostreamingProvider : TmdbProvider("Eurostreaming", "https://eurostreamings.digital") {

    override val supportsMovies = false
    override val supportsTv = true

    @Volatile
    private var cachedDomain: String? = null

    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!ref.isTv) return false
        val domain = activeDomain() ?: return false
        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        val page = search(domain, meta) ?: return false
        val html = get(page) ?: return false

        val blocks = episodeBlocks(html, season, episode)
        val uprotLinks = ArrayList<String>()
        val clickaLinks = ArrayList<String>()
        val uprotRe = Regex("https?://uprot\\.net/ms(?:fi?|ei)/[A-Za-z0-9+/=_.-]+", RegexOption.IGNORE_CASE)
        val clickaRe = Regex("https?://clicka\\.cc/(?:a?(?:tv|mix|delta))/[A-Za-z0-9]+", RegexOption.IGNORE_CASE)

        for (block in blocks) {
            uprotRe.findAll(block).forEach { if (it.value !in uprotLinks) uprotLinks.add(it.value) }
            clickaRe.findAll(block).forEach { if (it.value !in clickaLinks) clickaLinks.add(it.value) }
        }
        if (uprotLinks.isEmpty()) {
            val folders = Regex("https?://uprot\\.net/msfld/[A-Za-z0-9]+", RegexOption.IGNORE_CASE)
                .findAll(html).map { it.value }.distinct().take(4).toList()
            folderEpisode(folders, season, episode)?.let { uprotLinks.add(it) }
        }
        if (uprotLinks.isEmpty() && clickaLinks.isEmpty()) return false

        var emitted = 0
        coroutineScope {
            val uprotJobs = uprotLinks.take(2).map { link ->
                async {
                    resolveUprot(link)?.let { stream ->
                        val quality = stream.quality.takeIf { it > 0 } ?: 1080
                        emit(
                            callback = callback,
                            url = stream.url,
                            label = "Eurostreaming S${season}E$episode ${qualityLabel(quality)} MaxStream ITA",
                            quality = quality,
                            type = ExtractorLinkType.M3U8,
                            referer = "https://maxstream.video/",
                            headers = stream.headers
                        )
                        true
                    } ?: false
                }
            }
            val clickaJobs = clickaLinks.take(4).map { link ->
                async {
                    resolveClickaStream(link, page)?.let { stream ->
                        emit(
                            callback = callback,
                            url = stream.url,
                            label = "Eurostreaming S${season}E$episode ${stream.player}",
                            quality = 720,
                            type = stream.linkType(),
                            referer = stream.headers["Referer"],
                            headers = stream.headers
                        )
                        true
                    } ?: false
                }
            }
            emitted = (uprotJobs + clickaJobs).awaitAll().count { it }
        }
        return emitted > 0
    }

    private fun isBlockedHtml(text: String): Boolean =
        text.contains("Just a moment", ignoreCase = true) ||
            text.contains("error code:", ignoreCase = true) ||
            text.contains("cf-mitigated", ignoreCase = true)

    private suspend fun activeDomain(): String? {
        cachedDomain?.let { return it }
        val dynamic = try {
            fetchDomains(GUARDOSERIE_DOMAINS_URL)
                ?.let { node ->
                    val value = node.path("eurostreaming").asText("")
                    if (value.isBlank()) null else node.domainOf("eurostreaming", "")
                }
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
        val candidates = listOfNotNull(dynamic?.let { "https://$it/" }) +
            listOf(
                "https://eurostreamings.digital/",
                "https://eurostreamings.tattoo/",
                "https://eurostreamings.live/"
            )
        for (candidate in candidates.distinct()) {
            try {
                val response = net.get(
                    candidate,
                    headers = mapOf("User-Agent" to UA_PC, "Accept" to "text/html"),
                    timeout = 20
                )
                val origin = originOf(response.url.ifBlank { candidate })
                if (origin.isNotBlank() && response.code in 200..399 && !isBlockedHtml(response.text)) {
                    cachedDomain = origin
                    return origin
                }
            } catch (e: Exception) {
                // try next
            }
        }
        return null
    }

    private suspend fun get(url: String): String? = try {
        val res = net.get(
            url,
            headers = mapOf(
                "User-Agent" to UA_PC,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7",
                "Referer" to (originOf(url) + "/")
            ),
            timeout = 25
        )
        if (res.code in 200..399 && !isBlockedHtml(res.text)) res.text else null
    } catch (e: Exception) {
        null
    }

    private suspend fun search(domain: String, meta: MediaMeta): String? {
        val titles = listOf(meta.title, meta.originalTitle)
            .filter { it.isNotBlank() }
            .distinct()
        for (title in titles) {
            val slug = slugify(title)
            if (slug.isBlank()) continue
            val html = get("$domain/tag/$slug/") ?: continue
            bestMatch(html, titles)?.let { return it }
        }
        for (title in titles) {
            val html = get("$domain/?s=${enc(title)}") ?: continue
            bestMatch(html, titles)?.let { return it }
        }
        return null
    }

    private fun cleanPostTitle(raw: String): String = decodeHtmlEntities(raw)
        .replace(Regex("<[^>]+>"), " ")
        .replace(Regex("\\(\\d{4}\\)"), "")
        .replace(Regex("-\\s*stagione\\s*\\d+", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\bstreaming\\b", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\bserie\\s*tv\\b", RegexOption.IGNORE_CASE), "")
        .trim()

    private fun bestMatch(html: String, refs: List<String>): String? {
        val results = mutableListOf<Pair<String, String>>()
        val seen = HashSet<String>()
        Regex(
            "<h\\d[^>]*>\\s*<a[^>]+href=[\"']([^\"']+)[\"'][^>]*(?:title=[\"']([^\"']*)[\"'])?[^>]*>([\\s\\S]*?)</a>",
            RegexOption.IGNORE_CASE
        ).findAll(html).forEach { m ->
            val href = m.groupValues[1]
            if (!href.contains("/tag/") && !href.contains("/category/") && seen.add(href)) {
                results.add(href to cleanPostTitle(m.groupValues[2].ifBlank { m.groupValues[3] }))
            }
        }
        Regex(
            "<li[^>]+id=[\"']post-\\d+[\"'][^>]*>[\\s\\S]{0,1200}?<a[^>]+href=[\"']([^\"']+)[\"'][^>]*(?:title=[\"']([^\"']*)[\"'])?[^>]*>([\\s\\S]*?)</a>",
            RegexOption.IGNORE_CASE
        ).findAll(html).forEach { m ->
            val href = m.groupValues[1]
            if (!href.contains("/tag/") && !href.contains("/category/") && seen.add(href)) {
                results.add(href to cleanPostTitle(m.groupValues[2].ifBlank { m.groupValues[3] }))
            }
        }

        var best: Pair<String, Int>? = null
        val wanted = refs.map { normalizeTitle(it) }.filter { it.isNotBlank() }
        for ((url, text) in results) {
            val words = normalizeTitle(text).split(" ").filter { it.isNotBlank() }
            if (words.isEmpty()) continue
            var score = 0
            for (ref in wanted) {
                val target = ref.split(" ").filter { it.isNotBlank() }
                if (target.isEmpty()) continue
                if (target.all { it in words }) {
                    val value = if (words.size == target.size) 100
                    else if (target.size == 1) 60
                    else 90 - kotlin.math.abs(words.size - target.size)
                    if (value > score) score = value
                }
            }
            if (score >= 50 && (best == null || score > best.second)) best = url to score
        }
        return best?.first
    }

    private fun episodeBlocks(html: String, season: Int, episode: Int): List<String> {
        val body = html
            .replace(Regex("<script\\b[^<]*(?:(?!</script>)<[^<]*)*</script>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<!--[\\s\\S]*?-->"), "")
        val ep2 = if (episode < 10) "0$episode" else episode.toString()
        val patterns = listOf(
            "(?<!\\d)0?$season\\s*(?:&#215;|\\u00d7|x|X)\\s*0?$episode(?!\\d)[\\s\\S]{0,1800}?(?=<br\\s*/?>|</div>|</p>|\\n|$)",
            "(?<!\\d)S0?${season}E$ep2(?!\\d)[\\s\\S]{0,1800}?(?=<br\\s*/?>|</div>|</p>|\\n|$)"
        )
        val out = ArrayList<String>()
        for (pattern in patterns) {
            for (match in Regex(pattern, RegexOption.IGNORE_CASE).findAll(body)) {
                val block = match.value
                if ((block.contains("uprot.net/", true) || block.contains("clicka.cc/", true)) && block !in out) {
                    out.add(block)
                    if (out.size >= 2) return out
                }
            }
        }
        return out
    }

    private suspend fun folderEpisode(folders: List<String>, season: Int, episode: Int): String? {
        val epRegex = Regex(
            "S0*${season}E0*$episode(?!\\d)|(?<!\\d)0*${season}x0*$episode(?!\\d)",
            RegexOption.IGNORE_CASE
        )
        val linkRegex = Regex("href=[\"'](https?://uprot\\.net/msfi/[^\"']+)[\"']", RegexOption.IGNORE_CASE)
        for (folder in folders) {
            val html = try {
                net.post(
                    folder,
                    headers = mapOf("User-Agent" to UP_UA, "Origin" to "https://uprot.net", "Referer" to "https://uprot.net/"),
                    requestBody = FormBody.Builder().build(),
                    allowRedirects = false,
                    timeout = 20
                ).text
            } catch (e: Exception) {
                continue
            }
            var last = 0
            for (m in linkRegex.findAll(html)) {
                val label = html.substring(last, m.range.first).replace(Regex("<[^>]+>"), " ")
                last = m.range.last + 1
                if (epRegex.containsMatchIn(label) && !label.contains("SUB", ignoreCase = true)) {
                    return m.groupValues[1]
                }
            }
        }
        return null
    }
}
