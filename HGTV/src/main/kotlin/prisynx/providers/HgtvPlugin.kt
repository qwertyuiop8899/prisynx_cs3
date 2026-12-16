package prisynx.providers

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class HgtvPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(
            RealtimeProvider(
                providerName = "HGTV",
                providerUrl = "https://homegardentv.it",
                onlyChannels = setOf("hgtvit")
            )
        )
    }
}
