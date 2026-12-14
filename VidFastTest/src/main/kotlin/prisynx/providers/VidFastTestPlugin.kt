package prisynx.providers

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VidFastTestPlugin : Plugin() {
    override fun load(context: Context) {
        VidFastTestProvider.appContext = context.applicationContext ?: context
        registerMainAPI(VidFastTestProvider())
        openSettings = { ctx -> showDebugDialog(ctx) }
    }

    private fun showDebugDialog(ctx: Context) {
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val text = TextView(ctx).apply {
            text = VidFastTestProvider.lastDebug
            setPadding(pad, pad, pad, pad)
            textSize = 12f
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(ctx).apply { addView(text) }
        AlertDialog.Builder(ctx)
            .setTitle("VidFastTest — Diagnostica")
            .setView(scroll)
            .setPositiveButton("Chiudi", null)
            .setNeutralButton("Copia log") { _, _ ->
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("VidFastTest", VidFastTestProvider.lastDebug))
                Toast.makeText(ctx, "Log copiato", Toast.LENGTH_SHORT).show()
            }
            .show()
    }
}
