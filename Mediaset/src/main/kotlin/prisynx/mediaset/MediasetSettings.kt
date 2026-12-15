package prisynx.mediaset

import android.content.Context
import android.content.SharedPreferences

object MediasetSettings {
    private const val PREFS_NAME = "prisynx_mediaset"
    private const val TOKEN_KEY = "mediaset_account_token"
    private const val SID_KEY = "mediaset_account_sid"
    private const val CLIENT_KEY = "mediaset_client_id"

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedClientId: String? = null

    private fun appContext(): Context? = try {
        val cls = Class.forName("com.lagradost.api.ContextHelper_androidKt")
        cls.getMethod("getContext").invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }

    private fun resolvedPrefs(): SharedPreferences? {
        prefs?.let { return it }
        val ctx = appContext() ?: return null
        return ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .also { prefs = it }
    }

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    var showLive: Boolean
        get() = resolvedPrefs()?.getBoolean("show_live", true) ?: true
        set(value) { resolvedPrefs()?.edit()?.putBoolean("show_live", value)?.apply() }

    var showClips: Boolean
        get() = resolvedPrefs()?.getBoolean("show_clips", true) ?: true
        set(value) { resolvedPrefs()?.edit()?.putBoolean("show_clips", value)?.apply() }

    /** False = ultime 100 clip (veloce e leggero); True = usa maxClips (0 = tutte senza limite). */
    var unlimitedClips: Boolean
        get() = resolvedPrefs()?.getBoolean("unlimited_clips", false) ?: false
        set(value) { resolvedPrefs()?.edit()?.putBoolean("unlimited_clips", value)?.apply() }

    /** Limite massimo clip quando unlimitedClips=true (0 = tutte senza limite). */
    var maxClips: Int
        get() = resolvedPrefs()?.getInt("max_clips", 0) ?: 0
        set(value) { resolvedPrefs()?.edit()?.putInt("max_clips", value)?.apply() }

    fun effectiveClipLimit(): Int =
        if (!unlimitedClips) 100 else if (maxClips <= 0) Int.MAX_VALUE else maxClips

    var showWitty: Boolean
        get() = resolvedPrefs()?.getBoolean("show_witty", true) ?: true
        set(value) { resolvedPrefs()?.edit()?.putBoolean("show_witty", value)?.apply() }

    var token: String
        get() {
            cachedToken?.let { return it }
            val loaded = resolvedPrefs()?.getString(TOKEN_KEY, "")?.trim().orEmpty()
            cachedToken = loaded
            return loaded
        }
        set(value) {
            val clean = value.trim()
            cachedToken = clean
            resolvedPrefs()?.edit()?.putString(TOKEN_KEY, clean)?.apply()
        }

    val hasToken: Boolean
        get() = token.isNotBlank()

    var sid: String
        get() = resolvedPrefs()?.getString(SID_KEY, "")?.trim().orEmpty()
        set(value) { resolvedPrefs()?.edit()?.putString(SID_KEY, value.trim())?.apply() }

    val clientId: String
        get() {
            cachedClientId?.let { return it }
            val stored = resolvedPrefs()?.getString(CLIENT_KEY, "")?.trim().orEmpty()
            if (stored.isNotBlank()) {
                cachedClientId = stored
                return stored
            }
            val fresh = java.util.UUID.randomUUID().toString()
            cachedClientId = fresh
            resolvedPrefs()?.edit()?.putString(CLIENT_KEY, fresh)?.apply()
            return fresh
        }

    fun clearAccount() {
        token = ""
        sid = ""
    }

    /** Facoltativo: es. https://tuo-easyproxy.hf.space (usato per estero o device senza Widevine). */
    var easyProxyUrl: String
        get() = resolvedPrefs()?.getString("easyproxy_url", "")?.trim()?.trimEnd('/').orEmpty()
        set(value) { resolvedPrefs()?.edit()?.putString("easyproxy_url", value.trim().trimEnd('/'))?.apply() }

    var easyProxyPassword: String
        get() = resolvedPrefs()?.getString("easyproxy_password", "")?.trim().orEmpty()
        set(value) { resolvedPrefs()?.edit()?.putString("easyproxy_password", value.trim())?.apply() }

    fun reset() {
        cachedToken = null
        resolvedPrefs()?.edit()?.clear()?.apply()
    }
}
