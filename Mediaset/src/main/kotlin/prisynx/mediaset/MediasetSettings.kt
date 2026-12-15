package prisynx.mediaset

import android.content.Context
import android.content.SharedPreferences

/**
 * Optional Mediaset Infinity account. Mediaset's web login is protected by a
 * captcha, so the extension cannot authenticate with email/password. Instead
 * the user can paste a valid `beToken` taken from a logged-in browser session:
 * with it the provider can play the subscription (SVOD) titles of that account.
 *
 * CloudStream exposes its app Context through the library `getContext()` helper
 * (not visible as a Kotlin property in extension builds), so read it reflectively.
 */
object MediasetSettings {
    private const val KEY = "mediaset_account_token"
    private const val SID_KEY = "mediaset_account_sid"
    private const val CLIENT_KEY = "mediaset_client_id"
    private const val PREFS = "prisynx_mediaset"

    @Volatile
    private var cached: String? = null

    @Volatile
    private var cachedClient: String? = null

    private fun appContext(): Context? = try {
        val cls = Class.forName("com.lagradost.api.ContextHelper_androidKt")
        cls.getMethod("getContext").invoke(null) as? Context
    } catch (t: Throwable) {
        null
    }

    private fun prefs(): SharedPreferences? {
        val ctx = appContext() ?: return null
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    var showClips: Boolean
        get() = prefs()?.getBoolean("show_clips", true) ?: true
        set(value) {
            prefs()?.edit()?.putBoolean("show_clips", value)?.apply()
        }

    /** Include the WittyTV row and its JSON catalogue (standalone extension). */
    var showWitty: Boolean
        get() = prefs()?.getBoolean("show_witty", true) ?: true
        set(value) {
            prefs()?.edit()?.putBoolean("show_witty", value)?.apply()
        }

    var token: String
        get() {
            cached?.let { return it }
            val loaded = prefs()?.getString(KEY, "")?.trim().orEmpty()
            cached = loaded
            return loaded
        }
        set(value) {
            val clean = value.trim()
            cached = clean
            prefs()?.edit()?.putString(KEY, clean)?.apply()
        }

    val hasToken: Boolean
        get() = token.isNotBlank()

    var sid: String
        get() = prefs()?.getString(SID_KEY, "")?.trim().orEmpty()
        set(value) {
            prefs()?.edit()?.putString(SID_KEY, value.trim())?.apply()
        }

    val clientId: String
        get() {
            cachedClient?.let { return it }
            val stored = prefs()?.getString(CLIENT_KEY, "")?.trim().orEmpty()
            if (stored.isNotBlank()) {
                cachedClient = stored
                return stored
            }
            val fresh = java.util.UUID.randomUUID().toString()
            cachedClient = fresh
            prefs()?.edit()?.putString(CLIENT_KEY, fresh)?.apply()
            return fresh
        }

    fun clear() {
        token = ""
        sid = ""
    }

    /** Alias used by the hub settings dialog. */
    fun clearAccount() = clear()

    /** Called by the hub plugin on startup; optional for the standalone extension. */
    fun init(context: Context) {
        prefs()
    }

    /** Restores the default settings (used by the hub reset). */
    fun reset() {
        cached = null
        cachedClient = null
        prefs()?.edit()?.clear()?.apply()
    }
}
