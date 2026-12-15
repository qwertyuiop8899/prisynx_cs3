package prisynx.hub

import com.lagradost.cloudstream3.HomePageList
import kotlinx.coroutines.withTimeoutOrNull
import prisynx.mediaset.MediasetProvider

/**
 * Mediaset Infinity inside the hub. The catalogue and the native pages come
 * from Mediaset's own feed, so rows, search results and pages are forwarded
 * here. The provider is renamed "PriSynx" so every card and episode it builds
 * is routed back to the hub.
 */
object MediasetHub {
    val api: MediasetProvider by lazy { MediasetProvider().apply { name = "PriSynx" } }

    @Volatile
    private var cache: List<HomePageList> = emptyList()

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cachedKeys: Set<String>? = null

    suspend fun rows(): List<HomePageList> {
        val now = System.currentTimeMillis()
        if (cache.isNotEmpty() && now - cachedAt < CACHE_MS) return cache
        val rows = withTimeoutOrNull(TIMEOUT_MS) {
            runCatching { api.catalogueRows(includeWitty = true, enabledKeys = null) }.getOrDefault(emptyList())
        } ?: emptyList()
        if (rows.isNotEmpty()) {
            cache = rows
            cachedKeys = null
            cachedAt = now
        }
        return rows.ifEmpty { cache }
    }

    /**
     * Fetches only the Mediaset / WittyTV rows currently enabled in HubSettings
     * (skipping the disabled sections in the provider), caching the full rows
     * so the home can expand them page by page.
     */
    suspend fun homeRows(): List<HomePageList> {
        val enabled = HubSettings.enabledMediasetKeys()
        if (enabled.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val currentKeys = cachedKeys
        if (cache.isNotEmpty() && (currentKeys == null || currentKeys == enabled) && now - cachedAt < CACHE_MS) {
            return visibleRows(cache, enabled)
        }
        val includeWitty = HubSettings.mediasetWitty && "wittytv" in enabled
        val fetched = withTimeoutOrNull(TIMEOUT_MS) {
            runCatching { api.catalogueRows(includeWitty = includeWitty, enabledKeys = enabled) }.getOrDefault(emptyList())
        } ?: emptyList()
        if (fetched.isNotEmpty()) {
            cache = fetched
            cachedKeys = enabled
            cachedAt = now
        }
        return visibleRows(fetched.ifEmpty { cache }, enabled)
    }

    fun key(row: HomePageList): String = MediasetProvider.rowKey(row.name)

    /** Drops the rows disabled in the hub settings. */
    fun visibleRows(
        rows: List<HomePageList>,
        enabled: Set<String> = HubSettings.enabledMediasetKeys()
    ): List<HomePageList> = rows.filter { key(it) in enabled }

    /**
     * Next slice of a catalogue row for CloudStream's home expansion. `name`
     * is the prefixed name shown in the hub ("Mediaset · ...").
     */
    suspend fun page(name: String, page: Int, size: Int = HOME_ROW_LIMIT): Pair<HomePageList, Boolean>? {
        val short = name.removePrefix("$PREFIX ")
        val row = homeRows().firstOrNull { it.name == short } ?: return null
        val from = (page - 1).coerceAtLeast(0) * size
        val chunk = row.list.drop(from).take(size)
        val hasNext = from + size < row.list.size
        return HomePageList(name, chunk, row.isHorizontalImages) to hasNext
    }

    /** True for the native live/video/series pages built by Mediaset Infinity. */
    fun isNativeUrl(url: String): Boolean = api.ownsUrl(url)

    fun clearCache() {
        cache = emptyList()
        cachedKeys = null
        cachedAt = 0L
    }

    private const val CACHE_MS = 20 * 60_000L
    private const val TIMEOUT_MS = 45_000L
    private const val PREFIX = "Mediaset ·"
    const val HOME_ROW_LIMIT = 20
}
