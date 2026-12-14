package prisynx.providers

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VidFastTestPlugin : Plugin() {
    override fun load(context: Context) {
        VidFastTestProvider.appContext = context.applicationContext ?: context
        registerMainAPI(VidFastTestProvider())
    }
}
