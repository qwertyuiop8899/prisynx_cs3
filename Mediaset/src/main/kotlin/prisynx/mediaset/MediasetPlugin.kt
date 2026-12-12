package prisynx.mediaset

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import prisynx.providers.MediasetProvider

@CloudstreamPlugin
class MediasetPlugin : Plugin() {
    override fun load(context: Context) {
        MediasetSettings.init(context)
        registerMainAPI(MediasetProvider())
        openSettings = { ctx -> showSettingsDialog(ctx) }
    }

    private fun showSettingsDialog(ctx: Context) {
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val liveCheck = CheckBox(ctx).apply {
            text = "Mostra canali Diretta TV"
            isChecked = MediasetSettings.showLive
        }
        val clipsCheck = CheckBox(ctx).apply {
            text = "Mostra Clip e Servizi nei programmi (es. Le Iene)"
            isChecked = MediasetSettings.showClips
        }
        val wittyCheck = CheckBox(ctx).apply {
            text = "Includi programmi WittyTV"
            isChecked = MediasetSettings.showWitty
        }
        val proxyLabel = TextView(ctx).apply {
            text = "\nEasyProxy URL (opzionale, solo per estero o box senza Widevine):"
        }
        val proxyInput = EditText(ctx).apply {
            hint = "https://esempio-easyproxy.hf.space"
            setText(MediasetSettings.easyProxyUrl)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val passInput = EditText(ctx).apply {
            hint = "EasyProxy API Password (opzionale)"
            setText(MediasetSettings.easyProxyPassword)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(liveCheck)
        root.addView(clipsCheck)
        root.addView(wittyCheck)
        root.addView(proxyLabel)
        root.addView(proxyInput)
        root.addView(passInput)

        AlertDialog.Builder(ctx)
            .setTitle("Impostazioni Mediaset & WittyTV")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("Salva") { _, _ ->
                MediasetSettings.showLive = liveCheck.isChecked
                MediasetSettings.showClips = clipsCheck.isChecked
                MediasetSettings.showWitty = wittyCheck.isChecked
                MediasetSettings.easyProxyUrl = proxyInput.text?.toString().orEmpty()
                MediasetSettings.easyProxyPassword = passInput.text?.toString().orEmpty()
            }
            .setNegativeButton("Annulla", null)
            .show()
    }
}
