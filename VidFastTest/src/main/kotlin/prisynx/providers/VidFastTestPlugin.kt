package prisynx.providers

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class VidFastTestPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(VidFastTestProvider())
    }
}
