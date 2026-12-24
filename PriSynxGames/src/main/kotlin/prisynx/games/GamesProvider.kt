package prisynx.games

import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class GameItem(
    val id: String,
    val title: String,
    val platform: String,
    val core: String,
    val romUrl: String,
    val biosUrl: String? = null,
    val posterUrl: String? = null,
    val description: String? = null,
    val builtin: String? = null
)

class GamesProvider : MainAPI() {
    override var mainUrl = "http://127.0.0.1:18765"
    override var name = "PriSynx Games"
    override val supportedTypes = setOf(TvType.Others)
    override var lang = "it"
    override val hasMainPage = true
    override val hasDownloadSupport = false

    private val mapper = ObjectMapper()
    private val cache = ConcurrentHashMap<String, GameItem>()
    @Volatile
    private var lastFetchAt = 0L
    @Volatile
    private var lastSource = ""
    @Volatile
    private var remoteGames: List<GameItem> = emptyList()

    init {
        latestInstance = this
        LocalGameServer.gamesProvider = {
            builtinGames.filter { it.builtin != "menu" } + AyuGames.games + remoteGames
        }
        LocalGameServer.onReloadCatalog = {
            lastFetchAt = 0L
            runCatching { runBlocking { fetchCatalog(force = true) } }
        }
    }

    private val builtinGames = listOf(
        GameItem(
            id = "builtin_menu",
            title = "🕹️ Sala Giochi (Menu Arcade)",
            platform = "Sala Giochi",
            core = "arcade",
            romUrl = "",
            description = "Premi Riproduci per aprire il Menu Arcade PriSynx con sfondo Pac-Man animato, tab ordinate, ricerca e Opzioni (Repo, neogeo.zip, Stili Comandi Touch).",
            builtin = "menu"
        ),
        GameItem(
            id = "builtin_pacmaze",
            title = "Pac-Maze Mini",
            platform = "Giochi HTML5",
            core = "html5",
            romUrl = "",
            description = "Labirinto arcade originale con fantasmi e palline, compatibile con D-Pad/frecce e touch.",
            builtin = "pacmaze"
        ),
        GameItem(
            id = "builtin_snake",
            title = "Snake Neon",
            platform = "Giochi HTML5",
            core = "html5",
            romUrl = "",
            description = "Classico Snake in stile neon con record locale e supporto D-Pad/touch.",
            builtin = "snake"
        ),
        GameItem(
            id = "builtin_breakout",
            title = "Breakout Neon",
            platform = "Giochi HTML5",
            core = "html5",
            romUrl = "",
            description = "Rompi-mattoni neon arcade con controlli destra/sinistra da telecomando TV o touch.",
            builtin = "breakout"
        ),
        GameItem(
            id = "builtin_2048",
            title = "2048",
            platform = "Giochi HTML5",
            core = "html5",
            romUrl = "",
            description = "Gioco 2048 integrato con record locale, usabile subito con telecomando TV o touch.",
            builtin = "2048"
        )
    )

    companion object {
        val PLATFORM_ORDER = listOf(
            "Sala Giochi",
            "Giochi HTML5",
            AyuGames.PLATFORM,
            "Arcade MAME",
            "Neo Geo",
            "SNES",
            "Nintendo 64",
            "NES",
            "Mega Drive",
            "Game Boy",
            "Game Boy Color",
            "Game Boy Advance"
        )
        private val ROM_EXTS = setOf(
            "zip", "7z", "nes", "fds", "unf", "smc", "sfc", "fig",
            "gb", "gbc", "gba", "md", "gen", "bin", "smd",
            "z64", "n64", "v64"
        )
        private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp")
        private val GITHUB_RE = Regex(
            """^(?:https?://(?:www\.)?github\.com/)?([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\.git)?(?:/tree/([^/?#]+))?/?$""",
            RegexOption.IGNORE_CASE
        )
        private val FOLDER_MAP = listOf(
            "n64" to ("Nintendo 64" to "n64"),
            "nintendo 64" to ("Nintendo 64" to "n64"),
            "nintendo64" to ("Nintendo 64" to "n64"),
            "neogeo" to ("Neo Geo" to "arcade"),
            "neo geo" to ("Neo Geo" to "arcade"),
            "neo-geo" to ("Neo Geo" to "arcade"),
            "megadrive" to ("Mega Drive" to "segaMD"),
            "mega drive" to ("Mega Drive" to "segaMD"),
            "genesis" to ("Mega Drive" to "segaMD"),
            "snes" to ("SNES" to "snes"),
            "nes" to ("NES" to "nes"),
            "gbc" to ("Game Boy Color" to "gb"),
            "gba" to ("Game Boy Advance" to "gba"),
            "gb" to ("Game Boy" to "gb"),
            "aracade" to ("Arcade MAME" to "mame2003_plus"),
            "arcade" to ("Arcade MAME" to "mame2003_plus"),
            "mame" to ("Arcade MAME" to "mame2003_plus")
        )
        private val CPS2_PREFIXES = listOf(
            "hsf2", "mshvsf", "mvsc", "xmvsf", "sfa", "sfz", "vsav",
            "dstlk", "avsp", "ddsom", "ddtod", "progear", "19xx", "gigawing", "msh"
        )
        private val CPS1_PREFIXES = listOf(
            "dino", "punish", "captcomm", "ffight", "sf2"
        )
        private val FBNEO_PREFIXES = listOf(
            "mslug", "kof", "samsho", "fatfur"
        )
        private const val MAX_COVER_CANDIDATES = 6
        private val PARENS_RE = Regex("""\s*[\(\[][^\)\]]*[\)\]]""")

        @Volatile
        private var latestInstance: GamesProvider? = null

        fun menuGameItem() = GameItem(
            id = "builtin_menu",
            title = "🕹️ Sala Giochi (Menu Arcade)",
            platform = "Sala Giochi",
            core = "arcade",
            romUrl = "",
            builtin = "menu"
        )

        fun ensureCatalogWarmAsync() {
            val inst = latestInstance ?: GamesProvider().also { latestInstance = it }
            Thread {
                runCatching {
                    runBlocking { inst.fetchCatalog(force = false) }
                }
            }.start()
        }

        fun extractGameId(rawUrl: String): String =
            rawUrl.substringBefore('?')
                .substringBefore('#')
                .trimEnd('/')
                .substringAfterLast("prisynxgames://")
                .substringAfterLast('/')
                .trim()
    }

    private suspend fun fetchCatalog(force: Boolean = false): List<GameItem> {
        val source = GamesSettings.serverUrl
        if (source.isBlank()) {
            cache.clear()
            val local = builtinGames + AyuGames.games
            local.forEach { cache[it.id] = it }
            return local
        }
        val now = System.currentTimeMillis()
        if (!force && source == lastSource && lastFetchAt > 0L && now - lastFetchAt < 60_000L && remoteGames.isNotEmpty()) {
            return builtinGames + AyuGames.games + remoteGames
        }

        val gh = GITHUB_RE.matchEntire(source)
        val fetched = if (gh != null) {
            fetchFromGitHub(
                owner = gh.groupValues[1],
                repo = gh.groupValues[2],
                branch = gh.groupValues[3].ifBlank { "HEAD" }
            )
        } else {
            fetchFromCatalogJson(source)
        }

        if (fetched != null) {
            remoteGames = fetched
            lastFetchAt = now
            lastSource = source
            saveCatalogCache(source, fetched)
        } else if (remoteGames.isEmpty()) {
            loadCatalogCache(source)?.let {
                remoteGames = it
                lastSource = source
            }
        }
        val all = builtinGames + AyuGames.games + remoteGames
        cache.clear()
        all.forEach { cache[it.id] = it }
        return all
    }

    private suspend fun fetchFromGitHub(owner: String, repo: String, branch: String): List<GameItem>? {
        val apiUrl = "https://api.github.com/repos/$owner/$repo/git/trees/${encPathSeg(branch)}?recursive=1"
        val headers = mapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "PriSynxGames/5.0"
        ) + GamesSettings.githubAuthHeaders()
        val entries: List<String> = run {
            val apiEntries = try {
                val resp = app.get(apiUrl, headers = headers)
                val root = if (resp.code in 200..299) mapper.readTree(resp.text) else null
                val tree = root?.path("tree")
                if (tree != null && tree.isArray) {
                    tree.filter { it.path("type").asText("") == "blob" }
                        .map { it.path("path").asText("") }
                        .filter { it.isNotBlank() }
                } else null
            } catch (_: Exception) {
                null
            }
            apiEntries ?: fetchFromGitHubHtml(owner, repo, branch) ?: return null
        }

        val rawRef = if (branch == "HEAD") "HEAD" else branch
        val rawBase = "https://raw.githubusercontent.com/$owner/$repo/$rawRef"
        var neogeoBiosUrl: String? = GamesSettings.biosUrl.takeIf { it.isNotBlank() }

        for (p in entries) {
            val fileName = p.substringAfterLast('/')
            if (fileName.equals("neogeo.zip", ignoreCase = true)) {
                neogeoBiosUrl = "$rawBase/${encodeRelPath(p)}"
                break
            }
        }

        // Custom covers: an image with the same name as the ROM, in the same folder
        // or in a "covers" subfolder (e.g. n64/Super Mario 64.png, n64/covers/Super Mario 64.jpg).
        val customCovers = HashMap<String, String>()
        for (p in entries) {
            val fileName = p.substringAfterLast('/')
            if (fileName.substringAfterLast('.', "").lowercase() !in IMAGE_EXTS) continue
            var dir = p.substringBeforeLast('/', "")
            if (dir.substringAfterLast('/').equals("covers", ignoreCase = true)) dir = dir.substringBeforeLast('/', "")
            customCovers.putIfAbsent(coverKey(dir, fileName.substringBeforeLast('.')), "$rawBase/${encodeRelPath(p)}")
        }

        val items = mutableListOf<GameItem>()
        var arcadeNames: Map<String, List<String>>? = null
        for (relPath in entries) {
            val fileName = relPath.substringAfterLast('/')
            if (fileName.equals("neogeo.zip", ignoreCase = true)) continue
            val ext = fileName.substringAfterLast('.', "").lowercase()
            if (ext !in ROM_EXTS) continue

            val folder = if ('/' in relPath) relPath.substringBefore('/').lowercase() else ""
            val stem = fileName.substringBeforeLast('.')
            val (platform, core) = classify(folder, stem, ext)
            val romUrl = "$rawBase/${encodeRelPath(relPath)}"
            val biosUrl = if (platform == "Neo Geo" || core == "arcade") neogeoBiosUrl else null
            val isArcade = platform == "Arcade MAME" || platform == "Neo Geo" ||
                (platform == "Retro" && ext in setOf("zip", "7z"))
            val realNames = if (isArcade && ArcadeNames.isShortName(stem.lowercase())) {
                (arcadeNames ?: ArcadeNames.load().also { arcadeNames = it })[stem.lowercase()]
            } else {
                null
            }
            val posterUrl = customCovers[coverKey(relPath.substringBeforeLast('/', ""), stem)]
                ?: BoxartCatalog.findVerifiedUrl(relPath, stem)
                ?: realNames?.let {
                    ArcadeNames.coverCandidates(it, neoGeo = platform == "Neo Geo")
                        .take(MAX_COVER_CANDIDATES).joinToString("\n").ifBlank { null }
                }
            val id = sha1(relPath).take(12)
            items.add(
                GameItem(
                    id = id,
                    title = realNames?.firstOrNull()?.let(ArcadeNames::displayTitle) ?: prettyTitle(stem),
                    platform = platform,
                    core = core,
                    romUrl = romUrl,
                    biosUrl = biosUrl,
                    posterUrl = posterUrl,
                    description = realNames?.firstOrNull()?.let { "$it\nRomset: $stem · File: $relPath" }
                        ?: "File: $relPath"
                )
            )
        }
        return items.sortedWith(compareBy({ it.platform }, { it.title.lowercase() }))
    }

    private suspend fun fetchFromGitHubHtml(owner: String, repo: String, branch: String): List<String>? {
        val rootUrl = if (branch == "HEAD") {
            "https://github.com/$owner/$repo"
        } else {
            "https://github.com/$owner/$repo/tree/${encPathSeg(branch)}"
        }
        val refSeg = encPathSeg(branch.ifBlank { "HEAD" })
        val rootPairs = parseGitHubHtmlTree(rootUrl) ?: return null
        val files = mutableListOf<String>()
        val dirs = mutableListOf<String>()
        for ((p, isDir) in rootPairs) {
            if (isDir) dirs.add(p) else files.add(p)
        }
        for (dir in dirs) {
            val subUrl = "https://github.com/$owner/$repo/tree/$refSeg/${encodeRelPath(dir)}"
            val subPairs = parseGitHubHtmlTree(subUrl).orEmpty()
            for ((p, isDir) in subPairs) {
                if (!isDir && p.startsWith("$dir/")) files.add(p)
            }
        }
        return files.distinct().takeIf { it.isNotEmpty() }
    }

    private suspend fun parseGitHubHtmlTree(pageUrl: String): List<Pair<String, Boolean>>? {
        return try {
            val html = app.get(pageUrl, headers = mapOf("User-Agent" to "Mozilla/5.0")).text
            val doc = Jsoup.parse(html)
            for (el in doc.select("script[type=application/json]")) {
                val txt = el.data()
                if (!txt.contains("\"contentType\"")) continue
                val node = runCatching { mapper.readTree(txt) }.getOrNull() ?: continue
                val payload = node.path("payload")
                val itemsNode = sequenceOf(
                    payload.path("tree").path("items"),
                    payload.path("codeViewTreeRoute").path("tree").path("items"),
                    payload.path("codeViewRepoRoute").path("tree").path("items")
                ).firstOrNull { it.isArray && it.size() > 0 } ?: continue
                return itemsNode.mapNotNull { item ->
                    val path = item.path("path").asText("").trim()
                    val ct = item.path("contentType").asText("")
                    if (path.isBlank()) null else path to (ct == "directory")
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCatalogCache(source: String, items: List<GameItem>) {
        runCatching {
            val root = mapper.createObjectNode()
            root.put("source", source)
            val arr = root.putArray("items")
            for (g in items) {
                val n = arr.addObject()
                n.put("id", g.id)
                n.put("title", g.title)
                n.put("platform", g.platform)
                n.put("core", g.core)
                n.put("romUrl", g.romUrl)
                g.biosUrl?.let { n.put("biosUrl", it) }
                g.posterUrl?.let { n.put("posterUrl", it) }
                g.description?.let { n.put("description", it) }
            }
            GamesSettings.catalogCacheFile().writeText(mapper.writeValueAsString(root))
        }
    }

    private fun loadCatalogCache(source: String): List<GameItem>? {
        return runCatching {
            val f = GamesSettings.catalogCacheFile()
            if (!f.exists()) return null
            val root = mapper.readTree(f.readText())
            if (root.path("source").asText("") != source) return null
            val arr = root.path("items")
            if (!arr.isArray) return null
            arr.mapNotNull { n ->
                val id = n.path("id").asText("").ifBlank { return@mapNotNull null }
                GameItem(
                    id = id,
                    title = n.path("title").asText(id),
                    platform = n.path("platform").asText("Retro"),
                    core = n.path("core").asText("arcade"),
                    romUrl = n.path("romUrl").asText("").ifBlank { return@mapNotNull null },
                    biosUrl = n.path("biosUrl").asText("").takeIf { it.isNotBlank() },
                    posterUrl = n.path("posterUrl").asText("").takeIf { it.isNotBlank() },
                    description = n.path("description").asText("").takeIf { it.isNotBlank() }
                )
            }
        }.getOrNull()
    }

    private suspend fun fetchFromCatalogJson(base: String): List<GameItem>? {
        return try {
            val url = if (base.endsWith(".json", true)) base else "$base/catalog.json"
            val rootBase = base.substringBeforeLast("/catalog.json").trimEnd('/')
            val text = app.get(url).text
            val root = mapper.readTree(text)
            val gamesNode = if (root.isArray) root else root.path("games")
            val defaultBios = root.path("bios").path("neogeo").asText("")
                .takeIf { it.isNotBlank() }
                ?.let { resolveUrl(rootBase, it) }
                ?: GamesSettings.biosUrl.takeIf { it.isNotBlank() }

            gamesNode.mapNotNull { n ->
                val id = n.path("id").asText("").trim().ifBlank { return@mapNotNull null }
                val title = n.path("title").asText("").trim().ifBlank { id }
                val platform = n.path("platform").asText("Retro").trim()
                val core = n.path("core").asText("nes").trim()
                val romRaw = n.path("rom").asText("").trim().ifBlank { return@mapNotNull null }
                val romUrl = resolveUrl(rootBase, romRaw)
                val biosRaw = n.path("bios").asText("").trim()
                val biosUrl = when {
                    biosRaw.isNotBlank() -> resolveUrl(rootBase, biosRaw)
                    core.equals("arcade", true) || core.equals("fbneo", true) || platform.contains("neo", true) -> defaultBios
                    else -> null
                }
                val poster = n.path("poster").asText("").trim().takeIf { it.isNotBlank() }?.let { resolveUrl(rootBase, it) }
                val desc = n.path("description").asText("").trim().takeIf { it.isNotBlank() }
                GameItem(id, title, platform, core, romUrl, biosUrl, poster, desc)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun classify(folderLower: String, stem: String, ext: String): Pair<String, String> {
        val stemLower = stem.lowercase()
        if (ext in setOf("sfc", "smc") || stemLower.contains("donkey kong country")) return "SNES" to "snes"
        if (ext in setOf("nes", "fds")) return "NES" to "nes"
        if (ext in setOf("z64", "n64", "v64")) return "Nintendo 64" to "n64"
        if (ext in setOf("gb", "gbc")) return "Game Boy" to "gb"
        if (ext in setOf("md", "gen", "smd")) return "Mega Drive" to "segaMD"

        var result = "Retro" to "arcade"
        for ((key, pair) in FOLDER_MAP) {
            if (folderLower.contains(key)) {
                result = pair
                break
            }
        }
        if (result.second == "mame2003_plus") {
            result = when {
                CPS2_PREFIXES.any { stemLower.startsWith(it) } -> result.first to "fbalpha2012_cps2"
                CPS1_PREFIXES.any { stemLower.startsWith(it) } -> result.first to "fbalpha2012_cps1"
                FBNEO_PREFIXES.any { stemLower.startsWith(it) } -> result.first to "arcade"
                else -> result
            }
        }
        return result
    }

    private fun coverKey(dir: String, stem: String): String = dir.lowercase() + "|" + stem.trim().lowercase()

    private fun prettyTitle(stem: String): String =
        stem.replace(PARENS_RE, "").replace('_', ' ').trim().ifBlank { stem }

    private fun encodeRelPath(path: String): String =
        path.split('/').joinToString("/") { encPathSeg(it) }

    private fun encPathSeg(seg: String): String =
        URLEncoder.encode(seg, "UTF-8").replace("+", "%20")

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun resolveUrl(base: String, raw: String): String =
        if (raw.startsWith("http://") || raw.startsWith("https://")) raw
        else "$base/${raw.trimStart('/')}"

    private fun platformSlug(platform: String): String = when (platform) {
        "Sala Giochi" -> "sala-giochi"
        "Giochi HTML5" -> "html5"
        AyuGames.PLATFORM -> AyuGames.PLATFORM
        "Arcade MAME" -> "mame"
        "Neo Geo" -> "neogeo"
        "SNES" -> "snes"
        "NES" -> "nes"
        "Mega Drive" -> "megadrive"
        "Game Boy" -> "gb"
        "Game Boy Color" -> "gbc"
        "Game Boy Advance" -> "gba"
        "Nintendo 64" -> "n64"
        else -> platform.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "retro" }
    }

    private fun posterFor(game: GameItem): String {
        val base = LocalGameServer.ensureStarted()
        if (!game.builtin.isNullOrBlank()) return "$base/poster/game-${game.builtin}.png"
        val fb = platformSlug(game.platform)
        val uParam = game.posterUrl?.takeIf { it.isNotBlank() }?.let { "&u=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
        return "$base/poster/box?fb=${encPathSeg(fb)}&t=${encPathSeg(game.title)}&p=${encPathSeg(game.platform)}$uParam"
    }

    private fun cardOf(game: GameItem): SearchResponse {
        val base = LocalGameServer.ensureStarted()
        mainUrl = base
        return newMovieSearchResponse(game.title, "$base/game/${game.id}", TvType.Others, fix = false) {
            posterUrl = posterFor(game)
        }
    }

    private suspend fun findGame(rawUrlOrId: String): GameItem? {
        val id = extractGameId(rawUrlOrId)
        if (id.isBlank()) return null
        return cache[id]
            ?: fetchCatalog(force = false).firstOrNull { it.id == id }
            ?: fetchCatalog(force = true).firstOrNull { it.id == id }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(emptyList(), false)
        val games = fetchCatalog()
        val rows = games.groupBy { it.platform }
            .entries
            .sortedWith(compareBy({ PLATFORM_ORDER.indexOf(it.key).let { i -> if (i == -1) 99 else i } }, { it.key }))
            .map { (platform, list) ->
                HomePageList(platform, list.map(::cardOf), isHorizontalImages = false)
            }
        return newHomePageResponse(rows, false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return emptyList()
        return fetchCatalog()
            .filter { it.title.lowercase().contains(q) || it.platform.lowercase().contains(q) }
            .map(::cardOf)
    }

    override suspend fun load(url: String): LoadResponse {
        val game = findGame(url)
            ?: throw com.lagradost.cloudstream3.ErrorLoadingException("Gioco non trovato: $url")
        val info = if (AyuGames.isAyu(game)) buildString {
            append("Categoria: ${game.platform} (Ayu CloudStream Games)\n")
            if (!game.description.isNullOrBlank()) append("\n").append(game.description)
            append("\n\nPremi Riproduci per avviare il gioco (primo avvio: download del pacchetto originale).")
        } else buildString {
            append("Piattaforma: ${game.platform}\n")
            append("Core EmulatorJS: ${game.core}\n")
            append("Stile Comandi Touch: ${GamesSettings.touchStyle}\n")
            if (!game.biosUrl.isNullOrBlank()) append("BIOS attivo: ${game.biosUrl.substringAfterLast('/')}\n")
            if (!game.description.isNullOrBlank()) append("\n").append(game.description)
            append("\n\nPremi Riproduci per avviare il gioco in WebView.")
        }
        val canonicalUrl = "${LocalGameServer.ensureStarted()}/game/${game.id}"
        return newMovieLoadResponse(game.title, canonicalUrl, TvType.Others, game.id) {
            posterUrl = posterFor(game)
            plot = info
            tags = if (AyuGames.isAyu(game)) listOf(game.platform) else listOf(game.platform, game.core)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val game = findGame(data) ?: return false
        if (game.builtin == "menu" && remoteGames.isEmpty()) {
            fetchCatalog(force = true)
        }
        val activity = CommonActivity.activity ?: return false
        if (NativeEngine.shouldUse(game) && NativeEngine.launch(activity, game)) {
            return true
        }
        if (AyuGames.isAyu(game) && (!GamesSettings.ayuFastEngine || AyuGames.fastCore(game) == null)) {
            AyuGames.launch(activity, game)
            return true
        }
        GameWebViewDialog.show(activity, game)
        return true
    }
}
