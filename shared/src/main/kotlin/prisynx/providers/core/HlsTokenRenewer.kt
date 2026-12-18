package prisynx.providers.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Keeps an HLS session alive when playlist/segment URLs carry short-lived
 * tokens (e.g. VidxGo ~3 min 403, PaCC/partite.cc ~2 min 410 Gone).
 *
 * Each URL seen is mapped to its structural position inside the playlist tree
 * (e.g. [variant 1080p, segment 42]). On proactive pre-expiry or on HTTP
 * 401/403/410, the master URL is renewed and the same structural position is
 * resolved in the fresh playlists — even if the renewal switches to another
 * CDN host, changes query tokens, or adjusts BANDWIDTH/CODECS attributes.
 */
class HlsTokenRenewer(
    initialUrl: String,
    private val renew: () -> String?,
    private val fetch: (HttpUrl) -> Response,
    private val expiryOf: (HttpUrl) -> Long? = { null },
    private val refreshLeadMs: Long = DEFAULT_REFRESH_LEAD_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val retryCodes: Set<Int> = DEFAULT_RETRY_CODES,
    private val successCooldownMs: Long = DEFAULT_SUCCESS_COOLDOWN_MS,
    private val failureCooldownMs: Long = DEFAULT_FAILURE_COOLDOWN_MS
) : Interceptor {

    private data class LearnedChild(
        val key: String,
        val tag: String,
        val attrs: Map<String, String>,
        val sequence: Long?,
        val url: HttpUrl,
        val isPlaylist: Boolean
    )

    private val lock = Any()
    private val positionOf = HashMap<HttpUrl, List<String>>()
    private val current = HashMap<List<String>, HttpUrl>()
    private val childrenOf = HashMap<List<String>, List<LearnedChild>>()
    private val playlists = HashSet<List<String>>()
    private val resolvedKeyAlias = HashMap<List<String>, List<String>>()
    private var generation = 0
    private var lastRenewalAttempt = 0L
    private var lastRenewalSucceeded = false

    init {
        val root = initialUrl.toHttpUrl()
        positionOf[root] = emptyList()
        current[emptyList()] = root
        playlists.add(emptyList())
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val (position, initialTarget, gen) = synchronized(lock) {
            val pos = positionOf[request.url] ?: return chain.proceed(request)
            // After a renewal, sibling branches (e.g. audio tracks or another variant)
            // have not been walked yet in the new generation; resolve them lazily now
            // instead of hitting the dead previous-CDN URL.
            val resolved = current[pos] ?: if (generation > 0) {
                runCatching { locate(pos, 0).second }.getOrNull()
            } else {
                null
            }
            Triple(pos, resolved ?: request.url, generation)
        }

        // Proactive renewal when token expiry is known and close (or already passed).
        var target = initialTarget
        var activeGen = gen
        val expiry = expiryOf(target)
        if (expiry != null && expiry > 0L && nowMs() >= expiry - refreshLeadMs) {
            val refreshed = synchronized(lock) {
                if (canAttemptRenewal(proactive = true) || activeGen != generation) {
                    runCatching { locateAfterRenewal(position, activeGen, proactive = true) }.getOrNull()
                        ?.let { it to generation }
                } else {
                    null
                }
            }
            if (refreshed != null) {
                target = refreshed.first
                activeGen = refreshed.second
            }
        }

        var response = chain.proceed(request.newBuilder().url(target).build())

        // Single short retry for transient upstream 502/503/504 errors.
        if (response.code in TRANSIENT_CODES) {
            response.close()
            try {
                Thread.sleep(TRANSIENT_BACKOFF_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            response = chain.proceed(request.newBuilder().url(target).header("Cache-Control", "no-cache").build())
        }

        // Reactive renewal on expired/rejected token (401/403/410).
        if (response.code in retryCodes) {
            val fresh = synchronized(lock) {
                runCatching { locateAfterRenewal(position, activeGen, proactive = false) }.getOrNull()
            }
            if (fresh != null) {
                response.close()
                response = chain.proceed(
                    request.newBuilder().url(fresh).header("Cache-Control", "no-cache").build()
                )
            }
        }

        // Track post-redirect URLs so future requests on redirected hosts still map cleanly.
        val finalUrl = response.request.url
        if (finalUrl != target) {
            synchronized(lock) {
                positionOf[finalUrl] = position
                current[position] = finalUrl
            }
        }

        if (response.isSuccessful && position in playlists) {
            val text = try {
                response.peekBody(MAX_PLAYLIST).string()
            } catch (e: IOException) {
                null
            }
            if (text != null && text.trimStart().startsWith("#EXTM3U")) {
                synchronized(lock) {
                    val effectivePos = resolvedKeyAlias[position] ?: position
                    learn(effectivePos, finalUrl, text)
                }
            }
        }
        return response
    }

    private fun canAttemptRenewal(proactive: Boolean): Boolean {
        val elapsed = nowMs() - lastRenewalAttempt
        if (lastRenewalAttempt == 0L) return true
        if (proactive) return elapsed >= successCooldownMs
        return if (lastRenewalSucceeded) elapsed >= successCooldownMs else elapsed >= failureCooldownMs
    }

    private fun locateAfterRenewal(
        position: List<String>,
        seenGeneration: Int,
        proactive: Boolean
    ): HttpUrl? {
        if (seenGeneration == generation) {
            if (!canAttemptRenewal(proactive)) return null
            lastRenewalAttempt = nowMs()
            val renewed = renew()?.takeIf { it.isNotBlank() }?.let {
                runCatching { it.toHttpUrl() }.getOrNull()
            }
            if (renewed == null) {
                lastRenewalSucceeded = false
                return null
            }
            lastRenewalSucceeded = true
            generation++
            current.clear()
            childrenOf.clear()
            resolvedKeyAlias.clear()
            current[emptyList()] = renewed
            positionOf[renewed] = emptyList()
        }
        return locate(position, 0).second
    }

    /**
     * Resolves [position] in the current generation, returning (effectiveCanonicalPosition, url).
     * When a renewal switches CDN hosts and changes BANDWIDTH/CODECS attributes, falls back to
     * matching by RESOLUTION (for variants) or TYPE/LANGUAGE/NAME (for media renditions).
     */
    private fun locate(position: List<String>, depth: Int): Pair<List<String>, HttpUrl> {
        current[position]?.let { return (resolvedKeyAlias[position] ?: position) to it }
        if (position.isEmpty() || depth > MAX_DEPTH) throw IOException("HLS position not found")

        val parent = position.dropLast(1)
        val childKey = position.last()
        val (effectiveParent, parentUrl) = locate(parent, depth + 1)

        val exactPos = effectiveParent + childKey
        current[exactPos]?.let {
            current[position] = it
            resolvedKeyAlias[position] = exactPos
            return exactPos to it
        }

        if (effectiveParent !in childrenOf) {
            fetch(parentUrl).use { response ->
                if (!response.isSuccessful) throw IOException("HLS playlist HTTP ${response.code}")
                val actualParentUrl = response.request.url
                if (actualParentUrl != parentUrl) {
                    current[effectiveParent] = actualParentUrl
                    positionOf[actualParentUrl] = effectiveParent
                }
                learn(effectiveParent, actualParentUrl, response.body.string())
            }
        }

        // Exact match first.
        current[exactPos]?.let {
            current[position] = it
            resolvedKeyAlias[position] = exactPos
            return exactPos to it
        }

        // Multi-CDN fuzzy match fallback when variant/media metadata changed across CDNs.
        val children = childrenOf[effectiveParent].orEmpty()
        val fallback = findFallbackChild(childKey, children)
            ?: throw IOException("HLS position missing after renewal: $childKey")

        val canonical = effectiveParent + fallback.key
        current[canonical] = fallback.url
        current[position] = fallback.url
        positionOf[fallback.url] = canonical
        resolvedKeyAlias[position] = canonical
        if (fallback.isPlaylist) {
            playlists.add(canonical)
            playlists.add(position)
        }
        return canonical to fallback.url
    }

    private fun findFallbackChild(wantedKey: String, children: List<LearnedChild>): LearnedChild? {
        if (children.isEmpty()) return null
        if (wantedKey.startsWith("variant:")) {
            val wantedAttrs = parseKeyAttrs(wantedKey.removePrefix("variant:"))
            val variants = children.filter { it.tag == "variant" }
            if (variants.isEmpty()) return null
            val wantedRes = wantedAttrs["RESOLUTION"]
            if (!wantedRes.isNullOrBlank()) {
                val resMatches = variants.filter { it.attrs["RESOLUTION"] == wantedRes }
                if (resMatches.size == 1) return resMatches.first()
                if (resMatches.isNotEmpty()) {
                    val wantedBw = wantedAttrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                    return resMatches.minByOrNull {
                        kotlin.math.abs((it.attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L) - wantedBw)
                    }
                }
            }
            if (variants.size == 1) return variants.first()
            return null
        }

        if (wantedKey.startsWith("#EXT-X-MEDIA:") || wantedKey.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) {
            val tag = wantedKey.substringBefore(':')
            val wantedAttrs = parseKeyAttrs(wantedKey.substringAfter(':'))
            val sameTag = children.filter { it.tag == tag }
            val byTypeLang = sameTag.filter {
                it.attrs["TYPE"] == wantedAttrs["TYPE"] &&
                    it.attrs["LANGUAGE"].equals(wantedAttrs["LANGUAGE"], ignoreCase = true)
            }
            if (byTypeLang.size == 1) return byTypeLang.first()
            if (byTypeLang.isNotEmpty()) {
                val byName = byTypeLang.firstOrNull {
                    it.attrs["NAME"].equals(wantedAttrs["NAME"], ignoreCase = true)
                }
                if (byName != null) return byName
                val byChannels = wantedAttrs["CHANNELS"]?.let { ch ->
                    byTypeLang.firstOrNull { it.attrs["CHANNELS"] == ch }
                }
                if (byChannels != null) return byChannels
                return byTypeLang.first()
            }
            return null
        }

        if (wantedKey.startsWith("#EXT-X-KEY:") || wantedKey.startsWith("#EXT-X-MAP:")) {
            val tag = wantedKey.substringBefore(':')
            val sameTag = children.filter { it.tag == tag }
            if (sameTag.size == 1) return sameTag.first()
        }

        return null
    }

    private fun learn(parent: List<String>, url: HttpUrl, text: String) {
        current[parent] = url
        positionOf[url] = parent
        val refs = references(url, text)
        childrenOf[parent] = refs
        for (item in refs) {
            val child = parent + item.key
            current[child] = item.url
            positionOf[item.url] = child
            if (item.isPlaylist) playlists.add(child)
        }
    }

    private fun references(base: HttpUrl, text: String): List<LearnedChild> {
        val out = mutableListOf<LearnedChild>()
        val attrRegex = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
        fun attrs(line: String): Map<String, String> = attrRegex.findAll(line.substringAfter(':'))
            .associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("\"") }

        fun identity(tag: String, a: Map<String, String>): String =
            tag + a.filterKeys { it != "URI" }.toSortedMap().entries.joinToString(",")

        fun add(
            key: String,
            tag: String,
            a: Map<String, String>,
            seq: Long?,
            uri: String?,
            playlist: Boolean
        ) {
            val resolved = uri?.let { base.resolve(it) } ?: return
            out.add(LearnedChild(key, tag, a, seq, resolved, playlist))
        }

        var sequence = 0L
        var variantAttrs: Map<String, String>? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    sequence = line.substringAfter(':').toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    variantAttrs = attrs(line)
                }
                line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:") -> {
                    val tag = line.substringBefore(':')
                    val a = attrs(line)
                    add(identity("$tag:", a), tag, a, null, a["URI"], true)
                }
                line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-MAP:") -> {
                    val tag = line.substringBefore(':')
                    val a = attrs(line)
                    add("$tag:$sequence", tag, a, sequence, a["URI"], false)
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val va = variantAttrs
                    if (va != null) {
                        add(identity("variant:", va), "variant", va, null, line, true)
                    } else {
                        add("segment:$sequence", "segment", emptyMap(), sequence, line, false)
                        sequence++
                    }
                    variantAttrs = null
                }
            }
        }
        return out
    }

    private fun parseKeyAttrs(encoded: String): Map<String, String> {
        if (encoded.isBlank()) return emptyMap()
        // Entries were serialized as sorted "KEY=VALUE" joined by ",".
        val out = LinkedHashMap<String, String>()
        val m = Regex("""(?:^|,)([A-Z0-9-]+)=([^,]*(?:,(?![A-Z0-9-]+=)[^,]*)*)""")
        m.findAll(encoded).forEach { match ->
            out[match.groupValues[1]] = match.groupValues[2]
        }
        return out
    }

    companion object {
        const val DEFAULT_REFRESH_LEAD_MS = 15_000L
        const val DEFAULT_SUCCESS_COOLDOWN_MS = 5_000L
        const val DEFAULT_FAILURE_COOLDOWN_MS = 2_000L
        const val MAX_PLAYLIST = 4L * 1024 * 1024
        private const val MAX_DEPTH = 8
        private const val TRANSIENT_BACKOFF_MS = 400L
        val DEFAULT_RETRY_CODES = setOf(401, 403, 410)
        private val TRANSIENT_CODES = setOf(502, 503, 504)
    }
}
