package prisynx.mediaset

import android.content.Context
import android.content.SharedPreferences

object MediasetSettings {
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.applicationContext.getSharedPreferences("prisynx_mediaset", Context.MODE_PRIVATE)
        }
    }

    var showLive: Boolean
        get() = prefs?.getBoolean("show_live", true) ?: true
        set(value) { prefs?.edit()?.putBoolean("show_live", value)?.apply() }

    var showClips: Boolean
        get() = prefs?.getBoolean("show_clips", true) ?: true
        set(value) { prefs?.edit()?.putBoolean("show_clips", value)?.apply() }

    var showWitty: Boolean
        get() = prefs?.getBoolean("show_witty", true) ?: true
        set(value) { prefs?.edit()?.putBoolean("show_witty", value)?.apply() }

    /** Facoltativo: es. https://tuo-easyproxy.hf.space (usato per estero o device senza Widevine). */
    var easyProxyUrl: String
        get() = prefs?.getString("easyproxy_url", "")?.trim()?.trimEnd('/').orEmpty()
        set(value) { prefs?.edit()?.putString("easyproxy_url", value.trim().trimEnd('/'))?.apply() }

    var easyProxyPassword: String
        get() = prefs?.getString("easyproxy_password", "")?.trim().orEmpty()
        set(value) { prefs?.edit()?.putString("easyproxy_password", value.trim())?.apply() }

    fun reset() {
        prefs?.edit()?.clear()?.apply()
    }
}
