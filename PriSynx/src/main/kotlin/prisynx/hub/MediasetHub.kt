package prisynx.hub

import com.lagradost.cloudstream3.HomePageList
import kotlinx.coroutines.withTimeoutOrNull
import prisynx.providers.MediasetProvider

/**
 * Mediaset Infinity & WittyTV inside the hub. Uses [MediasetProvider] with
 * its name set to "PriSynx" so native search/home cards route back to the hub.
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
        if (cache.isNotEmpty() && cachedKeys == null && now - cachedAt < CACHE_MS) return cache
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
     * and caps each row at a fixed 20 cards to keep low-RAM devices safe.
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

    fun visibleRows(
        rows: List<HomePageList>,
        enabled: Set<String> = HubSettings.enabledMediasetKeys()
    ): List<HomePageList> =
        rows.filter { key(it) in enabled }
            .map { HomePageList(it.name, it.list.take(HOME_ROW_LIMIT), it.isHorizontalImages) }

    fun isNativeUrl(url: String): Boolean = api.ownsUrl(url)

    fun clearCache() {
        cache = emptyList()
        cachedKeys = null
        cachedAt = 0L
    }

    private const val CACHE_MS = 20 * 60_000L
    private const val TIMEOUT_MS = 45_000L
    const val HOME_ROW_LIMIT = 20
}
