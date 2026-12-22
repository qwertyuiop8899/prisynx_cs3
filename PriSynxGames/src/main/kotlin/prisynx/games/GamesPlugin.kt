package prisynx.games

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class GamesPlugin : Plugin() {
    override fun load(context: Context) {
        GamesSettings.init(context)
        LocalGameServer.ensureStarted()
        registerMainAPI(GamesProvider())
        openSettings = { ctx ->
            val activity = (ctx as? Activity) ?: CommonActivity.activity
            if (activity != null && !activity.isFinishing) {
                GamesProvider.ensureCatalogWarmAsync()
                GameWebViewDialog.show(activity, GamesProvider.menuGameItem())
            } else {
                showSettingsDialog(ctx)
            }
        }
    }

    private fun showSettingsDialog(ctx: Context) {
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val serverLabel = TextView(ctx).apply {
            text = "Repo GitHub ROM o URL catalog.json (default):"
            textSize = 13f
        }
        val serverInput = EditText(ctx).apply {
            hint = GamesSettings.DEFAULT_SOURCE
            setText(GamesSettings.serverUrl)
            isSingleLine = true
        }

        val biosLabel = TextView(ctx).apply {
            text = "\nURL BIOS neogeo.zip (default attivo per Neo Geo / Arcade):"
            textSize = 13f
        }
        val biosInput = EditText(ctx).apply {
            hint = GamesSettings.DEFAULT_NEOGEO_BIOS
            setText(GamesSettings.biosUrl)
            isSingleLine = true
        }

        val tokenLabel = TextView(ctx).apply {
            text = "\nToken GitHub (solo per repo privato, vuoto = mantieni, \"-\" = rimuovi):"
            textSize = 13f
        }
        val tokenInput = EditText(ctx).apply {
            hint = if (GamesSettings.githubToken.isNotBlank()) "•••••• token salvato" else "ghp_… / github_pat_…"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val touchLabel = TextView(ctx).apply {
            text = "\nStile Comandi Touch:"
            textSize = 13f
        }
        val touchStyles = listOf(
            GamesSettings.TOUCH_OFF to "OFF — Solo Telecomando TV / Gamepad",
            GamesSettings.TOUCH_CLASSIC to "Stile 1: Ayu Retro (Crimson/Amber/Cyan · 85%)",
            GamesSettings.TOUCH_COMPACT to "Stile 2: Minimal Compatto (Bordi Bassi, Trasparente)",
            GamesSettings.TOUCH_NEON to "Stile 3: Cabinato Neon (Leva Touch + Tasti Colorati)"
        )
        val radioGroup = RadioGroup(ctx).apply {
            orientation = RadioGroup.VERTICAL
        }
        val currentStyle = GamesSettings.touchStyle
        val idToStyle = HashMap<Int, String>()
        touchStyles.forEachIndexed { idx, (code, label) ->
            val rb = RadioButton(ctx).apply {
                id = 1000 + idx
                text = label
            }
            idToStyle[rb.id] = code
            radioGroup.addView(rb)
            if (code == currentStyle) radioGroup.check(rb.id)
        }

        root.addView(serverLabel)
        root.addView(serverInput)
        root.addView(biosLabel)
        root.addView(biosInput)
        root.addView(tokenLabel)
        root.addView(tokenInput)
        root.addView(touchLabel)
        root.addView(radioGroup)

        AlertDialog.Builder(ctx)
            .setTitle("PriSynx Games — Impostazioni")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("Salva") { _, _ ->
                GamesSettings.serverUrl = serverInput.text?.toString().orEmpty()
                GamesSettings.biosUrl = biosInput.text?.toString().orEmpty()
                tokenInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    GamesSettings.githubToken = if (it == "-") "" else it
                }
                GamesSettings.touchStyle = idToStyle[radioGroup.checkedRadioButtonId] ?: GamesSettings.TOUCH_CLASSIC
                LocalGameServer.onReloadCatalog?.invoke()
                Toast.makeText(ctx, "Impostazioni salvate", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Ripristina Default") { _, _ ->
                GamesSettings.resetDefaults()
                GamesSettings.clearRomCache()
                LocalGameServer.onReloadCatalog?.invoke()
                Toast.makeText(ctx, "Default ripristinati & cache svuotata", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Chiudi", null)
            .show()
    }
}
