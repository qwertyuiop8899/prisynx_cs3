package prisynx.games

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.swordfish.libretrodroid.LibretroDroid
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * On-screen gamepad for the native engine (drawn on a Canvas, multi-touch, turbo buttons,
 * haptics, layout editor with drag / scale / opacity saved per console and orientation).
 */
@SuppressLint("ViewConstructor")
class NativeTouchPad(
    context: Context,
    core: String,
    private val sendKey: (action: Int, keyCode: Int) -> Unit,
    private val sendMotion: (source: Int, x: Float, y: Float) -> Unit,
    private val onMenu: () -> Unit,
) : View(context) {

    enum class Kind { DPAD, STICK, BUTTON, PILL }

    class Control(
        val id: String,
        val kind: Kind,
        val label: String,
        val key: Int,
        val sizeDp: Float,
        val color: Int,
        val defLand: PointF,
        val defPort: PointF,
        val turbo: Boolean = false,
        val motionSource: Int = -1,
    ) {
        val pos = PointF()
        var pressed = false
        var dirX = 0f
        var dirY = 0f
    }

    private val layoutId = layoutFor(core)
    private val controls: List<Control> = buildControls(layoutId)
    private val density = resources.displayMetrics.density
    private var portrait = false
    private var scale = GamesSettings.getPref("native_pad_scale")?.toFloatOrNull()?.coerceIn(0.6f, 1.8f)
        ?: if (GamesSettings.touchStyle == GamesSettings.TOUCH_COMPACT) 0.85f else 1f
    private var opacity = GamesSettings.getPref("native_pad_alpha")?.toFloatOrNull()?.coerceIn(0.15f, 1f) ?: 0.75f
    private val neon = GamesSettings.touchStyle == GamesSettings.TOUCH_NEON
    var haptics = GamesSettings.getPref("native_haptic") != "0"
        set(value) {
            field = value
            GamesSettings.putPref("native_haptic", if (value) "1" else "0")
        }

    var editing = false
        set(value) {
            if (field && !value) saveLayout()
            field = value
            releaseAll()
            invalidate()
        }

    private var hiddenByGamepad = false
    private val bound = HashMap<Int, Control>()
    private val handler = Handler(Looper.getMainLooper())
    private var turboPhase = false
    private var turboRunning = false
    private var dragControl: Control? = null
    private val dragOffset = PointF()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.YELLOW
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val rect = RectF()

    init {
        isFocusable = false
        isClickable = true
    }

    private fun radius(c: Control) = c.sizeDp * density * scale

    private fun prefKey() = "native_pad_${layoutId}_${if (portrait) "p" else "l"}"

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        portrait = h > w
        loadLayout()
    }

    private fun loadLayout() {
        if (width == 0 || height == 0) return
        val saved = GamesSettings.getPref(prefKey()).orEmpty().split(';').mapNotNull { e ->
            val id = e.substringBefore(':', "")
            val xy = e.substringAfter(':', "").split(',').mapNotNull { it.toFloatOrNull() }
            if (id.isNotEmpty() && xy.size == 2) id to PointF(xy[0], xy[1]) else null
        }.toMap()
        controls.forEach { c ->
            val f = saved[c.id] ?: if (portrait) c.defPort else c.defLand
            c.pos.set(f.x * width, f.y * height)
        }
        invalidate()
    }

    fun saveLayout() {
        if (width == 0 || height == 0) return
        GamesSettings.putPref(prefKey(), controls.joinToString(";") { "${it.id}:${it.pos.x / width},${it.pos.y / height}" })
        GamesSettings.putPref("native_pad_scale", scale.toString())
        GamesSettings.putPref("native_pad_alpha", opacity.toString())
    }

    fun resetLayout() {
        GamesSettings.putPref(prefKey(), null)
        scale = if (GamesSettings.touchStyle == GamesSettings.TOUCH_COMPACT) 0.85f else 1f
        opacity = 0.75f
        loadLayout()
    }

    fun changeScale(delta: Float) {
        scale = (scale + delta).coerceIn(0.6f, 1.8f)
        invalidate()
    }

    fun changeOpacity(delta: Float) {
        opacity = (opacity + delta).coerceIn(0.15f, 1f)
        invalidate()
    }

    fun scalePercent() = (scale * 100).toInt()
    fun opacityPercent() = (opacity * 100).toInt()

    fun hideForGamepad() {
        if (hiddenByGamepad || editing) return
        releaseAll()
        hiddenByGamepad = true
        invalidate()
    }

    fun releaseAll() {
        bound.values.toSet().forEach { release(it) }
        bound.clear()
        controls.forEach { it.pressed = false; it.dirX = 0f; it.dirY = 0f }
        invalidate()
    }

    private fun haptic() {
        if (haptics) {
            @Suppress("DEPRECATION")
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
        }
    }

    private fun hit(x: Float, y: Float): Control? {
        var best: Control? = null
        var bestD = Float.MAX_VALUE
        for (c in controls) {
            val r = radius(c)
            val inside = when (c.kind) {
                Kind.PILL -> x >= c.pos.x - r * 1.5f && x <= c.pos.x + r * 1.5f && y >= c.pos.y - r * 0.8f && y <= c.pos.y + r * 0.8f
                Kind.DPAD, Kind.STICK -> hypot(x - c.pos.x, y - c.pos.y) <= r * 1.35f
                Kind.BUTTON -> hypot(x - c.pos.x, y - c.pos.y) <= r * 1.25f
            }
            val d = hypot(x - c.pos.x, y - c.pos.y) / r
            if (inside && d < bestD) {
                best = c
                bestD = d
            }
        }
        return best
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (hiddenByGamepad) {
            hiddenByGamepad = false
            invalidate()
        }
        if (editing) return editTouch(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                pointerDown(e.getPointerId(i), e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) pointerMove(e.getPointerId(i), e.getX(i), e.getY(i))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> pointerUp(e.getPointerId(e.actionIndex))
            MotionEvent.ACTION_CANCEL -> releaseAll()
        }
        return true
    }

    private fun heldByOther(c: Control, pid: Int) = bound.any { it.key != pid && it.value === c }

    private fun pointerDown(pid: Int, x: Float, y: Float) {
        val c = hit(x, y) ?: return
        if (c.key == KEY_MENU) {
            haptic()
            onMenu()
            return
        }
        val already = bound.values.any { it === c }
        bound[pid] = c
        if (!already) press(c, x, y) else if (c.kind == Kind.DPAD || c.kind == Kind.STICK) move(c, x, y)
    }

    private fun pointerMove(pid: Int, x: Float, y: Float) {
        val c = bound[pid] ?: return
        when (c.kind) {
            Kind.DPAD, Kind.STICK -> move(c, x, y)
            Kind.BUTTON -> {
                val h = hit(x, y)
                if (h != null && h !== c && h.kind == Kind.BUTTON && h.key != KEY_MENU) {
                    if (!heldByOther(c, pid)) release(c)
                    bound[pid] = h
                    if (!h.pressed) press(h, x, y)
                }
            }
            Kind.PILL -> Unit
        }
    }

    private fun pointerUp(pid: Int) {
        val c = bound.remove(pid) ?: return
        if (bound.values.none { it === c }) release(c)
    }

    private fun press(c: Control, x: Float, y: Float) {
        when (c.kind) {
            Kind.DPAD, Kind.STICK -> move(c, x, y)
            else -> {
                c.pressed = true
                haptic()
                if (c.turbo) startTurbo() else sendKey(KeyEvent.ACTION_DOWN, c.key)
                invalidate()
            }
        }
    }

    private fun release(c: Control) {
        when (c.kind) {
            Kind.DPAD -> applyDir(c, 0f, 0f)
            Kind.STICK -> {
                c.dirX = 0f
                c.dirY = 0f
                sendMotion(c.motionSource, 0f, 0f)
            }
            else -> {
                if (c.pressed) {
                    c.pressed = false
                    sendKey(KeyEvent.ACTION_UP, c.key)
                }
            }
        }
        invalidate()
    }

    private fun move(c: Control, x: Float, y: Float) {
        val r = radius(c)
        val dx = x - c.pos.x
        val dy = y - c.pos.y
        if (c.kind == Kind.STICK) {
            var nx = dx / r
            var ny = dy / r
            val len = hypot(nx, ny)
            if (len > 1f) {
                nx /= len
                ny /= len
            }
            if (len < 0.12f) {
                nx = 0f
                ny = 0f
            }
            c.dirX = nx
            c.dirY = ny
            sendMotion(c.motionSource, nx, ny)
            invalidate()
            return
        }
        var nx = 0f
        var ny = 0f
        if (hypot(dx, dy) > r * 0.22f) {
            val a = atan2(dy, dx)
            val cx = cos(a)
            val sy = sin(a)
            nx = if (cx > 0.38f) 1f else if (cx < -0.38f) -1f else 0f
            ny = if (sy > 0.38f) 1f else if (sy < -0.38f) -1f else 0f
        }
        applyDir(c, nx, ny)
    }

    private fun applyDir(c: Control, nx: Float, ny: Float) {
        if (nx == c.dirX && ny == c.dirY) return
        if (c.motionSource >= 0) {
            sendMotion(c.motionSource, nx, ny)
        } else {
            diff(c.dirX < 0, nx < 0, KeyEvent.KEYCODE_DPAD_LEFT)
            diff(c.dirX > 0, nx > 0, KeyEvent.KEYCODE_DPAD_RIGHT)
            diff(c.dirY < 0, ny < 0, KeyEvent.KEYCODE_DPAD_UP)
            diff(c.dirY > 0, ny > 0, KeyEvent.KEYCODE_DPAD_DOWN)
        }
        if (nx != 0f || ny != 0f) haptic()
        c.dirX = nx
        c.dirY = ny
        invalidate()
    }

    private fun diff(was: Boolean, now: Boolean, key: Int) {
        if (was != now) sendKey(if (now) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, key)
    }

    private val turboTick = object : Runnable {
        override fun run() {
            val active = controls.filter { it.turbo && it.pressed }
            if (active.isEmpty()) {
                turboRunning = false
                return
            }
            turboPhase = !turboPhase
            active.forEach { sendKey(if (turboPhase) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, it.key) }
            handler.postDelayed(this, 45)
        }
    }

    private fun startTurbo() {
        if (turboRunning) return
        turboRunning = true
        turboPhase = false
        handler.post(turboTick)
    }

    private fun editTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragControl = hit(e.x, e.y)?.also { dragOffset.set(it.pos.x - e.x, it.pos.y - e.y) }
            }
            MotionEvent.ACTION_MOVE -> dragControl?.let {
                it.pos.set(
                    (e.x + dragOffset.x).coerceIn(0f, width.toFloat()),
                    (e.y + dragOffset.y).coerceIn(0f, height.toFloat())
                )
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragControl = null
        }
        return true
    }

    private fun alpha(base: Int, mult: Float = 1f): Int =
        Color.argb((Color.alpha(base) * opacity * mult).toInt().coerceIn(0, 255), Color.red(base), Color.green(base), Color.blue(base))

    override fun onDraw(canvas: Canvas) {
        if (hiddenByGamepad && !editing) return
        if (editing) canvas.drawColor(0x55000000)
        for (c in controls) {
            val r = radius(c)
            stroke.strokeWidth = max(2f, r * 0.06f)
            text.textSize = when (c.kind) {
                Kind.PILL -> r * 0.55f
                else -> r * if (c.label.length > 1) 0.5f else 0.75f
            }
            val accent = if (neon) c.color else Color.WHITE
            when (c.kind) {
                Kind.DPAD -> drawDpad(canvas, c, r, accent)
                Kind.STICK -> {
                    fill.color = alpha(0x33FFFFFF)
                    canvas.drawCircle(c.pos.x, c.pos.y, r, fill)
                    stroke.color = alpha(accent, 0.7f)
                    canvas.drawCircle(c.pos.x, c.pos.y, r, stroke)
                    fill.color = alpha(if (c.dirX != 0f || c.dirY != 0f) 0xCCFFFFFF.toInt() else 0x88FFFFFF.toInt())
                    canvas.drawCircle(c.pos.x + c.dirX * r * 0.55f, c.pos.y + c.dirY * r * 0.55f, r * 0.45f, fill)
                }
                Kind.BUTTON -> {
                    fill.color = if (c.pressed) alpha(c.color, 1f) else alpha(c.color, if (neon) 0.25f else 0.6f)
                    canvas.drawCircle(c.pos.x, c.pos.y, r, fill)
                    stroke.color = alpha(accent, if (c.pressed) 1f else 0.7f)
                    canvas.drawCircle(c.pos.x, c.pos.y, r, stroke)
                    text.color = alpha(Color.WHITE, 1f)
                    canvas.drawText(c.label, c.pos.x, c.pos.y - (text.descent() + text.ascent()) / 2, text)
                }
                Kind.PILL -> {
                    rect.set(c.pos.x - r * 1.4f, c.pos.y - r * 0.55f, c.pos.x + r * 1.4f, c.pos.y + r * 0.55f)
                    fill.color = if (c.pressed) alpha(0xCCFFFFFF.toInt()) else alpha(0x55FFFFFF)
                    canvas.drawRoundRect(rect, r * 0.55f, r * 0.55f, fill)
                    stroke.color = alpha(accent, 0.7f)
                    canvas.drawRoundRect(rect, r * 0.55f, r * 0.55f, stroke)
                    text.color = alpha(if (c.pressed) Color.BLACK else Color.WHITE, 1f)
                    canvas.drawText(c.label, c.pos.x, c.pos.y - (text.descent() + text.ascent()) / 2, text)
                }
            }
            if (editing) {
                val w = if (c.kind == Kind.PILL) r * 1.5f else r * 1.1f
                val h = if (c.kind == Kind.PILL) r * 0.75f else r * 1.1f
                canvas.drawRect(c.pos.x - w, c.pos.y - h, c.pos.x + w, c.pos.y + h, dash)
            }
        }
    }

    private fun drawDpad(canvas: Canvas, c: Control, r: Float, accent: Int) {
        val arm = r * 0.34f
        fill.color = alpha(0x22FFFFFF)
        canvas.drawCircle(c.pos.x, c.pos.y, r * 1.05f, fill)
        fill.color = alpha(0x77FFFFFF)
        rect.set(c.pos.x - r, c.pos.y - arm, c.pos.x + r, c.pos.y + arm)
        canvas.drawRoundRect(rect, arm * 0.4f, arm * 0.4f, fill)
        rect.set(c.pos.x - arm, c.pos.y - r, c.pos.x + arm, c.pos.y + r)
        canvas.drawRoundRect(rect, arm * 0.4f, arm * 0.4f, fill)
        fill.color = alpha(0xEEFFFFFF.toInt())
        if (c.dirX < 0) canvas.drawRect(c.pos.x - r, c.pos.y - arm, c.pos.x - arm, c.pos.y + arm, fill)
        if (c.dirX > 0) canvas.drawRect(c.pos.x + arm, c.pos.y - arm, c.pos.x + r, c.pos.y + arm, fill)
        if (c.dirY < 0) canvas.drawRect(c.pos.x - arm, c.pos.y - r, c.pos.x + arm, c.pos.y - arm, fill)
        if (c.dirY > 0) canvas.drawRect(c.pos.x - arm, c.pos.y + arm, c.pos.x + arm, c.pos.y + r, fill)
        stroke.color = alpha(accent, 0.6f)
        canvas.drawCircle(c.pos.x, c.pos.y, r * 1.05f, stroke)
        if (c.label.isNotEmpty()) {
            text.textSize = r * 0.32f
            text.color = alpha(Color.BLACK, 0.8f)
            canvas.drawText(c.label, c.pos.x, c.pos.y - (text.descent() + text.ascent()) / 2, text)
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    companion object {
        const val KEY_MENU = -1
        private val RED = 0xFFD03A3A.toInt()
        private val YELLOW = 0xFFE0B020.toInt()
        private val BLUE = 0xFF3A6AD0.toInt()
        private val GREEN = 0xFF2FA05A.toInt()
        private val GRAY = 0xFF6A6A78.toInt()
        private val PURPLE = 0xFF7C4DFF.toInt()

        private fun p(x: Float, y: Float) = PointF(x, y)

        fun layoutFor(core: String) = when (core) {
            "nes", "gb" -> "nes"
            "gba" -> "gba"
            "snes" -> "snes"
            "segaMD" -> "md"
            "n64" -> "n64"
            else -> "arcade"
        }

        private fun menu() = Control("menu", Kind.PILL, "MENU", KEY_MENU, 24f, PURPLE, p(0.08f, 0.07f), p(0.5f, 0.52f))
        private fun select(label: String = "SELECT") =
            Control("select", Kind.PILL, label, KeyEvent.KEYCODE_BUTTON_SELECT, 24f, GRAY, p(0.42f, 0.92f), p(0.38f, 0.94f))
        private fun start() =
            Control("start", Kind.PILL, "START", KeyEvent.KEYCODE_BUTTON_START, 24f, GRAY, p(0.58f, 0.92f), p(0.62f, 0.94f))
        private fun dpad() = Control("dpad", Kind.DPAD, "", 0, 64f, GRAY, p(0.13f, 0.64f), p(0.24f, 0.73f))

        private fun buildControls(layout: String): List<Control> = when (layout) {
            "nes" -> listOf(
                dpad(),
                Control("b", Kind.BUTTON, "B", KeyEvent.KEYCODE_BUTTON_B, 36f, RED, p(0.80f, 0.74f), p(0.64f, 0.78f)),
                Control("a", Kind.BUTTON, "A", KeyEvent.KEYCODE_BUTTON_A, 36f, RED, p(0.92f, 0.62f), p(0.86f, 0.71f)),
                Control("tb", Kind.BUTTON, "TB", KeyEvent.KEYCODE_BUTTON_B, 27f, 0xFF8A2A2A.toInt(), p(0.78f, 0.48f), p(0.60f, 0.63f), turbo = true),
                Control("ta", Kind.BUTTON, "TA", KeyEvent.KEYCODE_BUTTON_A, 27f, 0xFF8A2A2A.toInt(), p(0.90f, 0.36f), p(0.82f, 0.56f), turbo = true),
                select(), start(), menu()
            )
            "gba" -> listOf(
                dpad(),
                Control("b", Kind.BUTTON, "B", KeyEvent.KEYCODE_BUTTON_B, 36f, PURPLE, p(0.80f, 0.76f), p(0.64f, 0.80f)),
                Control("a", Kind.BUTTON, "A", KeyEvent.KEYCODE_BUTTON_A, 36f, PURPLE, p(0.92f, 0.62f), p(0.86f, 0.72f)),
                Control("l", Kind.PILL, "L", KeyEvent.KEYCODE_BUTTON_L1, 28f, GRAY, p(0.10f, 0.30f), p(0.12f, 0.58f)),
                Control("r", Kind.PILL, "R", KeyEvent.KEYCODE_BUTTON_R1, 28f, GRAY, p(0.90f, 0.30f), p(0.88f, 0.58f)),
                select(), start(), menu()
            )
            "snes" -> listOf(
                dpad(),
                Control("a", Kind.BUTTON, "A", KeyEvent.KEYCODE_BUTTON_A, 30f, RED, p(0.92f, 0.62f), p(0.90f, 0.74f)),
                Control("b", Kind.BUTTON, "B", KeyEvent.KEYCODE_BUTTON_B, 30f, YELLOW, p(0.853f, 0.77f), p(0.75f, 0.81f)),
                Control("y", Kind.BUTTON, "Y", KeyEvent.KEYCODE_BUTTON_Y, 30f, GREEN, p(0.786f, 0.62f), p(0.60f, 0.74f)),
                Control("x", Kind.BUTTON, "X", KeyEvent.KEYCODE_BUTTON_X, 30f, BLUE, p(0.853f, 0.47f), p(0.75f, 0.67f)),
                Control("l", Kind.PILL, "L", KeyEvent.KEYCODE_BUTTON_L1, 28f, GRAY, p(0.10f, 0.30f), p(0.12f, 0.58f)),
                Control("r", Kind.PILL, "R", KeyEvent.KEYCODE_BUTTON_R1, 28f, GRAY, p(0.90f, 0.30f), p(0.88f, 0.58f)),
                select(), start(), menu()
            )
            "md" -> listOf(
                dpad(),
                // genesis_plus_gx: RetroPad Y=A, B=B, A=C, L=X, X=Y, R=Z, Select=Mode
                Control("a", Kind.BUTTON, "A", KeyEvent.KEYCODE_BUTTON_Y, 32f, GRAY, p(0.72f, 0.74f), p(0.56f, 0.80f)),
                Control("b", Kind.BUTTON, "B", KeyEvent.KEYCODE_BUTTON_B, 32f, GRAY, p(0.83f, 0.67f), p(0.74f, 0.76f)),
                Control("c", Kind.BUTTON, "C", KeyEvent.KEYCODE_BUTTON_A, 32f, GRAY, p(0.94f, 0.60f), p(0.92f, 0.72f)),
                Control("x", Kind.BUTTON, "X", KeyEvent.KEYCODE_BUTTON_L1, 22f, 0xFF44444E.toInt(), p(0.72f, 0.50f), p(0.56f, 0.68f)),
                Control("y", Kind.BUTTON, "Y", KeyEvent.KEYCODE_BUTTON_X, 22f, 0xFF44444E.toInt(), p(0.83f, 0.43f), p(0.74f, 0.64f)),
                Control("z", Kind.BUTTON, "Z", KeyEvent.KEYCODE_BUTTON_R1, 22f, 0xFF44444E.toInt(), p(0.94f, 0.36f), p(0.92f, 0.60f)),
                select("MODE"), start(), menu()
            )
            "n64" -> listOf(
                Control("stick", Kind.STICK, "", 0, 60f, GRAY, p(0.13f, 0.64f), p(0.24f, 0.70f), motionSource = LibretroDroid.MOTION_SOURCE_ANALOG_LEFT),
                // mupen64plus-next: RetroPad B=A, Y=B, L2=Z, right analog = C buttons
                Control("a", Kind.BUTTON, "A", KeyEvent.KEYCODE_BUTTON_B, 34f, BLUE, p(0.84f, 0.76f), p(0.82f, 0.82f)),
                Control("b", Kind.BUTTON, "B", KeyEvent.KEYCODE_BUTTON_Y, 30f, GREEN, p(0.72f, 0.66f), p(0.60f, 0.78f)),
                Control("c", Kind.DPAD, "C", 0, 44f, YELLOW, p(0.88f, 0.40f), p(0.78f, 0.62f), motionSource = LibretroDroid.MOTION_SOURCE_ANALOG_RIGHT),
                Control("z", Kind.PILL, "Z", KeyEvent.KEYCODE_BUTTON_L2, 26f, GRAY, p(0.28f, 0.86f), p(0.20f, 0.88f)),
                Control("l", Kind.PILL, "L", KeyEvent.KEYCODE_BUTTON_L1, 28f, GRAY, p(0.10f, 0.30f), p(0.12f, 0.56f)),
                Control("r", Kind.PILL, "R", KeyEvent.KEYCODE_BUTTON_R1, 28f, GRAY, p(0.90f, 0.22f), p(0.88f, 0.56f)),
                Control("start", Kind.PILL, "START", KeyEvent.KEYCODE_BUTTON_START, 24f, RED, p(0.50f, 0.92f), p(0.50f, 0.94f)),
                menu()
            )
            else -> listOf(
                dpad(),
                Control("y", Kind.BUTTON, "Y", KeyEvent.KEYCODE_BUTTON_Y, 30f, GRAY, p(0.70f, 0.56f), p(0.52f, 0.72f)),
                Control("x", Kind.BUTTON, "X", KeyEvent.KEYCODE_BUTTON_X, 30f, GRAY, p(0.80f, 0.56f), p(0.70f, 0.72f)),
                Control("l", Kind.BUTTON, "L", KeyEvent.KEYCODE_BUTTON_L1, 30f, GRAY, p(0.90f, 0.56f), p(0.88f, 0.72f)),
                Control("b", Kind.BUTTON, "B", KeyEvent.KEYCODE_BUTTON_B, 30f, RED, p(0.70f, 0.74f), p(0.52f, 0.81f)),
                Control("a", Kind.BUTTON, "A", KeyEvent.KEYCODE_BUTTON_A, 30f, RED, p(0.80f, 0.74f), p(0.70f, 0.81f)),
                Control("r", Kind.BUTTON, "R", KeyEvent.KEYCODE_BUTTON_R1, 30f, RED, p(0.90f, 0.74f), p(0.88f, 0.81f)),
                select("COIN"), start(), menu()
            )
        }
    }
}
