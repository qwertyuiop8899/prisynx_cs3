package prisynx.providers.core

/**
 * safego.cc "Verifica grafica" captcha: a 320x160 PNG board with one flat-colored shape per tile
 * and a prompt such as "Clicca sul riquadro con triangolo giallo". The answer is the click
 * position (tile_x/tile_y, board pixels). Identical decoy tiles can exist and the server accepts
 * only one of them, so callers retry on a fresh board.
 */
private val BOARD_COLORS = listOf(
    "rosso" to intArrayOf(220, 68, 82),
    "verde" to intArrayOf(34, 197, 94),
    "blu" to intArrayOf(59, 130, 246),
    "giallo" to intArrayOf(245, 158, 11),
    "arancione" to intArrayOf(249, 115, 22),
    "viola" to intArrayOf(168, 85, 247),
    "rosa" to intArrayOf(236, 72, 153),
    "azzurro" to intArrayOf(6, 182, 212)
)

private val BOARD_SHAPES = mapOf(
    "quadrat" to "quadrato",
    "cerchi" to "cerchio",
    "circol" to "cerchio",
    "triangol" to "triangolo",
    "romb" to "rombo",
    "rettangol" to "rettangolo"
)

private const val COLOR_TOLERANCE_SQ = 45 * 45

internal data class BoardShape(val color: String, val shape: String, val cx: Int, val cy: Int)

/** Parses the prompt into (shape, color); either may be null when the wording is unknown. */
internal fun parseBoardPrompt(prompt: String): Pair<String?, String?> {
    val words = prompt.lowercase().split(Regex("[^a-zàèéìòù]+")).filter { it.isNotBlank() }
    val shape = words.firstNotNullOfOrNull { w -> BOARD_SHAPES.entries.firstOrNull { w.startsWith(it.key) }?.value }
    val color = words.firstNotNullOfOrNull { w ->
        BOARD_COLORS.firstOrNull { (name, _) -> w == name || (name.length > 3 && w.startsWith(name.dropLast(1))) }?.first
    }
    return shape to color
}

/** Finds the flat-colored shapes on the board (ARGB pixels, row-major). */
internal fun findBoardShapes(pixels: IntArray, w: Int, h: Int): List<BoardShape> {
    val label = IntArray(w * h) { i ->
        val p = pixels[i]
        val r = (p shr 16) and 0xff
        val g = (p shr 8) and 0xff
        val b = p and 0xff
        var best = -1
        var bestD = COLOR_TOLERANCE_SQ
        BOARD_COLORS.forEachIndexed { idx, (_, c) ->
            val d = (r - c[0]) * (r - c[0]) + (g - c[1]) * (g - c[1]) + (b - c[2]) * (b - c[2])
            if (d < bestD) {
                bestD = d
                best = idx
            }
        }
        best
    }
    val comp = IntArray(w * h) { -1 }
    val out = ArrayList<BoardShape>()
    val minArea = maxOf(60, w * h / 200)
    val stack = IntArray(w * h)
    var nextId = 0
    for (start in 0 until w * h) {
        if (label[start] < 0 || comp[start] >= 0) continue
        val id = nextId++
        val col = label[start]
        var sp = 0
        stack[sp++] = start
        comp[start] = id
        var area = 0
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        while (sp > 0) {
            val p = stack[--sp]
            area++
            val x = p % w
            val y = p / w
            if (x < x0) x0 = x
            if (x > x1) x1 = x
            if (y < y0) y0 = y
            if (y > y1) y1 = y
            if (x > 0 && comp[p - 1] < 0 && label[p - 1] == col) { comp[p - 1] = id; stack[sp++] = p - 1 }
            if (x < w - 1 && comp[p + 1] < 0 && label[p + 1] == col) { comp[p + 1] = id; stack[sp++] = p + 1 }
            if (y > 0 && comp[p - w] < 0 && label[p - w] == col) { comp[p - w] = id; stack[sp++] = p - w }
            if (y < h - 1 && comp[p + w] < 0 && label[p + w] == col) { comp[p + w] = id; stack[sp++] = p + w }
        }
        if (area < minArea) continue
        val bw = x1 - x0 + 1
        val bh = y1 - y0 + 1
        fun rowWidth(frac: Double): Int {
            val y = y0 + ((bh - 1) * frac).toInt()
            var n = 0
            for (x in x0..x1) if (comp[y * w + x] == id) n++
            return n
        }
        val fill = area.toDouble() / (bw * bh)
        val asym = kotlin.math.abs(rowWidth(0.25) - rowWidth(0.75)).toDouble() / bw
        val shape = when {
            fill >= 0.9 -> if (maxOf(bw, bh).toDouble() / minOf(bw, bh) > 1.3) "rettangolo" else "quadrato"
            asym >= 0.25 -> "triangolo"
            fill >= 0.66 -> "cerchio"
            else -> "rombo"
        }
        out.add(BoardShape(BOARD_COLORS[col].first, shape, (x0 + x1) / 2, (y0 + y1) / 2))
    }
    return out
}

/** Returns the click position (board pixels) for the prompt, or null if no shape matches. */
internal fun pickBoardTile(pixels: IntArray, w: Int, h: Int, prompt: String): Pair<Int, Int>? {
    val (shape, color) = parseBoardPrompt(prompt)
    if (shape == null && color == null) return null
    val shapes = findBoardShapes(pixels, w, h)
    val matches = shapes.filter { (color == null || it.color == color) && (shape == null || it.shape == shape) }
    val pick = matches.randomOrNull() ?: return null
    return pick.cx to pick.cy
}

/** Decodes the board PNG (data URI or bare base64) and solves it. */
internal fun solveSafegoBoard(dataUriOrB64: String, prompt: String): Pair<Int, Int>? = runCatching {
    val clean = dataUriOrB64.replace(Regex("^data:image/[a-z]+;base64,", RegexOption.IGNORE_CASE), "").trim()
    val bytes = java.util.Base64.getMimeDecoder().decode(clean)
    val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    try {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        pickBoardTile(pixels, w, h, prompt)
    } finally {
        bmp.recycle()
    }
}.getOrNull()
