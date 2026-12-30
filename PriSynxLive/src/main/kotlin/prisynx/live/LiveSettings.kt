package prisynx.live

import android.content.Context
import android.content.SharedPreferences
import prisynx.vavoo.VavooOptions

object LiveSettings {
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences("prisynx_live", Context.MODE_PRIVATE)
        syncCountries()
    }

    private fun bool(key: String, def: Boolean) = prefs?.getBoolean(key, def) ?: def
    private fun setBool(key: String, v: Boolean) { prefs?.edit()?.putBoolean(key, v)?.apply() }

    fun isCountryEnabled(group: String) = bool("country_$group", group == "Italy")
    fun setCountryEnabled(group: String, on: Boolean) {
        setBool("country_$group", on)
        syncCountries()
    }

    private fun syncCountries() {
        VavooOptions.enabled = VavooOptions.countries.map { it.group }.filter { isCountryEnabled(it) }.toSet()
    }

    var sportOnlyLive: Boolean
        get() = bool("sport_only_live", false)
        set(v) = setBool("sport_only_live", v)

    var sportShowDrm: Boolean
        get() = bool("sport_show_drm", true)
        set(v) = setBool("sport_show_drm", v)

    /** Sports are stored as "disabled" so new categories from the feed show up by default. */
    fun isSportEnabled(cat: String) = !bool("sport_off_${cat.lowercase()}", false)
    fun setSportEnabled(cat: String, on: Boolean) = setBool("sport_off_${cat.lowercase()}", !on)

    /** Every sport SportzX is known to use; categories seen later in the feed are added and kept. */
    private val BASE_SPORTS = listOf(
        "Serie A 🇮🇹", "UEFA Champions", "UEFA Europa", "UEFA Conference", "EPL 🏴󠁧󠁢󠁥󠁮󠁧󠁿", "LaLiga 🇪🇸",
        "Bundesliga 🇩🇪", "2. Bundesliga", "Ligue 1 🇫🇷", "Liga Portugal", "Eredivisie", "Super Lig",
        "Championship 🏴󠁧󠁢󠁥󠁮󠁧󠁿", "FA Cup", "Brasileirão", "MLS", "ISL", "NPL", "SAFF Championship",
        "F1", "MotoGP", "Tennis", "NBA", "NFL", "NHL", "MLB", "UFC", "Boxing", "WWE",
        "Cricket", "IPL", "WBBL", "Asia Cup"
    )

    fun allSports(): List<String> {
        val seen = prefs?.getStringSet("seen_sports", emptySet()).orEmpty()
        return (BASE_SPORTS + seen).distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
    }

    fun rememberSports(cats: Collection<String>) {
        val p = prefs ?: return
        val old = p.getStringSet("seen_sports", emptySet()).orEmpty()
        val merged = old + cats.filter { c -> BASE_SPORTS.none { it.equals(c, true) } }
        if (merged.size != old.size) p.edit().putStringSet("seen_sports", HashSet(merged)).apply()
    }
    // ── Partite.cc ──
    var paLive: Boolean
        get() = bool("pa_sec_live", true)
        set(v) = setBool("pa_sec_live", v)
    var paToday: Boolean
        get() = bool("pa_sec_today", false)
        set(v) = setBool("pa_sec_today", v)
    var paLeagues: Boolean
        get() = bool("pa_sec_leagues", true)
        set(v) = setBool("pa_sec_leagues", v)
    var paChannels: Boolean
        get() = bool("pa_sec_channels", true)
        set(v) = setBool("pa_sec_channels", v)

    private fun strSet(key: String): Set<String>? = prefs?.getStringSet(key, null)
    private fun putSet(key: String, v: Set<String>) { prefs?.edit()?.putStringSet(key, HashSet(v))?.apply() }

    /** League paths like "italy/serie-a"; default only Serie A. */
    fun leagueSelected(key: String) = (strSet("pa_leagues") ?: setOf("italy/serie-a")).contains(key)
    fun selectedLeagues(): Set<String> = strSet("pa_leagues") ?: setOf("italy/serie-a")
    fun setLeague(key: String, on: Boolean) = putSet("pa_leagues", selectedLeagues().let { if (on) it + key else it - key })

    /** Channel slugs; when never configured every Italian channel is on. */
    fun channelSelected(slug: String, country: String) =
        strSet("pa_channels")?.contains(slug) ?: country.equals("Italia", true)
    fun setChannel(all: List<PartiteEngine.ChannelInfo>, slug: String, on: Boolean) {
        val cur = strSet("pa_channels") ?: all.filter { channelSelected(it.slug, it.country) }.map { it.slug }.toSet()
        putSet("pa_channels", if (on) cur + slug else cur - slug)
    }

    // ── HTSport · Matchora ──
    var mxHtChannels: Boolean
        get() = bool("mx_ht_channels", true)
        set(v) = setBool("mx_ht_channels", v)
    var mxHtMatches: Boolean
        get() = bool("mx_ht_matches", true)
        set(v) = setBool("mx_ht_matches", v)
    var mxLive: Boolean
        get() = bool("mx_live", true)
        set(v) = setBool("mx_live", v)
    var mxSchedule: Boolean
        get() = bool("mx_schedule", true)
        set(v) = setBool("mx_schedule", v)
    var mxItChannels: Boolean
        get() = bool("mx_it_channels", true)
        set(v) = setBool("mx_it_channels", v)

    // ── SportsOnline ──
    var soItalian: Boolean
        get() = bool("so_italian", true)
        set(v) = setBool("so_italian", v)
    var soAllDays: Boolean
        get() = bool("so_all_days", true)
        set(v) = setBool("so_all_days", v)
    var soChannels247: Boolean
        get() = bool("so_channels_247", true)
        set(v) = setBool("so_channels_247", v)

    // ── FCTV33 ──
    const val DEFAULT_FCTV33_HOST = "www.fctv33go.study"
    private val LEGACY_FCTV33_HOSTS = setOf("www.fctv33go.skin", "www.fctv33hd.host", DEFAULT_FCTV33_HOST)

    fun hasCustomFctv33Host(): Boolean {
        val saved = prefs?.getString("fctv33_host", null)?.trim()
            ?.removePrefix("https://")?.removePrefix("http://")?.trimEnd('/')
        return !saved.isNullOrBlank() && saved.lowercase() !in LEGACY_FCTV33_HOSTS
    }

    var fctv33Host: String
        get() {
            val saved = prefs?.getString("fctv33_host", DEFAULT_FCTV33_HOST)
                ?.trim()?.removePrefix("https://")?.removePrefix("http://")?.trimEnd('/')
            return if (saved.isNullOrBlank() || saved.lowercase() in LEGACY_FCTV33_HOSTS) DEFAULT_FCTV33_HOST else saved
        }
        set(v) {
            val clean = v.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
                .ifBlank { DEFAULT_FCTV33_HOST }
            prefs?.edit()?.putString("fctv33_host", clean)?.apply()
        }
}
