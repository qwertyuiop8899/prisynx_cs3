package prisynx.games

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.LibretroDroid
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One native game session: fullscreen GL view, on-screen gamepad, pause menu with 3 save-state
 * slots, automatic save on exit with "continue" prompt, fast-forward and the controls editor.
 */
class NativeSession(
    private val activity: Activity,
    private val game: GameItem,
    private val core: String,
    private val coreFile: File,
    private val rom: File,
    private val systemDir: File,
    private val savesDir: File,
) {
    private val main = Handler(Looper.getMainLooper())
    private val base = game.id.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(120)
    private val sramFile = File(savesDir, "$base.srm")
    private val autoFile = File(savesDir, "$base.auto.state")
    private fun slotFile(n: Int) = File(savesDir, "$base.state$n")
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Float) = (v * density).toInt()

    private lateinit var dialog: Dialog
    private lateinit var view: GLRetroView
    private lateinit var root: FrameLayout
    private var pad: NativeTouchPad? = null
    private lateinit var menuLayer: FrameLayout
    private lateinit var menuScroll: ScrollView
    private lateinit var panel: LinearLayout
    private lateinit var editorBar: LinearLayout
    private var editorInfo: TextView? = null

    private var failed = false
    private var ready = false
    private var menuOpen = false
    private var startPrompt = false
    private var editing = false
    private var busy = false
    private var exiting = false
    private var lastBack = 0L
    private var backCallback: Any? = null

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPaused(a: Activity) {
            if (a === activity) onAppBackground()
        }
        override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivityResumed(a: Activity) = Unit
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) {
            if (a === activity) runCatching { dialog.dismiss() }
        }
    }
    private var fastForward = false
    private var slot = (GamesSettings.getPref("native_slot")?.toIntOrNull() ?: 1).coerceIn(1, 3)
    private var prevOrientation: Int? = null
    private var selectDown = false
    private var startDown = false

    private val padVisible get() = pad?.visibility == View.VISIBLE

    private fun toast(msg: String) = main.post {
        runCatching { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show() }
    }

    fun show() {
        if (activity.isFinishing) return
        dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val data = GLRetroViewData().apply {
            coreFilePath = coreFile.absolutePath
            gameFilePath = rom.absolutePath
            systemDirectory = systemDir.absolutePath
            savesDirectory = savesDir.absolutePath
            saveRAMState = runCatching { sramFile.takeIf { it.exists() && it.length() > 0 }?.readBytes() }.getOrNull()
            preferLowLatencyAudio = true
        }
        view = GLRetroView(activity, data) { code, msg ->
            failed = true
            val reason = when (code) {
                LibretroDroid.ERROR_LOAD_LIBRARY -> "core non caricato"
                LibretroDroid.ERROR_LOAD_GAME -> "ROM non caricata"
                LibretroDroid.ERROR_GL_NOT_COMPATIBLE -> "OpenGL non compatibile"
                else -> msg ?: "errore $code"
            }
            toast("Motore nativo: $reason")
            runCatching { dialog.dismiss() }
        }
        view.create()
        view.onReady = { onReady() }
        view.onGamepadInput = { pad?.hideForGamepad() }
        view.onLateSram = { sram -> if (!failed) Thread { writeAtomic(sramFile, sram) }.start() }

        root = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        root.addView(view, full())

        if (GamesSettings.hasTouchscreen) {
            pad = NativeTouchPad(
                activity, core,
                { action, key -> view.sendKeyEvent(action, key, 0) },
                { source, x, y -> view.sendMotionEvent(source, x, y, 0) },
                { openMenu() }
            ).also {
                it.visibility = if (GamesSettings.showTouchControls) View.VISIBLE else View.GONE
                root.addView(it, full())
            }
        }

        menuLayer = FrameLayout(activity).apply {
            setBackgroundColor(0xD8000000.toInt())
            visibility = View.GONE
            isClickable = true
        }
        panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(18f), dp(20f), dp(16f))
            background = shape(0xF2181826.toInt(), 0xFF7C4DFF.toInt(), 20f)
        }
        menuScroll = ScrollView(activity).apply { addView(panel) }
        menuLayer.addView(menuScroll, FrameLayout.LayoutParams(dp(440f), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(menuLayer, full())

        editorBar = buildEditorBar()
        root.addView(
            editorBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(8f) }
        )

        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) updateAlign()
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            )
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
        if (!GamesSettings.isTvDevice && pad != null) {
            prevOrientation = activity.requestedOrientation
            runCatching { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER }
        }
        dialog.setCancelable(false)
        dialog.setOnKeyListener { _, keyCode, event -> onKey(keyCode, event) }
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val cb = OnBackInvokedCallback { handleBack() }
                dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
                backCallback = cb
            }
        }
        runCatching { activity.application.registerActivityLifecycleCallbacks(lifecycle) }
        dialog.setOnShowListener { view.requestFocus() }
        dialog.setOnDismissListener { onDismiss() }
        dialog.show()
    }

    private fun full() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

    private fun updateAlign() {
        if (!::view.isInitialized) return
        view.setAlignTop(root.height > root.width && padVisible)
    }

    private fun onReady() {
        ready = true
        updateAlign()
        if (autoFile.exists() && autoFile.length() > 0) {
            view.pauseEmulation()
            startPrompt = true
            buildStartMenu()
            showLayer()
        }
    }

    // ---------------------------------------------------------------- input

    private fun isBack(k: Int) = k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_BUTTON_MODE || k == KeyEvent.KEYCODE_ESCAPE

    private fun onKey(keyCode: Int, event: KeyEvent): Boolean {
        val up = event.action == KeyEvent.ACTION_UP
        val down = event.action == KeyEvent.ACTION_DOWN
        if (exiting) return true
        if (isBack(keyCode)) {
            if (up) handleBack()
            return true
        }
        if (editing) {
            if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
                if (up) finishEditing()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_BUTTON_A) {
                if (up) dialog.currentFocus?.performClick()
                return true
            }
            return false
        }
        if (menuOpen) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_START -> {
                    if (up) menuBack()
                    return true
                }
                KeyEvent.KEYCODE_BUTTON_A -> {
                    if (up) dialog.currentFocus?.performClick()
                    return true
                }
            }
            return false
        }
        val src = event.source
        if ((src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        ) pad?.hideForGamepad()
        if (keyCode == KeyEvent.KEYCODE_BUTTON_SELECT) selectDown = down
        if (keyCode == KeyEvent.KEYCODE_BUTTON_START) startDown = down
        if (selectDown && startDown && down) {
            selectDown = false
            startDown = false
            view.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_SELECT, 0)
            view.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_START, 0)
            openMenu()
            return true
        }
        return view.handleKey(event)
    }

    /** Back key, back gesture (predictive back on Android 13+) and remote Back. */
    private fun handleBack() {
        val now = SystemClock.uptimeMillis()
        if (now - lastBack < 300) return
        lastBack = now
        when {
            exiting -> Unit
            editing -> finishEditing()
            menuOpen -> menuBack()
            !ready -> exit()
            else -> openMenu()
        }
    }

    /** Home / recents / screen off: pause, show the menu and save everything right away. */
    private fun onAppBackground() {
        if (exiting || !ready || failed) return
        if (editing) finishEditing()
        if (!menuOpen) {
            pad?.releaseAll()
            view.pauseEmulation()
            startPrompt = false
            buildPauseMenu()
            showLayer()
        }
        Thread {
            view.saveState()?.let { writeAtomic(autoFile, it) }
            view.saveSram()?.let { writeAtomic(sramFile, it) }
        }.start()
    }

    // ---------------------------------------------------------------- menu

    private fun openMenu() {
        if (menuOpen || editing || !ready || failed || exiting) return
        pad?.releaseAll()
        view.pauseEmulation()
        startPrompt = false
        buildPauseMenu()
        showLayer()
        autosaveAsync()
    }

    private fun showLayer(focusTag: String? = null) {
        menuOpen = true
        val maxW = (if (root.width > 0) root.width else activity.resources.displayMetrics.widthPixels) - dp(24f)
        menuScroll.layoutParams = (menuScroll.layoutParams as FrameLayout.LayoutParams).apply { width = minOf(dp(440f), maxW) }
        menuLayer.visibility = View.VISIBLE
        view.isFocusable = false
        focus(focusTag)
    }

    private fun focus(tag: String?) {
        val target = tag?.let { panel.findViewWithTag<View>(it) } ?: firstFocusable(panel)
        target?.post {
            target.requestFocus()
            menuScroll.smoothScrollTo(0, maxOf(0, target.top - dp(60f)))
        }
    }

    private fun firstFocusable(group: ViewGroup): View? {
        for (i in 0 until group.childCount) {
            val c = group.getChildAt(i)
            if (c.isFocusable && c.tag != null && c.tag.toString().startsWith("slot").not()) return c
            if (c is ViewGroup) firstFocusable(c)?.let { return it }
        }
        return null
    }

    private fun closeMenu(resume: Boolean = true) {
        menuOpen = false
        startPrompt = false
        menuLayer.visibility = View.GONE
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.requestFocus()
        if (resume) view.resumeEmulation()
    }

    private fun menuBack() {
        if (startPrompt) continueSaved() else closeMenu()
    }

    private fun rebuild(focusTag: String?) {
        if (startPrompt) buildStartMenu() else buildPauseMenu()
        focus(focusTag)
    }

    private fun stamp(f: File): String? = f.takeIf { it.exists() && it.length() > 0 }?.let {
        SimpleDateFormat("dd/MM HH:mm", Locale.ITALY).format(Date(it.lastModified()))
    }

    private fun consoleName() = when (core) {
        "nes" -> "NES"
        "snes" -> "Super Nintendo"
        "gb" -> "Game Boy"
        "gba" -> "Game Boy Advance"
        "segaMD" -> "Mega Drive"
        "n64" -> "Nintendo 64"
        else -> "Arcade"
    }

    private fun buildStartMenu() {
        panel.removeAllViews()
        title(game.title.ifBlank { "PriSynx Games" })
        subtitle("PARTITA SALVATA TROVATA · ${stamp(autoFile) ?: ""}")
        item("continue", "▶   Continua partita") { continueSaved() }
        item("new", "★   Nuova partita") { closeMenu() }
        slotRow()
        item("load", "📂   Carica slot $slot", enabled = slotFile(slot).exists()) { loadSlot() }
        item("exit", "✕   Esci") { exit() }
        hint("Indietro = continua · La partita si salva da sola quando esci")
    }

    private fun buildPauseMenu() {
        panel.removeAllViews()
        title(game.title.ifBlank { "PriSynx Games" })
        subtitle("PAUSA · ${consoleName()}")
        item("resume", "▶   Riprendi") { closeMenu() }
        slotRow()
        item("save", "💾   Salva nello slot $slot") { saveSlot() }
        item("load", "📂   Carica slot $slot", enabled = slotFile(slot).exists()) { loadSlot() }
        item("ff", "⏩   Avanti veloce: " + if (fastForward) "ON" else "OFF") {
            fastForward = !fastForward
            view.setFastForward(fastForward)
            rebuild("ff")
        }
        pad?.let { p ->
            item("touch", "🎮   Comandi su schermo: " + if (padVisible) "ON" else "OFF") {
                p.visibility = if (padVisible) View.GONE else View.VISIBLE
                GamesSettings.showTouchControls = padVisible
                updateAlign()
                rebuild("touch")
            }
            if (padVisible) {
                item("edit", "✏️   Modifica comandi (sposta / dimensione / trasparenza)") { startEditing() }
                item("haptic", "📳   Vibrazione: " + if (p.haptics) "ON" else "OFF") {
                    p.haptics = !p.haptics
                    rebuild("haptic")
                }
            }
        }
        item("reset", "↺   Ricomincia (reset)") {
            view.reset()
            closeMenu()
            toast("Gioco riavviato")
        }
        item("exit", "✕   Esci (salvataggio automatico)") { exit() }
        hint("Indietro / B = riprendi · Telecomando: Indietro apre questo menu · Select+Start dal gamepad")
    }

    private fun shape(color: Int, stroke: Int, radiusDp: Float = 12f) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
        setStroke(dp(2f), stroke)
    }

    private fun states(normal: GradientDrawable, focused: GradientDrawable) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), focused)
        addState(intArrayOf(android.R.attr.state_pressed), focused)
        addState(intArrayOf(), normal)
    }

    private fun title(t: String) = panel.addView(TextView(activity).apply {
        text = t
        textSize = 22f
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
    })

    private fun subtitle(t: String) = panel.addView(TextView(activity).apply {
        text = t
        textSize = 12f
        letterSpacing = 0.1f
        setTextColor(0xFFB39DFF.toInt())
        gravity = Gravity.CENTER
        setPadding(0, dp(4f), 0, dp(14f))
    })

    private fun hint(t: String) = panel.addView(TextView(activity).apply {
        text = t
        textSize = 11f
        setTextColor(0x99FFFFFF.toInt())
        gravity = Gravity.CENTER
        setPadding(0, dp(8f), 0, 0)
    })

    private fun item(tag: String, label: String, enabled: Boolean = true, onClick: () -> Unit) {
        panel.addView(TextView(activity).apply {
            this.tag = tag
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            background = states(shape(0x22FFFFFF, 0x22FFFFFF), shape(0xFF7C4DFF.toInt(), Color.WHITE))
            isFocusable = true
            isClickable = true
            alpha = if (enabled) 1f else 0.45f
            setOnClickListener {
                if (busy) return@setOnClickListener
                if (enabled) onClick() else toast("Slot $slot vuoto")
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8f)
        })
    }

    private fun slotRow() {
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        for (n in 1..3) {
            val selected = n == slot
            row.addView(TextView(activity).apply {
                tag = "slot$n"
                text = "SLOT $n\n${stamp(slotFile(n)) ?: "vuoto"}"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(6f), dp(8f), dp(6f), dp(8f))
                background = states(
                    shape(if (selected) 0x667C4DFF else 0x22FFFFFF, if (selected) 0xFFB39DFF.toInt() else 0x22FFFFFF),
                    shape(0xFF7C4DFF.toInt(), Color.WHITE)
                )
                isFocusable = true
                isClickable = true
                setOnClickListener {
                    slot = n
                    GamesSettings.putPref("native_slot", n.toString())
                    rebuild("slot$n")
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = if (n == 1) 0 else dp(6f)
            })
        }
        panel.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8f)
        })
    }

    // ---------------------------------------------------------------- states

    private fun writeAtomic(f: File, bytes: ByteArray): Boolean = runCatching {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
        f.exists()
    }.getOrDefault(false)

    private fun autosaveAsync() {
        if (exiting) return
        Thread {
            view.saveState()?.let { writeAtomic(autoFile, it) }
            view.saveSram()?.let { writeAtomic(sramFile, it) }
        }.start()
    }

    private fun saveSlot() {
        busy = true
        val n = slot
        Thread {
            val ok = view.saveState()?.let { writeAtomic(slotFile(n), it) } == true
            main.post {
                busy = false
                toast(if (ok) "Salvato nello slot $n" else "Salvataggio non riuscito")
                if (menuOpen) rebuild("save")
            }
        }.start()
    }

    private fun loadSlot() {
        val f = slotFile(slot)
        if (!f.exists()) return
        busy = true
        val n = slot
        Thread {
            val ok = runCatching { view.loadState(f.readBytes()) }.getOrDefault(false)
            main.post {
                busy = false
                if (ok) {
                    toast("Caricato slot $n")
                    closeMenu()
                } else {
                    toast("Caricamento slot $n non riuscito")
                }
            }
        }.start()
    }

    private fun continueSaved() {
        val bytes = runCatching { autoFile.readBytes() }.getOrNull()
        closeMenu(resume = false)
        if (bytes == null) {
            view.resumeEmulation()
            return
        }
        Thread {
            val ok = view.loadState(bytes)
            main.post {
                view.resumeEmulation()
                if (ok) toast("Partita ripresa") else retryLoad(bytes, 6)
            }
        }.start()
    }

    // Some cores (N64) accept a state only after a few frames have run.
    private fun retryLoad(bytes: ByteArray, left: Int) {
        main.postDelayed({
            if (!dialog.isShowing || exiting) return@postDelayed
            Thread {
                val ok = view.loadState(bytes)
                main.post {
                    when {
                        ok -> toast("Partita ripresa")
                        left > 1 -> retryLoad(bytes, left - 1)
                        else -> toast("Salvataggio automatico non compatibile: nuova partita")
                    }
                }
            }.start()
        }, 600)
    }

    // ---------------------------------------------------------------- editor

    private fun buildEditorBar(): LinearLayout {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = shape(0xEE181826.toInt(), 0xFFFFD54F.toInt(), 16f)
            visibility = View.GONE
        }
        editorInfo = TextView(activity).apply {
            textSize = 12f
            setTextColor(0xFFFFD54F.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6f))
        }
        bar.addView(editorInfo)
        fun row(vararg items: Pair<String, () -> Unit>) {
            val r = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            items.forEach { (label, action) ->
                r.addView(TextView(activity).apply {
                    text = label
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                    background = states(shape(0x33FFFFFF, 0x33FFFFFF, 10f), shape(0xFF7C4DFF.toInt(), Color.WHITE, 10f))
                    isFocusable = true
                    isClickable = true
                    setOnClickListener {
                        action()
                        updateEditorInfo()
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(3f)
                    marginEnd = dp(3f)
                    bottomMargin = dp(4f)
                })
            }
            bar.addView(r)
        }
        row(
            "Scala −" to { pad?.changeScale(-0.1f); Unit },
            "Scala +" to { pad?.changeScale(0.1f); Unit },
            "Opacità −" to { pad?.changeOpacity(-0.1f); Unit },
            "Opacità +" to { pad?.changeOpacity(0.1f); Unit }
        )
        row(
            "Ripristina" to { pad?.resetLayout(); Unit },
            "✔ Fatto" to { finishEditing() }
        )
        return bar
    }

    private fun updateEditorInfo() {
        val p = pad ?: return
        editorInfo?.text = "Trascina i comandi · scala ${p.scalePercent()}% · opacità ${p.opacityPercent()}%"
    }

    private fun startEditing() {
        val p = pad ?: return
        menuOpen = false
        menuLayer.visibility = View.GONE
        editing = true
        p.editing = true
        updateEditorInfo()
        editorBar.visibility = View.VISIBLE
    }

    private fun finishEditing() {
        if (!editing) return
        pad?.editing = false
        editing = false
        editorBar.visibility = View.GONE
        toast("Layout comandi salvato")
        buildPauseMenu()
        showLayer("edit")
    }

    // ---------------------------------------------------------------- exit

    private fun exit() {
        if (exiting) return
        exiting = true
        pad?.releaseAll()
        panel.removeAllViews()
        title("Salvataggio…")
        subtitle("Chiudo il gioco e salvo la partita")
        if (menuLayer.visibility != View.VISIBLE) showLayer()
        val withState = ready && !failed
        Thread {
            val (state, sram) = view.shutdown(withState)
            if (!failed) {
                state?.let { writeAtomic(autoFile, it) }
                sram?.let { writeAtomic(sramFile, it) }
            }
            main.post { runCatching { dialog.dismiss() } }
        }.start()
    }

    private fun onDismiss() {
        exiting = true
        runCatching { activity.application.unregisterActivityLifecycleCallbacks(lifecycle) }
        if (Build.VERSION.SDK_INT >= 33) {
            (backCallback as? OnBackInvokedCallback)?.let { cb ->
                runCatching { dialog.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
            }
        }
        pad?.releaseAll()
        prevOrientation?.let { runCatching { activity.requestedOrientation = it } }
        runCatching { root.removeAllViews() }
    }
}
