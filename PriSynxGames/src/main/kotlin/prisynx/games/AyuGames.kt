package prisynx.games

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream

/**
 * "cloudstream-games" category: plays the Ayu CloudStream Games plugins
 * (errorcode26/Ayu-CloudStream-Games) without installing them separately.
 * The original .cs3 is downloaded on demand, its classes.dex is loaded in an
 * isolated class loader and its own `<Name>Launcher.launch(...)` is invoked.
 */
object AyuGames {
    const val PLATFORM = "cloudstream-games"
    const val CORE = "ayu"
    private const val ID_PREFIX = "ayu_"
    private const val REPO = "https://raw.githubusercontent.com/errorcode26/Ayu-CloudStream-Games/builds"
    private const val LT = "https://raw.githubusercontent.com/libretro-thumbnails"
    private const val GBA = "$LT/Nintendo_-_Game_Boy_Advance/master/Named_Boxarts"
    private const val NES = "$LT/Nintendo_-_Nintendo_Entertainment_System/master/Named_Boxarts"

    private data class Entry(
        val key: String,
        val plugin: String,
        val pkg: String,
        val title: String,
        val poster: String,
        val plot: String,
        val variant: String? = null
    )

    private val ENTRIES = listOf(
        Entry("smb1", "SuperMario", "com.supermario", "Super Mario Bros.", "$NES/Super%20Mario%20Bros.%20(World).png",
            "NES (1985). Attraversa il Regno dei Funghi, sconfiggi l'esercito di Bowser e salva la Principessa Peach.", "smb1"),
        Entry("lostlevels", "SuperMario", "com.supermario", "Super Mario Bros.: The Lost Levels",
            "$LT/Nintendo_-_Family_Computer_Disk_System/master/Named_Boxarts/Super%20Mario%20Bros.%202%20(Japan)%20(En).png",
            "Famicom (1986). Il seguito originale giapponese: livelli difficilissimi e funghi velenosi.", "lostlevels"),
        Entry("smb2", "SuperMario", "com.supermario", "Super Mario Bros. 2", "$NES/Super%20Mario%20Bros.%202%20(USA).png",
            "NES (1988). Gioca con Mario, Luigi, Toad o Peach per liberare il mondo dei sogni di Subcon da Wart.", "smb2"),
        Entry("smb3", "SuperMario", "com.supermario", "Super Mario Bros. 3", "$NES/Super%20Mario%20Bros.%203%20(USA).png",
            "NES (1990). Otto mondi, tuta Tanooki, tuta Rana e aeronavi per riportare la pace nel Mondo dei Funghi.", "smb3"),
        Entry("zelda", "Zelda", "com.zelda", "The Legend of Zelda", "$NES/Legend%20of%20Zelda%2C%20The%20(USA).png",
            "NES. Esplora Hyrule, conquista i dungeon, riunisci la Triforza e salva la Principessa Zelda da Ganon."),
        Entry("castlevania", "Castlevania", "com.castlevania", "Castlevania", "$NES/Castlevania%20(USA).png",
            "NES. Impugna la frusta Vampire Killer nei panni di Simon Belmont e sconfiggi Dracula nel suo castello."),
        Entry("contra", "Contra", "com.contra", "Contra", "$NES/Contra%20(USA).png",
            "NES. I commando Bill e Lance contro la minaccia aliena Red Falcon tra giungle e basi nemiche."),
        Entry("ariaofsorrow", "AriaOfSorrow", "com.ariaofsorrow", "Castlevania: Aria of Sorrow", "$GBA/Castlevania%20-%20Aria%20of%20Sorrow%20(USA).png",
            "GBA. Nei panni di Soma Cruz assorbi le anime dei mostri nel castello di Dracula e scopri il tuo destino."),
        Entry("minishcap", "MinishCap", "com.minishcap", "The Legend of Zelda: The Minish Cap", "$GBA/Legend%20of%20Zelda%2C%20The%20-%20The%20Minish%20Cap%20(USA).png",
            "GBA. Link ed Ezlo si rimpiccioliscono al mondo dei Minish per forgiare la Spada dei Quattro e fermare Vaati."),
        Entry("pokemon", "Pokemon", "com.pokemon", "Pokémon Rosso Fuoco", "$GBA/Pokemon%20-%20FireRed%20Version%20(USA%2C%20Europe).png",
            "GBA. Parti da Kanto, cattura Pokémon, batti i capipalestra e sfida la Lega per diventare Campione."),
        Entry("metalslugadvance", "MetalSlugAdvance", "com.metalslugadvance", "Metal Slug Advance", "$GBA/Metal%20Slug%20Advance%20(USA).png",
            "GBA. Le reclute dei Peregrine Falcon contro l'esercito ribelle del Generale Morden."),
        Entry("tekkenadvance", "TekkenAdvance", "com.tekkenadvance", "Tekken Advance", "$GBA/Tekken%20Advance%20(USA).png",
            "GBA. Lottatori da tutto il mondo si sfidano nel torneo King of Iron Fist."),
        Entry("princeofpersia", "PrinceOfPersia", "com.princeofpersia", "Prince of Persia: Le Sabbie del Tempo",
            "$GBA/Prince%20of%20Persia%20-%20The%20Sands%20of%20Time%20(USA)%20(En%2CFr%2CEs).png",
            "GBA. Il Principe tra trappole mortali e sale insidiose per controllare le Sabbie del Tempo."),
        Entry("tombraider", "TombRaider", "com.tombraider", "Lara Croft Tomb Raider: Legend",
            "$GBA/Lara%20Croft%20Tomb%20Raider%20-%20Legend%20(USA)%20(En%2CFr%2CDe%2CEs%2CIt).png",
            "GBA. Lara Croft in giro per il mondo alla ricerca di un'antica reliquia tra tombe e mercenari."),
        Entry("doom", "Doom", "com.doom", "DOOM", "$GBA/Doom%20%28USA%2C%20Europe%29.png",
            "GBA. Il leggendario sparatutto in prima persona: affronta le orde dell'Inferno su Marte."),
        Entry("serioussam", "SeriousSam", "com.serioussam", "Serious Sam Advance", "$GBA/Serious%20Sam%20Advance%20(USA)%20(En%2CFr%2CDe).png",
            "GBA. Sam Stone contro orde di alieni tra antiche civiltà in questo FPS classico."),
        Entry("medalofhonor", "MedalOfHonor", "com.medalofhonor", "Medal of Honor: Infiltrator",
            "$GBA/Medal%20of%20Honor%20-%20Infiltrator%20(USA%2C%20Europe)%20(En%2CFr%2CDe).png",
            "GBA. Seconda guerra mondiale: il caporale Jake Murphy in missioni di sabotaggio oltre le linee nemiche."),
        Entry("desertstrike", "DesertStrike", "com.desertstrike", "Desert Strike Advance", "$GBA/Desert%20Strike%20Advance%20(USA).png",
            "GBA. Pilota un elicottero Apache, gestisci carburante e munizioni e salva i prigionieri nel deserto."),
        Entry("onepiece", "OnePiece", "com.onepiece", "One Piece", "$GBA/One%20Piece%20(USA).png",
            "GBA. Rufy e la ciurma di Cappello di Paglia sulla Rotta Maggiore alla ricerca del leggendario One Piece."),
        Entry("avatar", "AvatarAirbender", "com.avatarairbender", "Avatar: La leggenda di Aang", "$GBA/Avatar%20-%20The%20Last%20Airbender%20(USA).png",
            "GBA. Domina gli elementi con Aang, Katara e Sokka contro la Nazione del Fuoco."),
        Entry("jackiechan", "JackieChan", "com.jackiechan", "Jackie Chan Adventures",
            "$GBA/Jackie%20Chan%20Adventures%20-%20Legend%20of%20the%20Dark%20Hand%20(USA%2C%20Europe).png",
            "GBA. Arti marziali e talismani magici per sconfiggere la Mano Nera e fermare il demone Shendu."),
        Entry("littlemermaid", "LittleMermaid", "com.littlemermaid", "La Sirenetta: Magia in due regni",
            "$GBA/Little%20Mermaid%2C%20The%20-%20Magic%20in%20Two%20Kingdoms%20(USA%2C%20Europe)%20(En%2CFr%2CDe%2CEs%2CIt).png",
            "GBA. Le avventure di Ariel sott'acqua e sulla terraferma fino alla sfida con Ursula."),
        Entry("flappybird", "FlappyBird", "com.flappybird", "Flappy Bird",
            "https://raw.githubusercontent.com/samuelcust/flappy-bird-assets/master/sprites/yellowbird-midflap.png",
            "Arcade 2D. Batti le ali e passa tra i tubi senza toccarli."),
        Entry("2048", "Game2048", "com.game2048", "2048",
            "https://raw.githubusercontent.com/gabrielecirulli/2048/master/meta/apple-touch-icon.png",
            "Puzzle. Unisci le tessere con lo stesso numero fino a raggiungere 2048.")
    )

    val games: List<GameItem> by lazy {
        ENTRIES.map { e ->
            GameItem(
                id = ID_PREFIX + e.key,
                title = e.title,
                platform = PLATFORM,
                core = CORE,
                romUrl = "$REPO/${e.plugin}.cs3",
                posterUrl = e.poster,
                description = e.plot
            )
        }
    }

    fun isAyu(game: GameItem): Boolean = game.core == CORE

    private val NES_PLUGINS = setOf("SuperMario", "Castlevania", "Contra", "Zelda")
    private val HTML_PLUGINS = setOf("FlappyBird", "Game2048")
    private val VARIANT_FIELDS = mapOf(
        "smb1" to "SMB1_B64", "lostlevels" to "LOST_LEVELS_B64", "smb2" to "SMB2_B64", "smb3" to "SMB3_B64"
    )

    private fun entryOf(game: GameItem): Entry? = ENTRIES.firstOrNull { ID_PREFIX + it.key == game.id }

    /** EmulatorJS core able to run the ROM bundled in the Ayu plugin, or null for HTML-only games. */
    fun fastCore(game: GameItem): String? {
        val e = entryOf(game) ?: return null
        return when (e.plugin) {
            in HTML_PLUGINS -> null
            in NES_PLUGINS -> "nes"
            else -> "gba"
        }
    }

    fun romDir(): File = File(cacheDir(), "roms").apply { mkdirs() }

    /**
     * Extracts the ROM embedded in the Ayu plugin (GBA: Payload zip, NES: Launcher base64 field)
     * so it can run in EmulatorJS (faster WASM cores, multi-gamepad). Blocking; null on failure.
     */
    fun extractRom(game: GameItem): File? {
        val e = entryOf(game) ?: return null
        val core = fastCore(game) ?: return null
        return try {
            synchronized(locks.getOrPut(e.plugin) { Any() }) {
                val version = remoteVersion(e.plugin)
                val dir = romDir()
                val out = File(dir, "${game.id}_v$version.$core")
                if (out.length() > 0L) return out
                val cl = classLoaderFor(e.plugin)
                val bytes = if (core == "gba") gbaRom(cl, e) else nesRom(cl, e)
                if (bytes == null || !isValidRom(bytes, core)) return null
                dir.listFiles()?.filter { it.name.startsWith("${game.id}_v") }?.forEach { it.delete() }
                val tmp = File(dir, "${out.name}.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(out)
                out
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun gbaRom(cl: ClassLoader, e: Entry): ByteArray? {
        val cls = Class.forName("${e.pkg}.${e.plugin}Payload", true, cl)
        val zip = cls.getMethod("getZIP_BYTES").invoke(cls.getField("INSTANCE").get(null)) as? ByteArray ?: return null
        ZipInputStream(zip.inputStream()).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                if (entry.name.endsWith(".gba", ignoreCase = true)) return z.readBytes()
            }
        }
        return null
    }

    private fun nesRom(cl: ClassLoader, e: Entry): ByteArray? {
        val cls = Class.forName("${e.pkg}.${e.plugin}Launcher", true, cl)
        val wanted = e.variant?.let { VARIANT_FIELDS[it] }
        val field = cls.declaredFields.firstOrNull { f ->
            java.lang.reflect.Modifier.isStatic(f.modifiers) && f.type == String::class.java &&
                (if (wanted != null) f.name == wanted else f.name.endsWith("_ROM_B64"))
        } ?: return null
        field.isAccessible = true
        val b64 = field.get(null) as? String ?: return null
        return android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
    }

    private fun isValidRom(b: ByteArray, core: String): Boolean = when (core) {
        "nes" -> b.size > 16 && b[0] == 'N'.code.toByte() && b[1] == 'E'.code.toByte() &&
            b[2] == 'S'.code.toByte() && b[3] == 0x1A.toByte()
        "gba" -> b.size > 0xC0 && (b[0xB2].toInt() and 0xFF) == 0x96
        else -> false
    }

    private val loaders = ConcurrentHashMap<String, ClassLoader>()
    private val locks = ConcurrentHashMap<String, Any>()
    @Volatile
    private var versions: Map<String, Int> = emptyMap()
    @Volatile
    private var versionsAt = 0L

    fun launch(activity: Activity, game: GameItem) {
        val e = ENTRIES.firstOrNull { ID_PREFIX + it.key == game.id } ?: return
        val main = Handler(Looper.getMainLooper())
        if (!loaders.containsKey(e.plugin)) {
            main.post { toast(activity, "Caricamento ${e.title}…") }
        }
        Thread {
            try {
                val cl = classLoaderFor(e.plugin)
                val cls = Class.forName("${e.pkg}.${e.plugin}Launcher", true, cl)
                val instance = cls.getField("INSTANCE").get(null)
                val onClose: () -> Unit = {}
                val argc = if (e.variant != null) 3 else 2
                val method = cls.methods.firstOrNull { it.name == "launch" && it.parameterTypes.size == argc }
                    ?: error("launch() non trovato")
                main.post {
                    try {
                        if (activity.isFinishing) return@post
                        if (e.variant != null) method.invoke(instance, activity, e.variant, onClose)
                        else method.invoke(instance, activity, onClose)
                    } catch (t: Throwable) {
                        toast(activity, "Errore avvio ${e.title}: ${(t.cause ?: t).message}")
                    }
                }
            } catch (t: Throwable) {
                main.post { toast(activity, "Errore download ${e.title}: ${t.message}") }
            }
        }.start()
    }

    private fun toast(activity: Activity, msg: String) {
        runCatching { Toast.makeText(activity, msg, Toast.LENGTH_LONG).show() }
    }

    private fun cacheDir(): File {
        val base = GamesSettings.appContext?.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        return File(base, "prisynx_games_ayu").apply { mkdirs() }
    }

    private fun classLoaderFor(plugin: String): ClassLoader {
        loaders[plugin]?.let { return it }
        synchronized(locks.getOrPut(plugin) { Any() }) {
            loaders[plugin]?.let { return it }
            val version = remoteVersion(plugin)
            val dir = cacheDir()
            val dex = File(dir, "${plugin}_v$version.dex")
            if (!dex.exists() || dex.length() == 0L) {
                val bytes = extractDex(httpGet("$REPO/$plugin.cs3"))
                dir.listFiles()?.filter { it.name.startsWith("${plugin}_v") }?.forEach { it.delete() }
                val tmp = File(dir, "${plugin}_v$version.tmp")
                tmp.writeBytes(bytes)
                tmp.renameTo(dex)
            }
            val parent = AyuGames::class.java.classLoader
            val cl: ClassLoader = if (Build.VERSION.SDK_INT >= 26) {
                InMemoryDexClassLoader(ByteBuffer.wrap(dex.readBytes()), parent)
            } else {
                dex.setReadOnly()
                val opt = File(dir, "opt").apply { mkdirs() }
                @Suppress("DEPRECATION")
                DexClassLoader(dex.absolutePath, opt.absolutePath, null, parent)
            }
            loaders[plugin] = cl
            return cl
        }
    }

    private fun remoteVersion(plugin: String): Int {
        val now = System.currentTimeMillis()
        if (versions.isEmpty() || now - versionsAt > 6 * 3600_000L) {
            runCatching {
                val root = com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(String(httpGet("$REPO/plugins.json"), Charsets.UTF_8))
                versions = root.associate { it.path("internalName").asText("") to it.path("version").asInt(0) }
                versionsAt = now
            }
        }
        return versions[plugin] ?: 0
    }

    private fun extractDex(cs3: ByteArray): ByteArray {
        ZipInputStream(cs3.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "classes.dex") return zip.readBytes()
            }
        }
        error("classes.dex mancante")
    }

    private fun httpGet(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", "PriSynxGames/6.0")
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                input.copyTo(out)
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }
}
