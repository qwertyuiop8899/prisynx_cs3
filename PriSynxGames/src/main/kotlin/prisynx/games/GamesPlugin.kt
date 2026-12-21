package prisynx.games

import android.app.AlertDialog
import android.content.Context
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class GamesPlugin : Plugin() {
    override fun load(context: Context) {
        GamesSettings.init(context)
        registerMainAPI(GamesProvider())
        openSettings = { ctx -> showSettings(ctx) }
    }

    private fun showSettings(ctx: Context) {
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val serverLabel = TextView(ctx).apply {
            text = "Repo GitHub ROM (es. https://github.com/stremiomod/rm) oppure URL catalog.json:"
            textSize = 13f
        }
        val serverInput = EditText(ctx).apply {
            hint = GamesSettings.DEFAULT_SOURCE
            setText(GamesSettings.serverUrl)
            isSingleLine = true
        }

        val biosLabel = TextView(ctx).apply {
            text = "\nURL BIOS neogeo.zip (opzionale, se non in catalog.json):"
            textSize = 13f
        }
        val biosInput = EditText(ctx).apply {
            hint = "https://esempio.com/roms/neogeo.zip"
            setText(GamesSettings.biosUrl)
            isSingleLine = true
        }

        val touchCheck = CheckBox(ctx).apply {
            text = "Mostra comandi touch (OFF consigliato su TV con gamepad)"
            isChecked = GamesSettings.showTouchControls
        }

        val info = TextView(ctx).apply {
            val mb = GamesSettings.cacheSizeBytes() / (1024.0 * 1024.0)
            text = "\nCache ROM/BIOS: %.1f MB\nCartella salvataggi: %s".format(
                mb,
                GamesSettings.savesDir().absolutePath
            )
            textSize = 12f
        }

        root.addView(serverLabel)
        root.addView(serverInput)
        root.addView(biosLabel)
        root.addView(biosInput)
        root.addView(touchCheck)
        root.addView(info)

        AlertDialog.Builder(ctx)
            .setTitle("PriSynx Games — Impostazioni")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("Salva") { _, _ ->
                GamesSettings.serverUrl = serverInput.text?.toString().orEmpty()
                GamesSettings.biosUrl = biosInput.text?.toString().orEmpty()
                GamesSettings.showTouchControls = touchCheck.isChecked
                Toast.makeText(ctx, "Impostazioni salvate", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Svuota cache ROM") { _, _ ->
                GamesSettings.clearRomCache()
                Toast.makeText(ctx, "Cache ROM svuotata (salvataggi mantenuti)", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Chiudi", null)
            .show()
    }
}
