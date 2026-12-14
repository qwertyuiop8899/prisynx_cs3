package prisynx.hub

import android.content.Context
import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import prisynx.providers.core.UA_PC
import prisynx.providers.core.json
import prisynx.providers.core.net
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

data class TopxCatalog(val type: String, val id: String, val name: String) {
    val key: String get() = "$type/$id"
    val isTv: Boolean get() = type == "series"
    val isMondo: Boolean get() = id.startsWith("tx.world.") || name.contains("(Mondo)", ignoreCase = true)
    val label: String get() = "$name · ${if (isTv) "Serie" else "Film"}"
}

data class TopxItem(
    val tmdbId: Int,
    val isTv: Boolean,
    val title: String,
    val poster: String?,
    val year: Int?
)

/** Minimal Stremio catalog client for the TopX addon (or any compatible addon). */
object TopX {
    private const val TTL_MS = 30 * 60 * 1000L
    private const val STALE_TTL_MS = 7 * 24 * 60 * 60 * 1000L
    private val headers = mapOf("User-Agent" to UA_PC, "Accept" to "application/json")
    private var manifestCache: Triple<String, List<TopxCatalog>, Long>? = null
    private val catalogCache = HashMap<String, Pair<List<TopxItem>, Long>>()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    @Volatile
    private var cacheDir: File? = null

    fun init(context: Context) {
        if (cacheDir == null) {
            cacheDir = File(context.applicationContext.cacheDir, "topx_cache").apply { mkdirs() }
        }
    }

    fun baseOf(manifestUrl: String): String =
        manifestUrl.trim().removeSuffix("/").removeSuffix("/manifest.json").removeSuffix("/")

    private suspend fun get(url: String): JsonNode? = try {
        json.readTree(net.get(url, headers = headers, timeout = 6).text)
    } catch (e: Exception) {
        null
    }

    private fun cacheFile(key: String): File? {
        val dir = cacheDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.json")
    }

    private fun parseCatalogs(root: JsonNode): List<TopxCatalog> =
        root.path("catalogs").mapNotNull { c ->
            val type = c.path("type").asText("")
            val id = c.path("id").asText("")
            if (type !in listOf("movie", "series") || id.isBlank()) return@mapNotNull null
            TopxCatalog(type, id, c.path("name").asText(id))
        }

    private fun parseItems(root: JsonNode): List<TopxItem> =
        root.path("metas").mapNotNull { m ->
            val tmdb = m.path("tmdbId").asText("").toIntOrNull()
                ?: m.path("id").asText("").removePrefix("tmdb:").toIntOrNull()
                ?: return@mapNotNull null
            val tmdbType = m.path("tmdb_type").asText("")
            val isTv = if (tmdbType.isNotBlank()) tmdbType == "tv" else m.path("type").asText("") == "series"
            TopxItem(
                tmdbId = tmdb,
                isTv = isTv,
                title = m.path("name").asText("").ifBlank { return@mapNotNull null },
                poster = m.path("poster").asText("").ifBlank { null }?.let { withYear(it) },
                year = m.path("year").asInt(0).takeIf { it > 0 }
                    ?: m.path("releaseInfo").asText("").take(4).toIntOrNull()
            )
        }

    private fun readDisk(key: String): Pair<JsonNode, Long>? {
        val file = cacheFile(key) ?: return null
        if (!file.isFile) return null
        return runCatching {
            val wrapper = json.readTree(file)
            val ts = wrapper.path("ts").asLong(0L)
            val payload = wrapper.path("payload")
            if (ts <= 0L || payload.isMissingNode || payload.isNull) null else payload to ts
        }.getOrNull()
    }

    private fun writeDisk(key: String, payload: JsonNode) {
        val file = cacheFile(key) ?: return
        runCatching {
            val wrapper = json.createObjectNode().apply {
                put("ts", System.currentTimeMillis())
                set<JsonNode>("payload", payload)
            }
            file.parentFile?.mkdirs()
            file.writeText(json.writeValueAsString(wrapper))
        }
    }

    private fun refreshInBackground(key: String, block: suspend () -> Unit) {
        if (!refreshing.add(key)) return
        bgScope.launch {
            try {
                block()
            } finally {
                refreshing.remove(key)
            }
        }
    }

    private suspend fun fetchManifest(manifestUrl: String): List<TopxCatalog> {
        val now = System.currentTimeMillis()
        val url = "${baseOf(manifestUrl)}/manifest.json"
        val root = get(url) ?: return manifestCache?.takeIf { it.first == manifestUrl }?.second.orEmpty()
        val list = parseCatalogs(root)
        if (list.isNotEmpty()) {
            manifestCache = Triple(manifestUrl, list, now)
            writeDisk("manifest:$manifestUrl", root)
        }
        return list
    }

    suspend fun catalogs(manifestUrl: String, force: Boolean = false): List<TopxCatalog> {
        val now = System.currentTimeMillis()
        if (!force) {
            manifestCache?.let { (url, list, at) ->
                if (url == manifestUrl && list.isNotEmpty()) {
                    if (now - at < TTL_MS) return list
                    refreshInBackground("manifest:$manifestUrl") { fetchManifest(manifestUrl) }
                    return list
                }
            }
            readDisk("manifest:$manifestUrl")?.let { (payload, ts) ->
                if (now - ts < STALE_TTL_MS) {
                    val list = parseCatalogs(payload)
                    if (list.isNotEmpty()) {
                        manifestCache = Triple(manifestUrl, list, ts)
                        if (now - ts >= TTL_MS) {
                            refreshInBackground("manifest:$manifestUrl") { fetchManifest(manifestUrl) }
                        }
                        return list
                    }
                }
            }
        }
        return fetchManifest(manifestUrl)
    }

    private suspend fun fetchItems(url: String): List<TopxItem> {
        val now = System.currentTimeMillis()
        val root = get(url) ?: return synchronized(catalogCache) { catalogCache[url]?.first }.orEmpty()
        val list = parseItems(root)
        if (list.isNotEmpty()) {
            synchronized(catalogCache) { catalogCache[url] = list to now }
            writeDisk("cat:$url", root)
        }
        return list
    }

    suspend fun items(manifestUrl: String, catalog: TopxCatalog): List<TopxItem> {
        val url = "${baseOf(manifestUrl)}/catalog/${catalog.type}/${catalog.id}.json"
        val now = System.currentTimeMillis()
        synchronized(catalogCache) {
            catalogCache[url]?.let { (list, at) ->
                if (list.isNotEmpty()) {
                    if (now - at < TTL_MS) return list
                    refreshInBackground("cat:$url") { fetchItems(url) }
                    return list
                }
            }
        }
        readDisk("cat:$url")?.let { (payload, ts) ->
            if (now - ts < STALE_TTL_MS) {
                val list = parseItems(payload)
                if (list.isNotEmpty()) {
                    synchronized(catalogCache) { catalogCache[url] = list to ts }
                    if (now - ts >= TTL_MS) {
                        refreshInBackground("cat:$url") { fetchItems(url) }
                    }
                    return list
                }
            }
        }
        return fetchItems(url)
    }

    const val FROM_TOPX = "?src=topx"

    private const val ART_BASE = "https://topx.stremio-italia.eu/art/fresh"

    fun refKey(isTv: Boolean, tmdbId: Int) = (if (isTv) "tv:" else "movie:") + tmdbId

    /** Clean landscape version of a TopX cover without ranking overlays. */
    fun landscapeCover(landscapeManifest: String, item: TopxItem): String =
        backdropFor(item.isTv, item.tmdbId)

    @Deprecated("Backdrops now use clean fresh art endpoint without ranking numbers")
    fun rememberBackdrop(item: TopxItem, url: String) {}

    /** TopX "fresh" landscape art (16:9 backdrop + logo + genre + rating, no chart rank) for any TMDB title. */
    fun backdropFor(isTv: Boolean, tmdbId: Int, landscapeManifest: String = ""): String =
        "$ART_BASE/${if (isTv) "series" else "movie"}/tmdb%3A$tmdbId.jpg?shape=landscape&lang=it&year=1&yv=2"

    /** Chart covers: also print the release year. */
    fun withYear(url: String): String =
        if (url.contains("/top-cover?") && !url.contains("showYear=")) "$url&showYear=true" else url

    /** TopX "fresh" art (poster + logo + genre + rating, no chart rank) for any TMDB title. */
    fun posterFor(isTv: Boolean, tmdbId: Int): String =
        "$ART_BASE/${if (isTv) "series" else "movie"}/tmdb%3A$tmdbId.jpg?shape=poster&lang=it&year=1&yv=2"

    fun clearCache() {
        manifestCache = null
        synchronized(catalogCache) { catalogCache.clear() }
        runCatching { cacheDir?.listFiles()?.forEach { it.delete() } }
    }
}
