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

    private var cache: List<HomePageList> = emptyList()
    private var cachedAt = 0L

    suspend fun rows(): List<HomePageList> {
        val now = System.currentTimeMillis()
        if (cache.isNotEmpty() && now - cachedAt < CACHE_MS) return cache
        val rows = withTimeoutOrNull(TIMEOUT_MS) {
            try {
                api.catalogueRows()
            } catch (e: Exception) {
                emptyList()
            }
        } ?: emptyList()
        if (rows.isNotEmpty()) {
            cache = rows
            cachedAt = now
        }
        return rows.ifEmpty { cache }
    }

    fun key(row: HomePageList): String =
        row.name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

    fun visibleRows(rows: List<HomePageList>): List<HomePageList> =
        rows.filter { HubSettings.isMediasetRowEnabled(key(it)) }
            .map { HomePageList(it.name, it.list.take(HOME_ROW_LIMIT), it.isHorizontalImages) }

    fun isNativeUrl(url: String): Boolean = api.ownsUrl(url)

    fun clearCache() {
        cache = emptyList()
        cachedAt = 0L
    }

    private const val CACHE_MS = 20 * 60_000L
    private const val TIMEOUT_MS = 25_000L
    private const val HOME_ROW_LIMIT = 40
}
