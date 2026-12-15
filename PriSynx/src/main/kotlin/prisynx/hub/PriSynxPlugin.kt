package prisynx.hub

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import prisynx.mediaset.MediasetSettings
import prisynx.providers.KissKHSettings
import prisynx.providers.VidFastProvider

@CloudstreamPlugin
class PriSynxPlugin : Plugin() {
    override fun load(context: Context) {
        HubSettings.init(context)
        TopX.init(context)
        TmdbHomeCache.init(context)
        KissKHSettings.attach(context)
        MediasetSettings.init(context)
        VidFastProvider.appContext = context
        registerMainAPI(PriSynxProvider())
        openSettings = { ctx -> HubSettingsDialog.show(ctx) }
    }
}
