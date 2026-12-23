package prisynx.mediaset

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import kotlinx.coroutines.runBlocking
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
        val clipSteps = intArrayOf(100, 250, 500, 1000, 2000, 5000, 0)
        fun clipLabel(v: Int): String = if (v <= 0) "TUTTE" else v.toString()
        var maxClips = MediasetSettings.maxClips.let { if (it in clipSteps) it else 0 }
        val sliderTitle = TextView(ctx).apply {
            text = "Limite Clip e Servizi: " + clipLabel(maxClips) + "  (◀ ▶ per cambiare)"
            setPadding(pad / 2, pad / 4, 0, 0)
        }
        val seekBar = SeekBar(ctx).apply {
            max = clipSteps.lastIndex
            progress = clipSteps.indexOf(maxClips)
            isFocusable = true
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, pos: Int, fromUser: Boolean) {
                    maxClips = clipSteps[pos.coerceIn(0, clipSteps.lastIndex)]
                    sliderTitle.text = "Limite Clip e Servizi: " + clipLabel(maxClips) + "  (◀ ▶ per cambiare)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val sliderBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (MediasetSettings.unlimitedClips) View.VISIBLE else View.GONE
            addView(sliderTitle)
            addView(seekBar)
        }
        val unlimitedClipsCheck = CheckBox(ctx).apply {
            text = "Più di 100 Clip e Servizi (OFF = ultime 100, ON = scegli il limite)"
            isChecked = MediasetSettings.unlimitedClips
            setOnCheckedChangeListener { _, checked -> sliderBox.visibility = if (checked) View.VISIBLE else View.GONE }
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
        val accountLabel = TextView(ctx).apply {
            text = if (MediasetSettings.hasToken) "\nAccount Mediaset: collegato" else "\nAccount Mediaset (opzionale, SVOD):"
        }
        val qrBtn = Button(ctx).apply {
            text = if (MediasetSettings.hasToken) "Ricollega account con QR" else "Accedi con QR Mediaset"
            setOnClickListener {
                showQrDialog(ctx) {
                    accountLabel.text = if (MediasetSettings.hasToken) "\nAccount Mediaset: collegato" else "\nAccount Mediaset (opzionale, SVOD):"
                }
            }
        }
        val clearAcctBtn = Button(ctx).apply {
            text = "Rimuovi account collegato"
            visibility = if (MediasetSettings.hasToken) View.VISIBLE else View.GONE
            setOnClickListener {
                MediasetSettings.clearAccount()
                accountLabel.text = "\nAccount Mediaset (opzionale, SVOD):"
                visibility = View.GONE
                Toast.makeText(ctx, "Account Mediaset rimosso", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(liveCheck)
        root.addView(clipsCheck)
        root.addView(unlimitedClipsCheck)
        root.addView(sliderBox)
        root.addView(wittyCheck)
        root.addView(proxyLabel)
        root.addView(proxyInput)
        root.addView(passInput)
        root.addView(accountLabel)
        root.addView(qrBtn)
        root.addView(clearAcctBtn)

        AlertDialog.Builder(ctx)
            .setTitle("Impostazioni Mediaset & WittyTV")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("Salva") { _, _ ->
                MediasetSettings.showLive = liveCheck.isChecked
                MediasetSettings.showClips = clipsCheck.isChecked
                MediasetSettings.unlimitedClips = unlimitedClipsCheck.isChecked
                MediasetSettings.maxClips = maxClips
                MediasetSettings.showWitty = wittyCheck.isChecked
                MediasetSettings.easyProxyUrl = proxyInput.text?.toString().orEmpty()
                MediasetSettings.easyProxyPassword = passInput.text?.toString().orEmpty()
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun showQrDialog(ctx: Context, onLinked: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val status = TextView(ctx).apply { text = "Creo il codice di accesso…" }
        val pinView = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            gravity = Gravity.CENTER
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        val qrSize = (180 * ctx.resources.displayMetrics.density).toInt()
        val qr = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize).apply { gravity = Gravity.CENTER_HORIZONTAL }
        }
        box.addView(status)
        box.addView(qr)
        box.addView(pinView)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val pinRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Accedi con QR Mediaset")
            .setView(ScrollView(ctx).apply { addView(box) })
            .setPositiveButton("Apri pagina") { _, _ ->
                val p = pinRef.get() ?: return@setPositiveButton
                runCatching {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(MediasetAuth.activationUrl(p))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            .setNegativeButton("Annulla", null)
            .create()
        dialog.setOnDismissListener { cancelled.set(true) }
        dialog.show()
        Thread {
            val action = runBlocking { MediasetAuth.createAction() } ?: run {
                main.post { Toast.makeText(ctx, "Codice QR non disponibile", Toast.LENGTH_SHORT).show(); dialog.dismiss() }
                return@Thread
            }
            pinRef.set(action.pin)
            main.post {
                status.text = "Conferma su Mediaset Infinity col codice:"
                pinView.text = action.pin
                if (action.qrBase64.isNotBlank()) {
                    runCatching {
                        val bytes = Base64.decode(action.qrBase64, Base64.DEFAULT)
                        qr.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                        qr.visibility = View.VISIBLE
                    }
                }
            }
            val result = runBlocking { MediasetAuth.waitForSession(action.pin, action.ttlEpochSeconds, { cancelled.get() }) }
            if (cancelled.get()) return@Thread
            if (result is MediasetAuth.WaitResult.Success) {
                MediasetSettings.token = result.session.beToken
                MediasetSettings.sid = result.session.sid
                main.post { Toast.makeText(ctx, "Account Mediaset collegato", Toast.LENGTH_SHORT).show(); dialog.dismiss(); onLinked() }
            } else {
                main.post { Toast.makeText(ctx, "Accesso non completato, riprova", Toast.LENGTH_SHORT).show(); dialog.dismiss() }
            }
        }.start()
    }
}
