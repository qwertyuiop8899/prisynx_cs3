package prisynx.providers

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VidFastTestPlugin : Plugin() {
    override fun load(context: Context) {
        val appCtx = context.applicationContext ?: context
        VidFastTestProvider.appContext = appCtx
        VidFastTestProvider.customServer = prefs(appCtx).getString(KEY_SERVER, "")?.trim().orEmpty()
        registerMainAPI(VidFastTestProvider())
        openSettings = { ctx -> showDebugDialog(ctx) }
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("vidfast_test_prefs", Context.MODE_PRIVATE)

    private fun showDebugDialog(ctx: Context) {
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val label = TextView(ctx).apply {
            text = "Server VidFast (lascia vuoto per auto):"
            textSize = 13f
        }
        val input = EditText(ctx).apply {
            hint = "es. vRapid, alpha, charlie (vuoto = auto)"
            setText(VidFastTestProvider.customServer)
            isSingleLine = true
        }
        val diagTitle = TextView(ctx).apply {
            text = "\nDiagnostica ultima esecuzione:"
            textSize = 13f
        }
        val text = TextView(ctx).apply {
            text = VidFastTestProvider.lastDebug
            setPadding(0, pad / 2, 0, 0)
            textSize = 12f
            setTextIsSelectable(true)
        }
        root.addView(label)
        root.addView(input)
        root.addView(diagTitle)
        root.addView(text)

        val scroll = ScrollView(ctx).apply { addView(root) }
        AlertDialog.Builder(ctx)
            .setTitle("VidFastTest — Impostazioni & Log")
            .setView(scroll)
            .setPositiveButton("Salva") { _, _ ->
                val value = input.text.toString().trim()
                VidFastTestProvider.customServer = value
                prefs(ctx).edit().putString(KEY_SERVER, value).apply()
                Toast.makeText(
                    ctx,
                    if (value.isBlank()) "Server: Auto" else "Server impostato: $value",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Chiudi", null)
            .setNeutralButton("Copia log") { _, _ ->
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("VidFastTest", VidFastTestProvider.lastDebug))
                Toast.makeText(ctx, "Log copiato", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    companion object {
        private const val KEY_SERVER = "custom_server"
    }
}
