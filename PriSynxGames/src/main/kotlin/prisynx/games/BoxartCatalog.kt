package prisynx.games

import java.net.URLEncoder

/**
 * Verified Libretro-Thumbnails boxart catalog for all stremiomod/rm ROMs,
 * plus dynamic fallback candidate URLs for any future ROMs added later.
 */
object BoxartCatalog {
    private const val BASE = "https://raw.githubusercontent.com/libretro-thumbnails"
    private val REPO_PREFIX = mapOf(
        "M" to "$BASE/MAME/master/",
        "NG" to "$BASE/SNK_-_Neo_Geo/master/",
        "SN" to "$BASE/Nintendo_-_Super_Nintendo_Entertainment_System/master/",
        "NE" to "$BASE/Nintendo_-_Nintendo_Entertainment_System/master/",
        "MD" to "$BASE/Sega_-_Mega_Drive_-_Genesis/master/",
        "GB" to "$BASE/Nintendo_-_Game_Boy/master/"
    )

    private val EXACT_BY_PATH = mapOf(
        "aracade mame/donkey kong country (u) (v1.2) [!].zip" to ("SN" to "Named_Boxarts/Donkey%20Kong%20Country%20%28USA%29.png"),
        "aracade mame/asteroid.zip" to ("M" to "Named_Boxarts/Asteroids%20%28rev%201%29.png"),
        "aracade mame/atetris.zip" to ("M" to "Named_Boxarts/Tetris%20%28set%201%29.png"),
        "aracade mame/hsf2.zip" to ("M" to "Named_Boxarts/Hyper%20Street%20Fighter%20II_%20The%20Anniversary%20Edition%20%28Asia%20040202%29.png"),
        "aracade mame/mario.zip" to ("M" to "Named_Boxarts/Mario%20Bros.%20%28US%29.png"),
        "aracade mame/megaman.zip" to ("M" to "Named_Boxarts/Mega%20Man_%20The%20Power%20Battle%20%28CPS1%2C%20USA%20951006%29.png"),
        "aracade mame/mk.zip" to ("M" to "Named_Boxarts/Mortal%20Kombat%20%28rev%201.0%2008-08-92%29.png"),
        "aracade mame/mk2.zip" to ("M" to "Named_Boxarts/Mortal%20Kombat%20II%20%28rev%20L1.4%29.png"),
        "aracade mame/mk3.zip" to ("M" to "Named_Boxarts/Mortal%20Kombat%203%20%28rev%202.1%29.png"),
        "aracade mame/mshvsf.zip" to ("M" to "Named_Boxarts/Marvel%20Super%20Heroes%20Vs.%20Street%20Fighter%20%28US%20970827%29.png"),
        "aracade mame/mslug2.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%202%20-%20Super%20Vehicle-001_II%20%28NGM-2410%29%20%28NGH-2410%29.png"),
        "aracade mame/mslugx.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%20X%20-%20Super%20Vehicle-001%20%28NGM-2500%29%28NGH-2500%29.png"),
        "aracade mame/pacman.zip" to ("M" to "Named_Boxarts/Pac-Man%20%28Hearts%29.png"),
        "aracade mame/paperboy.zip" to ("M" to "Named_Boxarts/Paperboy%20%28rev%201%29.png"),
        "aracade mame/pspikes.zip" to ("M" to "Named_Boxarts/Power%20Spikes%20%28World%29.png"),
        "aracade mame/vstetris.zip" to ("M" to "Named_Titles/Vs.%20Tetris.png"),
        "gb/super mario land 2.zip" to ("GB" to "Named_Boxarts/Super%20Mario%20Land%202%20-%206%20Golden%20Coins%20%28USA%2C%20Europe%29.png"),
        "gb/super mario land.zip" to ("GB" to "Named_Boxarts/Super%20Mario%20Land%20%28World%29.png"),
        "gb/tetris 2.zip" to ("GB" to "Named_Boxarts/Tetris%202%20%28USA%29.png"),
        "gb/tetris attack.zip" to ("GB" to "Named_Boxarts/Tetris%20Attack%20%28USA%2C%20Europe%29%20%28SGB%20Enhanced%29.png"),
        "gb/tetris.zip" to ("GB" to "Named_Boxarts/Tetris%20%28World%29%20%28Rev%201%29.png"),
        "gb/wario land - super mario land 3.zip" to ("GB" to "Named_Boxarts/Wario%20Land%20-%20Super%20Mario%20Land%203%20%28World%29.png"),
        "nes/arkanoid (u).zip" to ("NE" to "Named_Boxarts/Arkanoid%20%28USA%29.png"),
        "nes/bomber-man.zip" to ("NE" to "Named_Boxarts/Bomberman%20%28USA%29.png"),
        "nes/bubble bobble (u).zip" to ("NE" to "Named_Boxarts/Bubble%20Bobble%20%28USA%29.png"),
        "nes/bubble bobble 2 - rainbow islands.zip" to ("NE" to "Named_Boxarts/Rainbow%20Islands%20%28USA%29.png"),
        "nes/bubble bobble part 2 (u).zip" to ("NE" to "Named_Boxarts/Bubble%20Bobble%20Part%202%20%28USA%29.png"),
        "nes/bubble bobble.zip" to ("NE" to "Named_Boxarts/Bubble%20Bobble%20%28USA%29.png"),
        "nes/castlevania iii - dracula s curse (u).zip" to ("NE" to "Named_Boxarts/Castlevania%20III%20-%20Dracula%27s%20Curse%20%28USA%29.png"),
        "nes/mario bros. # nes.zip" to ("NE" to "Named_Boxarts/Mario%20Bros.%20%28World%29.png"),
        "nes/mario bros. (e).zip" to ("NE" to "Named_Boxarts/Mario%20Bros.%20%28World%29.png"),
        "nes/mario bros. 2 # nes.zip" to ("NE" to "Named_Boxarts/Super%20Mario%20Bros.%202%20%28USA%29.png"),
        "nes/mario bros. 3 # nes.zip" to ("NE" to "Named_Boxarts/Super%20Mario%20Bros.%203%20%28USA%29.png"),
        "nes/mario bros. classic (e).zip" to ("NE" to "Named_Boxarts/Mario%20Bros.%20-%20Classic%20Serie%20%28Europe%29.png"),
        "nes/megaman (u).zip" to ("NE" to "Named_Boxarts/Mega%20Man%20%28USA%29.png"),
        "nes/street fighter 2010 - the final fight (u).zip" to ("NE" to "Named_Boxarts/Street%20Fighter%202010%20-%20The%20Final%20Fight%20%28USA%29.png"),
        "nes/super mario bros 2 (j) [p1].zip" to ("NE" to "Named_Boxarts/Super%20Mario%20Bros.%202%20%28USA%29.png"),
        "nes/super mario bros. 2 (e).zip" to ("NE" to "Named_Boxarts/Super%20Mario%20Bros.%202%20%28USA%29.png"),
        "nes/super mario bros. 3 (e).zip" to ("NE" to "Named_Boxarts/Super%20Mario%20Bros.%203%20%28USA%29.png"),
        "nes/super_mario_bros..zip" to ("NE" to "Named_Boxarts/Super%20Mario%20Bros.%20%28World%29.png"),
        "nes/tetris (europe).zip" to ("NE" to "Named_Boxarts/Tetris%20%28USA%29.png"),
        "nes/tetris (usa) (unl).zip" to ("NE" to "Named_Boxarts/Tetris%20%28USA%29.png"),
        "nes/tetris 2 # nes.zip" to ("NE" to "Named_Boxarts/Tetris%202%20%28USA%29.png"),
        "nes/tetris 2 (u).zip" to ("NE" to "Named_Boxarts/Tetris%202%20%28USA%29.png"),
        "nes/tetris family 6-in-1 (gs-2004) [u].zip" to ("NE" to "Named_Boxarts/Tetris%20%28USA%29.png"),
        "snes/another world (e) [!].zip" to ("SN" to "Named_Boxarts/Another%20World%20%28Europe%29.png"),
        "snes/bust-a-move (usa).zip" to ("SN" to "Named_Boxarts/Bust-A-Move%20%28USA%29.png"),
        "snes/donkey kong country - competition cartridge (u).zip" to ("SN" to "Named_Boxarts/Donkey%20Kong%20Country%20-%20Competition%20Cartridge%20%28USA%29.png"),
        "snes/donkey kong country 2 - diddy's kong quest (u) (v1.1) [!].zip" to ("SN" to "Named_Boxarts/Donkey%20Kong%20Country%202%20-%20Diddy%27s%20Kong%20Quest%20%28USA%29%20%28En%2CFr%29.png"),
        "snes/donkey kong country 3 - dixie kong's double trouble! (europe) (en,fr,de).zip" to ("SN" to "Named_Boxarts/Donkey%20Kong%20Country%203%20-%20Dixie%20Kong%27s%20Double%20Trouble%21%20%28USA%29%20%28En%2CFr%29.png"),
        "snes/doom.zip" to ("SN" to "Named_Boxarts/Doom%20%28USA%29.png"),
        "snes/final fight.zip" to ("SN" to "Named_Boxarts/Final%20Fight%20%28USA%29.png"),
        "snes/lemmings 2 - the tribes.zip" to ("SN" to "Named_Boxarts/Lemmings%202%20-%20The%20Tribes%20%28USA%29.png"),
        "snes/lemmings.zip" to ("SN" to "Named_Boxarts/Lemmings%20%28USA%29.png"),
        "snes/mortal kombat 3.zip" to ("SN" to "Named_Boxarts/Mortal%20Kombat%203%20%28USA%29.png"),
        "snes/mortal kombat ii.zip" to ("SN" to "Named_Boxarts/Mortal%20Kombat%20II%20%28USA%29.png"),
        "snes/super mario world 2 - yoshi's island.zip" to ("SN" to "Named_Boxarts/Super%20Mario%20World%202%20-%20Yoshi%27s%20Island%20%28USA%29.png"),
        "snes/super street fighter ii - the new challengers.zip" to ("SN" to "Named_Boxarts/Super%20Street%20Fighter%20II%20-%20The%20New%20Challengers%20%28Japan%29.png"),
        "snes/tetris 2.zip" to ("SN" to "Named_Boxarts/Tetris%202%20%28USA%29.png"),
        "snes/tetris attack.zip" to ("SN" to "Named_Boxarts/Tetris%20Attack%20%28USA%29%20%28En%2CJa%29.png"),
        "snes/top gear 2 (europe).zip" to ("SN" to "Named_Boxarts/Top%20Gear%202%20%28USA%29.png"),
        "snes/wolfenstein 3d.zip" to ("SN" to "Named_Boxarts/Wolfenstein%203-D%20%28USA%29.png"),
        "snes/worms.zip" to ("SN" to "Named_Boxarts/Worms%20%28Europe%29.png"),
        "megadrive/aladdin.zip" to ("MD" to "Named_Boxarts/Aladdin%20%28USA%29.png"),
        "megadrive/sensible soccer (europe).zip" to ("MD" to "Named_Boxarts/Sensible%20Soccer%20%28Europe%29%20%28En%2CFr%2CDe%2CIt%29.png"),
        "megadrive/sonic 3d blast.zip" to ("MD" to "Named_Boxarts/Sonic%203D%20Blast%20%28USA%2C%20Europe%2C%20Korea%29%20%28En%29.png"),
        "megadrive/sonic the hedgehog 2.zip" to ("MD" to "Named_Boxarts/Sonic%20The%20Hedgehog%202%20%28World%29.png"),
        "megadrive/sonic the hedgehog 3.zip" to ("MD" to "Named_Boxarts/Sonic%20The%20Hedgehog%203%20%28USA%29.png"),
        "megadrive/sonic the hedgehog spinball.zip" to ("MD" to "Named_Boxarts/Sonic%20Spinball%20%28USA%29.png"),
        "megadrive/sonic the hedgehog.zip" to ("MD" to "Named_Boxarts/Sonic%20The%20Hedgehog%20%28USA%2C%20Europe%29.png"),
        "neogeo/mslug.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%20-%20Super%20Vehicle-001.png"),
        "neogeo/mslug2.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%202%20-%20Super%20Vehicle-001_II%20%28NGM-2410%29%20%28NGH-2410%29.png"),
        "neogeo/mslug3.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%203%20%28NGM-2560%29.png"),
        "neogeo/mslug4.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%204%20%28NGM-2630%29.png"),
        "neogeo/mslug5.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%205%20%28NGM-2680%29.png"),
        "neogeo/mslugx.zip" to ("NG" to "Named_Boxarts/Metal%20Slug%20X%20-%20Super%20Vehicle-001%20%28NGM-2500%29%28NGH-2500%29.png"),
        "neogeo/pbobbl2n.zip" to ("NG" to "Named_Boxarts/Puzzle%20Bobble%202%20_%20Bust-A-Move%20Again%20%28Neo-Geo%29.png"),
        "neogeo/pbobble.zip" to ("NG" to "Named_Boxarts/Puzzle%20Bobble%20_%20Bust-A-Move%20%28Neo-Geo%29%20%28NGM-083%29.png"),
        "neogeo/sonicwi3.zip" to ("NG" to "Named_Boxarts/Aero%20Fighters%203%20_%20Sonic%20Wings%203.png")
    )

    private val BY_STEM: Map<String, Pair<String, String>> by lazy {
        buildMap {
            for ((path, pair) in EXACT_BY_PATH) {
                val stem = path.substringAfterLast("/").substringBeforeLast(".")
                putIfAbsent(norm(stem), pair)
            }
        }
    }

    fun findVerifiedUrl(relPath: String, stem: String): String? {
        val entry = EXACT_BY_PATH[relPath.lowercase()] ?: BY_STEM[norm(stem)] ?: return null
        val base = REPO_PREFIX[entry.first] ?: return null
        return base + entry.second
    }

    fun candidateUrls(title: String, platform: String): List<String> {
        val repo = when (platform) {
            "SNES" -> "Nintendo_-_Super_Nintendo_Entertainment_System"
            "NES" -> "Nintendo_-_Nintendo_Entertainment_System"
            "Mega Drive" -> "Sega_-_Mega_Drive_-_Genesis"
            "Game Boy" -> "Nintendo_-_Game_Boy"
            "Game Boy Color" -> "Nintendo_-_Game_Boy_Color"
            "Game Boy Advance" -> "Nintendo_-_Game_Boy_Advance"
            "Nintendo 64" -> "Nintendo_-_Nintendo_64"
            "Neo Geo" -> "SNK_-_Neo_Geo"
            "Arcade MAME" -> "MAME"
            else -> return emptyList()
        }
        val clean = title.trim().replace(":", "_")
        if (clean.isBlank()) return emptyList()
        val suffixes = listOf(" (USA)", " (World)", " (Europe)", " (USA, Europe)", "")
        return suffixes.map { suf ->
            val fn = URLEncoder.encode("$clean$suf.png", "UTF-8").replace("+", "%20")
            "$BASE/$repo/master/Named_Boxarts/$fn"
        }
    }

    private fun norm(s: String): String =
        s.replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), "")
            .replace("# nes", "")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
}
