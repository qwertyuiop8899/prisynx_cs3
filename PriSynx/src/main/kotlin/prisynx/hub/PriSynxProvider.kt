package prisynx.hub

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import prisynx.providers.KissKHProvider
import prisynx.providers.VidxGo
import com.fasterxml.jackson.databind.JsonNode
import prisynx.providers.core.Kitsu
import prisynx.providers.core.KitsuRef
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.TmdbRow
import prisynx.providers.core.TmdbRowResult
import prisynx.providers.core.isTmdbAnime
import prisynx.providers.core.kitsuCard
import java.util.concurrent.ConcurrentHashMap

class PriSynxProvider : TmdbProvider("PriSynx", "https://www.themoviedb.org") {
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.AnimeMovie, TvType.Live)

    /**
     * CloudStream snapshots `mainPage` when the provider repository is created,
     * before the first home request. Declaring every row name we can know in
     * advance lets the UI resolve a row's index instead of falling back to a
     * concurrent request for every row. The first blank entry is the trigger
     * used to build the whole home once; Mediaset rows are already complete on
     * page 1, so their expansion returns no new cards. Rows with dynamic names
     * (TopX, RaiPlay, Real Time) are left out and their expansion is rejected
     * by [expandHomeRow].
     */
    override val mainPage: List<MainPageData> = buildList {
        add(MainPageData("", "", false))
        HubSettings.tmdbRows.forEach { add(MainPageData(it.row.name, it.row.name, false)) }
        HubSettings.MEDIASET_ROW_OPTIONS.forEach { (_, label) ->
            add(MainPageData("$MEDIASET_PREFIX $label", "$MEDIASET_PREFIX $label", false))
        }
        Kitsu.rows.forEach { add(MainPageData(it.name, it.name, false)) }
        KissKHProvider.catalogs.forEach { add(MainPageData(it.label, it.label, false)) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return expandHomeRow(page, request)
        // The first call uses the dummy name and builds the whole home. The
        // per-row calls (after a reload) must stay empty or rows would duplicate.
        val requestName = (request as MainPageRequest?)?.name.orEmpty()
        if (requestName.isNotBlank()) {
            return newHomePageResponse(emptyList(), false)
        }
        val rows = if (HubSettings.tmdbHome) {
            HubSettings.tmdbRows.filter { HubSettings.isTmdbRowEnabled(it) }
        } else {
            emptyList()
        }
        return coroutineScope {
            val tmdbJob = rows.map { spec ->
                async {
                    if (page <= 1) fetchHomeTmdbRowCached(spec.row)
                    else withTimeoutOrNull(6_000L) { fetchRow(spec.row, page) } ?: TmdbRowResult(spec.row.name, emptyList(), false)
                }
            }
            val topxJob = async { if (page <= 1 && HubSettings.topxEnabled) topxRows() else emptyList() }
            val raiJob = async { if (page <= 1 && HubSettings.raiHome) raiRows() else emptyList() }
            val realtimeJob = async {
                if (page <= 1 && HubSettings.realtimeHome) realtimeRows() else emptyList()
            }
            val mediasetJob = async {
                if (page <= 1 && HubSettings.mediasetHome) mediasetRows() else emptyList()
            }
            val kitsuJob = async { if (HubSettings.kitsuHome) kitsuRows(page) else emptyList() }
            val kisskhJob = async {
                if (HubSettings.kisskhHome) KissKHHub.rows(page) else KissKHHub.Home.EMPTY
            }
            val tmdb = tmdbJob.awaitAll()
            val tmdbLists = tmdb.filter { it.list.isNotEmpty() }.map { HomePageList(it.name, it.list) }
            val topx = topxJob.await()
            val rai = raiJob.await()
            val realtime = realtimeJob.await()
            val mediaset = mediasetJob.await()
            val kitsu = kitsuJob.await()
            val kisskh = kisskhJob.await()
            val groups = mapOf(
                "tmdb" to tmdbLists,
                "topx" to topx,
                "kitsu" to kitsu,
                "rai" to rai,
                "realtime" to realtime,
                "mediaset" to mediaset,
                "kisskh" to KissKHHub.visibleRows(kisskh.rows)
            )
            val lists = HubSettings.homeOrder().flatMap { groups[it].orEmpty() }
            // Mediaset rows are returned in full: CloudStream's scroll expansion
            // is unreliable in the TV UI, so a fixed 20-card slice would stop the
            // catalogue halfway through. The standalone extension does the same.
            newHomePageResponse(
                lists,
                tmdb.any { it.hasNext } || kitsu.isNotEmpty() || kisskh.hasNext
            )
        }
    }

    private data class ExpansionBatch(
        val page: Int,
        val names: MutableSet<String> = mutableSetOf(),
        val direct: CompletableDeferred<Boolean> = CompletableDeferred()
    )

    private val expansionLock = Any()
    private var expansionBatch: ExpansionBatch? = null
    private val expansionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * When CloudStream cannot resolve a row index it asks for every `mainPage`
     * entry at once. Only a direct single-row call (the normal path for
     * Mediaset, TMDB, Kitsu and KissKH rows) may expand; a batch containing
     * several rows is the fallback for an uncatalogued dynamic row and must not
     * fetch or mark every other row.
     */
    private suspend fun isDirectExpansion(page: Int, name: String): Boolean {
        val batch = synchronized(expansionLock) {
            val existing = expansionBatch
            if (existing != null && existing.page == page) {
                existing
            } else {
                val created = ExpansionBatch(page)
                expansionBatch = created
                expansionScope.launch {
                    delay(EXPANSION_BATCH_WINDOW_MS)
                    val direct = synchronized(expansionLock) {
                        if (expansionBatch === created) expansionBatch = null
                        created.names.singleOrNull()?.isNotBlank() == true
                    }
                    created.direct.complete(direct)
                }
                created
            }
        }
        synchronized(expansionLock) {
            batch.names.add(name)
        }
        return batch.direct.await()
    }

    private suspend fun expandHomeRow(
        page: Int,
        request: MainPageRequest?
    ): HomePageResponse {
        val name = request?.name.orEmpty()
        if (name.isBlank()) {
            return newHomePageResponse(emptyList(), false)
        }
        if (!isDirectExpansion(page, name)) {
            return newHomePageResponse(emptyList(), false)
        }
        if (name.startsWith("$MEDIASET_PREFIX ")) {
            // The whole Mediaset row is already in the first home response.
            // Returning the same row with hasNext=false stops CloudStream from
            // asking for more pages or appending duplicates.
            return newHomePageResponse(listOf(HomePageList(name, emptyList())), false)
        }
        val tmdbSpec = HubSettings.tmdbRows.firstOrNull { it.row.name == name }
        if (tmdbSpec != null) {
            val result = withTimeoutOrNull(TMDB_EXPAND_TIMEOUT_MS) {
                fetchRow(tmdbSpec.row, page)
            } ?: TmdbRowResult(name, emptyList(), false)
            return newHomePageResponse(
                listOf(HomePageList(name, result.list)),
                result.hasNext
            )
        }
        // Rows that are complete on the first page: stop cleanly.
        return newHomePageResponse(listOf(HomePageList(name, emptyList())), false)
    }

    private suspend fun raiRows(): List<HomePageList> =
        RaiHub.rows()
            .filter { HubSettings.isRaiRowEnabled(RaiHub.key(it)) }
            .map { HomePageList("RaiPlay · ${it.name}", it.list, isHorizontalImages = true) }

    private suspend fun realtimeRows(): List<HomePageList> =
        RealtimeHub.visibleRows(RealtimeHub.rows())
            .map { HomePageList("Real Time · ${it.name}", it.list) }

    private suspend fun mediasetRows(): List<HomePageList> =
        MediasetHub.homeRows()
            .map { HomePageList("Mediaset · ${it.name}", it.list, it.isHorizontalImages) }

    // ------------------------------------------------------------ Anime (Kitsu)

    private suspend fun kitsuRows(page: Int): List<HomePageList> = coroutineScope {
        Kitsu.rows.filter { HubSettings.isKitsuRowEnabled(it.id) }.map { row ->
            async {
                val cards = try {
                    Kitsu.catalog(row, page).mapNotNull { kitsuCard(it) }
                } catch (e: Exception) {
                    emptyList()
                }
                if (cards.isEmpty()) null else HomePageList(row.name, cards)
            }
        }.awaitAll().filterNotNull()
    }

    override fun acceptCard(node: JsonNode, isTv: Boolean): Boolean =
        !(HubSettings.hideTmdbAnime && isTmdbAnime(node))

    override suspend fun resolveKitsu(
        ref: KitsuRef,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val active = HubSettings.enabledSources().filter { it.api.supportsKitsu }
        return runOrdered(active, callback) { api, emit -> api.resolveKitsu(ref, subtitleCallback, emit) }
    }

    // ------------------------------------------------------------ RaiPlay routing

    private suspend fun tmdbSearch(query: String): List<SearchResponse> = super.search(query)

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val kitsu = async {
            if (!HubSettings.kitsuSearch) emptyList()
            else withTimeoutOrNull(RAI_TIMEOUT_MS) {
                try {
                    Kitsu.search(query).mapNotNull { kitsuCard(it) }
                } catch (e: Exception) {
                    emptyList()
                }
            } ?: emptyList()
        }
        val rai = async {
            if (!HubSettings.raiSearch) emptyList()
            else withTimeoutOrNull(RAI_TIMEOUT_MS) {
                try {
                    RaiHub.api.search(query)
                } catch (e: Exception) {
                    emptyList()
                }
            } ?: emptyList()
        }
        val realtime = async {
            if (!HubSettings.realtimeSearch) emptyList()
            else withTimeoutOrNull(REALTIME_TIMEOUT_MS) {
                try {
                    RealtimeHub.api.searchNative(query)
                } catch (e: Exception) {
                    emptyList()
                }
            } ?: emptyList()
        }
        val mediaset = async {
            if (!HubSettings.mediasetSearch) emptyList()
            else withTimeoutOrNull(MEDIASET_TIMEOUT_MS) {
                try {
                    MediasetHub.api.searchNative(query)
                } catch (e: Exception) {
                    emptyList()
                }
            } ?: emptyList()
        }
        val kisskh = async {
            if (!HubSettings.kisskhSearch) emptyList()
            else withTimeoutOrNull(KISSKH_TIMEOUT_MS) {
                try {
                    KissKHHub.api.searchNative(query)
                } catch (e: Exception) {
                    emptyList()
                }
            } ?: emptyList()
        }
        val tmdb = try {
            tmdbSearch(query).onEach { result ->
                MediaRef.parse(result.url)?.let {
                    result.posterUrl = TopX.posterFor(it.isTv, it.id)
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
        mergeSearchBuckets(
            mediaset.await() to 5,
            tmdb to 10,
            realtime.await() to 4,
            rai.await() to 5,
            kitsu.await() to 5,
            kisskh.await() to 5
        )
    }

    private fun mergeSearchBuckets(vararg buckets: Pair<List<SearchResponse>, Int>): List<SearchResponse> {
        val head = buckets.flatMap { (items, cap) -> items.take(cap) }
        val tail = buckets.flatMap { (items, cap) -> items.drop(cap) }
        return head + tail
    }

    override suspend fun load(url: String): LoadResponse {
        val ref = MediaRef.parse(url)
        if (ref != null) {
            // TopX portrait cover for TMDB titles; backdrop is left pure TMDB without overlays.
            return super.load(url).apply {
                posterUrl = TopX.posterFor(ref.isTv, ref.id)
            }
        }
        if (KitsuRef.parse(url) != null) return super.load(url)
        if (KissKHHub.isKissUrl(url)) return KissKHHub.api.load(url)
        if (RealtimeHub.isNativeUrl(url)) return RealtimeHub.api.load(url)
        if (MediasetHub.isNativeUrl(url)) return MediasetHub.api.load(url)
        return RaiHub.api.load(url)
            ?: throw com.lagradost.cloudstream3.ErrorLoadingException("RaiPlay: contenuto non disponibile")
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (MediaRef.parse(data) != null || KitsuRef.parse(data) != null) {
            return super.loadLinks(data, isCasting, subtitleCallback, callback)
        }
        if (KissKHHub.isKissUrl(data)) {
            return KissKHHub.api.loadLinks(data, isCasting, subtitleCallback, callback)
        }
        if (RealtimeHub.isNativeUrl(data)) {
            return RealtimeHub.api.loadLinks(data, isCasting, subtitleCallback, callback)
        }
        if (MediasetHub.isNativeUrl(data)) {
            return MediasetHub.api.loadLinks(data, isCasting, subtitleCallback, callback)
        }
        return RaiHub.api.loadLinks(data, isCasting, subtitleCallback, callback)
    }

    private suspend fun fetchHomeTmdbRowCached(spec: TmdbRow): TmdbRowResult {
        val url = tmdbUrl(
            spec.path,
            listOfNotNull(spec.extra.takeIf { it.isNotBlank() }, "page=1").joinToString("&")
        )
        val root = TmdbHomeCache.getRowJson(spec) { fetchJson(url, timeout = 6) }
            ?: return TmdbRowResult(spec.name, emptyList(), false)
        val list = root.path("results").mapNotNull { node ->
            val isTv = spec.forcedTv ?: (node.path("media_type").asText("") == "tv")
            if (spec.forcedTv == null && node.path("media_type").asText("") !in listOf("movie", "tv")) {
                return@mapNotNull null
            }
            if (isTv && !supportsTv) return@mapNotNull null
            if (!isTv && !supportsMovies) return@mapNotNull null
            cardOf(node, isTv)
        }.take(spec.limit)
        val totalPages = root.path("total_pages").asInt(1).coerceAtLeast(1)
        return TmdbRowResult(spec.name, list, list.isNotEmpty() && 1 < totalPages)
    }

    private suspend fun topxRows(): List<HomePageList> {
        val url = HubSettings.topxUrl
        val landscape = HubSettings.topxLandscape
        val catalogs = withTimeoutOrNull(6_000L) {
            HubSettings.orderTopx(TopX.catalogs(url)) { it.key }
                .filter { (!it.isMondo || HubSettings.topxMondo) && HubSettings.isTopxCatalogEnabled(it.key) }
        }.orEmpty()
        if (catalogs.isEmpty()) return emptyList()
        val gate = Semaphore(6)
        val results = ConcurrentHashMap<Int, HomePageList>()
        withTimeoutOrNull(8_000L) {
            coroutineScope {
                catalogs.mapIndexed { index, catalog ->
                    async {
                        gate.withPermit {
                            val items = withTimeoutOrNull(6_000L) { TopX.items(url, catalog) }.orEmpty()
                            val cards = items.map { item -> card(item) }
                            if (cards.isNotEmpty()) {
                                results[index] = HomePageList(catalog.label, cards, isHorizontalImages = landscape)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        return catalogs.indices.mapNotNull { results[it] }
    }

    private suspend fun card(item: TopxItem): SearchResponse {
        val ref = MediaRef(item.tmdbId, item.isTv)
        val url = ref.asWebUrl() + TopX.FROM_TOPX
        return if (item.isTv) {
            newTvSeriesSearchResponse(item.title, url, TvType.TvSeries, fix = false) {
                posterUrl = item.poster
                year = item.year
            }
        } else {
            newMovieSearchResponse(item.title, url, TvType.Movie, fix = false) {
                posterUrl = item.poster
                year = item.year
            }
        }
    }

    /**
     * Runs every enabled source in parallel. Links are forwarded in the order
     * chosen in the settings: the source at the head of the queue streams its
     * links immediately, later ones are buffered until the earlier ones finish.
     */
    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val active = HubSettings.enabledSources().filter { source ->
            if (ref.isTv) source.api.supportsTv else source.api.supportsMovies
        }
        return runOrdered(active, callback) { api, emit -> api.resolve(ref, meta, subtitleCallback, emit) }
    }

    private suspend fun runOrdered(
        active: List<HubSource>,
        callback: (ExtractorLink) -> Unit,
        block: suspend (TmdbProvider, (ExtractorLink) -> Unit) -> Boolean
    ): Boolean {
        if (active.isEmpty()) return false

        val lock = Any()
        val buffers = List(active.size) { mutableListOf<ExtractorLink>() }
        val done = BooleanArray(active.size)
        var head = 0
        var found = false

        fun onLink(index: Int, link: ExtractorLink) = synchronized(lock) {
            found = true
            if (index == head) callback(link) else buffers[index].add(link)
        }

        fun onDone(index: Int) = synchronized(lock) {
            done[index] = true
            while (head < active.size && done[head]) {
                head++
                if (head < active.size) {
                    buffers[head].forEach(callback)
                    buffers[head].clear()
                }
            }
        }

        coroutineScope {
            active.forEachIndexed { index, source ->
                launch {
                    try {
                        withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                            block(source.api) { onLink(index, it) }
                        }
                    } catch (e: Exception) {
                        // one broken source must not break the others
                    } finally {
                        onDone(index)
                    }
                }
            }
        }
        return found
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? =
        VidxGo.interceptorFor(extractorLink)

    private companion object {
        const val SOURCE_TIMEOUT_MS = 60_000L
        const val RAI_TIMEOUT_MS = 20_000L
        const val REALTIME_TIMEOUT_MS = 20_000L
        const val MEDIASET_TIMEOUT_MS = 25_000L
        const val KISSKH_TIMEOUT_MS = 20_000L
        const val TMDB_EXPAND_TIMEOUT_MS = 6_000L
        const val EXPANSION_BATCH_WINDOW_MS = 120L
        const val MEDIASET_PREFIX = "Mediaset ·"
    }
}
