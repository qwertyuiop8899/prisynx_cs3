package prisynx.providers.core

import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.delay
import okhttp3.FormBody
import java.io.ByteArrayInputStream
import java.util.zip.InflaterInputStream

private const val CLICKA_UA =
    "Mozilla/5.0 (Linux; Android 13; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
private const val HOST_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

private val MD_HOSTS = listOf("mixdrop.ag", "mixdrop.ps", "miixdrop.net", "m1xdrop.net")
internal val MD_HOST_REGEX = Regex("m[i1!]{1,2}x_?d[r]{1,2}[o0]p", RegexOption.IGNORE_CASE)

data class ClickaStream(
    val url: String,
    val player: String,
    val isHls: Boolean,
    val headers: Map<String, String>
)

private data class ClickaPage(val code: Int, val text: String, val url: String)

// 10x10-row bitmap templates for safego.cc numeric PNG captchas (digits 0..9).
private val DIGIT_TEMPLATES: Array<Pair<Int, Array<IntArray>>> = arrayOf(
    8 to arrayOf(
        intArrayOf(0, 0, 0, 1, 1, 0, 0, 0),
        intArrayOf(0, 0, 1, 1, 1, 1, 0, 0),
        intArrayOf(0, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(0, 0, 1, 1, 1, 1, 0, 0),
        intArrayOf(0, 0, 0, 1, 1, 0, 0, 0)
    ),
    3 to arrayOf(
        intArrayOf(0, 1, 1),
        intArrayOf(1, 1, 1),
        intArrayOf(1, 1, 1),
        intArrayOf(0, 1, 1),
        intArrayOf(0, 1, 1),
        intArrayOf(0, 1, 1),
        intArrayOf(0, 1, 1),
        intArrayOf(0, 1, 1),
        intArrayOf(0, 1, 1),
        intArrayOf(1, 1, 1)
    ),
    7 to arrayOf(
        intArrayOf(0, 1, 1, 1, 1, 0, 0),
        intArrayOf(1, 1, 0, 0, 1, 1, 0),
        intArrayOf(1, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 1, 1, 0),
        intArrayOf(0, 0, 0, 1, 1, 0, 0),
        intArrayOf(0, 0, 1, 1, 0, 0, 0),
        intArrayOf(0, 1, 1, 0, 0, 0, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 0),
        intArrayOf(1, 1, 1, 1, 1, 1, 1)
    ),
    5 to arrayOf(
        intArrayOf(1, 1, 1, 0, 0),
        intArrayOf(0, 0, 1, 1, 0),
        intArrayOf(0, 0, 0, 1, 1),
        intArrayOf(0, 0, 1, 1, 0),
        intArrayOf(1, 1, 1, 0, 0),
        intArrayOf(0, 0, 1, 1, 0),
        intArrayOf(0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 1, 1),
        intArrayOf(0, 0, 1, 1, 0),
        intArrayOf(1, 1, 1, 0, 0)
    ),
    6 to arrayOf(
        intArrayOf(0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 1, 1, 1),
        intArrayOf(0, 0, 1, 1, 1, 1),
        intArrayOf(0, 1, 1, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 1, 1),
        intArrayOf(1, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 1, 1, 1, 1),
        intArrayOf(0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 1, 1)
    ),
    8 to arrayOf(
        intArrayOf(1, 1, 1, 1, 1, 1, 1, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 0, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 0, 0),
        intArrayOf(1, 1, 0, 1, 1, 1, 0, 0),
        intArrayOf(1, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(0, 0, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(0, 0, 1, 1, 1, 1, 0, 0)
    ),
    7 to arrayOf(
        intArrayOf(0, 0, 1, 1, 1, 1, 0),
        intArrayOf(0, 1, 1, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 0),
        intArrayOf(1, 1, 0, 1, 1, 1, 0),
        intArrayOf(1, 1, 1, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1),
        intArrayOf(0, 1, 1, 0, 0, 1, 1),
        intArrayOf(0, 0, 1, 1, 1, 1, 0)
    ),
    8 to arrayOf(
        intArrayOf(1, 1, 1, 1, 1, 1, 1, 1),
        intArrayOf(0, 0, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 0, 1, 1, 0),
        intArrayOf(0, 0, 0, 0, 1, 1, 0, 0),
        intArrayOf(0, 0, 0, 1, 1, 0, 0, 0),
        intArrayOf(0, 0, 1, 1, 0, 0, 0, 0),
        intArrayOf(0, 1, 1, 0, 0, 0, 0, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 0, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 0, 0)
    ),
    8 to arrayOf(
        intArrayOf(0, 0, 1, 1, 1, 1, 0, 0),
        intArrayOf(0, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(0, 0, 1, 1, 1, 1, 0, 0),
        intArrayOf(0, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 0, 0, 1, 1),
        intArrayOf(0, 1, 1, 0, 0, 1, 1, 0),
        intArrayOf(0, 0, 1, 1, 1, 1, 0, 0)
    ),
    7 to arrayOf(
        intArrayOf(0, 1, 1, 1, 1, 0, 0),
        intArrayOf(1, 1, 0, 0, 1, 1, 0),
        intArrayOf(1, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 1, 1, 1),
        intArrayOf(0, 1, 1, 1, 0, 1, 1),
        intArrayOf(0, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 0, 0, 0, 0, 1, 1),
        intArrayOf(1, 1, 0, 0, 1, 1, 0),
        intArrayOf(0, 1, 1, 1, 1, 0, 0)
    )
)

/** Solve numeric PNG captcha embedded in safego.cc using pure-Kotlin PNG decoding + template OCR. */
internal fun solveSafegoOcr(dataUriOrB64: String): String? = runCatching {
    val clean = dataUriOrB64.replace(Regex("^data:image/[a-z]+;base64,", RegexOption.IGNORE_CASE), "").trim()
    val bytes = decodeB64(clean) ?: return null
    if (bytes.size < 8 || (bytes[0].toInt() and 0xff) != 137 || bytes[1] != 'P'.code.toByte() ||
        bytes[2] != 'N'.code.toByte() || bytes[3] != 'G'.code.toByte()
    ) return null

    fun u32(off: Int): Int =
        ((bytes[off].toInt() and 0xff) shl 24) or
            ((bytes[off + 1].toInt() and 0xff) shl 16) or
            ((bytes[off + 2].toInt() and 0xff) shl 8) or
            (bytes[off + 3].toInt() and 0xff)

    var pos = 8
    var width = 0
    var height = 0
    var bitDepth = 0
    var colorType = 0
    val idat = ArrayList<ByteArray>()
    while (pos + 12 <= bytes.size) {
        val len = u32(pos)
        if (len < 0 || pos + 12 + len > bytes.size) break
        val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
        when (type) {
            "IHDR" -> {
                width = u32(pos + 8)
                height = u32(pos + 12)
                bitDepth = bytes[pos + 16].toInt() and 0xff
                colorType = bytes[pos + 17].toInt() and 0xff
            }
            "IDAT" -> idat.add(bytes.copyOfRange(pos + 8, pos + 8 + len))
            "IEND" -> break
        }
        pos += 12 + len
    }
    if (width <= 0 || height <= 0 || bitDepth != 8 || (colorType != 2 && colorType != 6)) return null
    val bpp = if (colorType == 6) 4 else 3
    val rawIdat = ByteArray(idat.sumOf { it.size })
    var off = 0
    for (chunk in idat) {
        System.arraycopy(chunk, 0, rawIdat, off, chunk.size)
        off += chunk.size
    }
    val decompressed = InflaterInputStream(ByteArrayInputStream(rawIdat)).use { it.readBytes() }
    val rowBytes = width * bpp
    if (decompressed.size < height * (rowBytes + 1)) return null

    val bin = Array(height) { IntArray(width) }
    var dpos = 0
    var prevRow: IntArray? = null
    for (y in 0 until height) {
        val filter = decompressed[dpos++].toInt() and 0xff
        val row = IntArray(rowBytes)
        for (x in 0 until rowBytes) {
            val raw = decompressed[dpos++].toInt() and 0xff
            val left = if (x >= bpp) row[x - bpp] else 0
            val up = prevRow?.get(x) ?: 0
            val upLeft = if (x >= bpp && prevRow != null) prevRow[x - bpp] else 0
            row[x] = when (filter) {
                0 -> raw
                1 -> (raw + left) and 0xff
                2 -> (raw + up) and 0xff
                3 -> (raw + ((left + up) ushr 1)) and 0xff
                4 -> {
                    val p = left + up - upLeft
                    val pa = kotlin.math.abs(p - left)
                    val pb = kotlin.math.abs(p - up)
                    val pc = kotlin.math.abs(p - upLeft)
                    val pr = when {
                        pa <= pb && pa <= pc -> left
                        pb <= pc -> up
                        else -> upLeft
                    }
                    (raw + pr) and 0xff
                }
                else -> raw
            }
        }
        prevRow = row
        for (x in 0 until width) {
            val idx = x * bpp
            val r = row[idx]
            val g = row[idx + 1]
            val b = row[idx + 2]
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            bin[y][x] = if (r < 110 && g < 110 && b < 170 && mx - mn < 80) 1 else 0
        }
    }

    val colCount = IntArray(width) { x -> (0 until height).count { y -> bin[y][x] == 1 } }
    val threshold = (height * 0.1).toInt()
    val segs = ArrayList<IntRange>()
    var inChar = false
    var start = 0
    for (x in 0 until width) {
        if (colCount[x] >= threshold) {
            if (!inChar) {
                start = x
                inChar = true
            }
        } else if (inChar) {
            if (x - start >= 2) segs.add(start until x)
            inChar = false
        }
    }
    if (inChar && width - start >= 2) segs.add(start until width)
    val refined = segs.filter { (it.last - it.first + 1) in 2..(width * 0.5).toInt() }
    if (refined.size !in 3..6) return null

    val out = StringBuilder(refined.size)
    for (seg in refined) {
        var y1 = height
        var y2 = -1
        for (y in 0 until height) {
            if (seg.any { x -> bin[y][x] == 1 }) {
                if (y < y1) y1 = y
                if (y > y2) y2 = y
            }
        }
        if (y2 < y1) return null
        val ch = y2 - y1 + 1
        if (ch != 10) return null
        val cw = seg.last - seg.first + 1
        val crop = Array(ch) { rowIdx -> IntArray(cw) { colIdx -> bin[y1 + rowIdx][seg.first + colIdx] } }

        fun match(maxDiff: Int): Pair<Int, Double> {
            var bestDigit = -1
            var bestScore = 0.0
            for (d in 0..9) {
                val (tw, pixels) = DIGIT_TEMPLATES[d]
                if (kotlin.math.abs(cw - tw) > maxDiff) continue
                val sw = minOf(cw, tw)
                val lw = maxOf(cw, tw)
                val shortArr = if (cw < tw) crop else pixels
                val longArr = if (cw < tw) pixels else crop
                var maxScore = 0.0
                for (offset in 0..(lw - sw)) {
                    var matches = 0
                    for (y in 0 until 10) {
                        for (x in 0 until sw) {
                            if (shortArr[y][x] == longArr[y][offset + x]) matches++
                        }
                    }
                    val score = matches.toDouble() / (sw * 10)
                    if (score > maxScore) maxScore = score
                }
                if (maxScore > bestScore) {
                    bestScore = maxScore
                    bestDigit = d
                }
            }
            return bestDigit to bestScore
        }

        val (d1, s1) = match(2)
        val digit = if (s1 >= 0.75) d1 else {
            val (d2, s2) = match(3)
            if (s2 >= 0.60) d2 else -1
        }
        if (digit < 0) return null
        out.append(digit)
    }
    out.toString()
}.getOrNull()

// ---------------------------------------------------------------- cookie jar & HTTP hops

private fun hostOf(url: String): String =
    Regex("^https?://([^/:]+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.lowercase() ?: ""

private fun cookieHeader(jar: Map<String, MutableMap<String, String>>, url: String): String {
    val host = hostOf(url)
    if (host.isBlank()) return ""
    val parts = host.split('.')
    val out = ArrayList<String>()
    for (i in parts.indices) {
        jar[parts.subList(i, parts.size).joinToString(".")]?.forEach { (k, v) -> out.add("$k=$v") }
    }
    return out.joinToString("; ")
}

private fun saveSetCookies(jar: MutableMap<String, MutableMap<String, String>>, url: String, values: List<String>) {
    for (line in values) {
        val segs = line.split(';')
        val first = segs.firstOrNull()?.split('=', limit = 2) ?: continue
        val name = first[0].trim()
        val value = first.getOrNull(1)?.trim() ?: ""
        if (name.isBlank()) continue
        var domain = hostOf(url)
        for (i in 1 until segs.size) {
            val p = segs[i].trim().split('=', limit = 2)
            if (p[0].equals("domain", true) && p.size == 2 && p[1].isNotBlank()) {
                domain = p[1].trim().removePrefix(".").lowercase()
            }
        }
        if (domain.isNotBlank()) jar.getOrPut(domain) { linkedMapOf() }[name] = value
    }
}

private suspend fun followClicka(
    startUrl: String,
    referer: String?,
    jar: MutableMap<String, MutableMap<String, String>>,
    postBody: Map<String, String>? = null
): ClickaPage? {
    var cur = startUrl
    var ref = referer
    var form: Map<String, String>? = postBody
    for (hop in 0..7) {
        val headers = linkedMapOf(
            "User-Agent" to CLICKA_UA,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7"
        )
        ref?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
        val ck = cookieHeader(jar, cur)
        if (ck.isNotBlank()) headers["Cookie"] = ck
        val res = try {
            if (form != null) {
                headers["Origin"] = originOf(cur)
                headers["Content-Type"] = "application/x-www-form-urlencoded"
                val fb = FormBody.Builder()
                form.forEach { (k, v) -> fb.add(k, v) }
                net.post(cur, headers = headers, requestBody = fb.build(), allowRedirects = false, timeout = 20)
            } else {
                net.get(cur, headers = headers, allowRedirects = false, timeout = 20)
            }
        } catch (e: Exception) {
            return null
        }
        saveSetCookies(jar, res.url.ifBlank { cur }, res.headers.values("set-cookie"))
        val finalUrl = res.url.ifBlank { cur }
        if (res.code in 300..399) {
            val loc = res.headers["location"] ?: res.headers["Location"] ?: return ClickaPage(res.code, res.text, finalUrl)
            val next = absUrl(loc, finalUrl)
            if (next.isBlank() || next == cur) return ClickaPage(res.code, res.text, finalUrl)
            ref = cur
            cur = next
            form = null
            continue
        }
        return ClickaPage(res.code, res.text, finalUrl)
    }
    return null
}

// ---------------------------------------------------------------- host extractors

suspend fun extractMixDropStream(playerUrl: String): ClickaStream? {
    val idMatch = Regex("/(?:e|f|emb|embed)/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE).find(playerUrl)
        ?: return null
    val id = idMatch.groupValues[1]
    val linkHost = hostOf(playerUrl)
    val hosts = if (linkHost.isNotBlank() && linkHost !in MD_HOSTS) MD_HOSTS + linkHost else MD_HOSTS
    for (host in hosts) {
        val html = try {
            net.get(
                "https://$host/e/$id",
                headers = mapOf(
                    "User-Agent" to CLICKA_UA,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "it-IT,it;q=0.9,en-US;q=0.8,en;q=0.7",
                    "Referer" to "https://$host/"
                ),
                timeout = 15
            ).text
        } catch (e: Exception) {
            continue
        }
        if (html.contains("WE ARE SORRY", ignoreCase = true)) return null
        val combined = buildString {
            append(html)
            Regex("eval\\(function\\(p,a,c,k,e,d\\)[\\s\\S]*?\\}\\([\\s\\S]*?\\.split\\(['\"]\\|['\"]\\)[\\s\\S]*?\\)\\s*\\)")
                .findAll(html).forEach { m ->
                    unpackEval(m.value)?.let { append('\n').append(it) }
                }
        }
        val streamUrl = findStreamSource(combined)
            ?: Regex("(?:MDCore|vsConfig)\\.wurl\\s*=\\s*[\"']([^\"']+)[\"']").find(combined)?.groupValues?.get(1)
            ?: Regex("wurl\\s*[:=]\\s*[\"']([^\"']+)[\"']").find(combined)?.groupValues?.get(1)
        if (!streamUrl.isNullOrBlank()) {
            val resolved = if (streamUrl.startsWith("//")) "https:$streamUrl" else streamUrl
            return ClickaStream(
                url = resolved,
                player = "MixDrop",
                isHls = resolved.contains(".m3u8", true),
                headers = mapOf("User-Agent" to CLICKA_UA, "Referer" to "https://$host/")
            )
        }
    }
    return null
}

private suspend fun extractXfsHost(
    pageUrl: String,
    playerName: String,
    imhumanValue: String,
    waitMs: Long,
    jar: MutableMap<String, MutableMap<String, String>>
): ClickaStream? {
    val getHeaders = linkedMapOf(
        "User-Agent" to HOST_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.8,it;q=0.7",
        "Referer" to "https://safego.cc/"
    )
    cookieHeader(jar, pageUrl).takeIf { it.isNotBlank() }?.let { getHeaders["Cookie"] = it }
    val landing = try {
        net.get(pageUrl, headers = getHeaders, allowRedirects = false, timeout = 15)
    } catch (e: Exception) {
        return null
    }
    saveSetCookies(jar, pageUrl, landing.headers.values("set-cookie"))
    val html = landing.text
    findStreamSource(html)?.let { src ->
        val origin = originOf(pageUrl)
        return ClickaStream(
            src, playerName, src.contains(".m3u8", true),
            mapOf("User-Agent" to HOST_UA, "Referer" to pageUrl, "Origin" to origin)
        )
    }

    val inputs = parseFormInputs(html)
    if (inputs["op"].isNullOrBlank()) return null
    inputs["imhuman"] = imhumanValue
    inputs["referer"] = pageUrl
    delay(waitMs)

    val origin = originOf(pageUrl)
    val postHeaders = linkedMapOf(
        "User-Agent" to HOST_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.8,it;q=0.7",
        "Content-Type" to "application/x-www-form-urlencoded",
        "Origin" to origin,
        "Referer" to pageUrl
    )
    cookieHeader(jar, pageUrl).takeIf { it.isNotBlank() }?.let { postHeaders["Cookie"] = it }
    val fb = FormBody.Builder()
    inputs.forEach { (k, v) -> fb.add(k, v) }
    val postRes = try {
        net.post(pageUrl, headers = postHeaders, requestBody = fb.build(), allowRedirects = false, timeout = 25)
    } catch (e: Exception) {
        return null
    }
    saveSetCookies(jar, pageUrl, postRes.headers.values("set-cookie"))
    val combined = buildString {
        append(postRes.text)
        Regex("eval\\(function\\(p,a,c,k,e,d\\)[\\s\\S]*?\\}\\([\\s\\S]*?\\.split\\(['\"]\\|['\"]\\)[\\s\\S]*?\\)\\s*\\)")
            .findAll(postRes.text).forEach { m -> unpackEval(m.value)?.let { append('\n').append(it) } }
    }
    var src = findStreamSource(combined)
    if (src == null) {
        val retryHeaders = LinkedHashMap(getHeaders)
        cookieHeader(jar, pageUrl).takeIf { it.isNotBlank() }?.let { retryHeaders["Cookie"] = it }
        val retryHtml = runCatching {
            net.get(pageUrl, headers = retryHeaders, allowRedirects = false, timeout = 15).text
        }.getOrDefault("")
        src = findStreamSource(retryHtml)
    }
    if (src.isNullOrBlank()) return null
    return ClickaStream(
        url = src,
        player = playerName,
        isHls = src.contains(".m3u8", true),
        headers = mapOf("User-Agent" to HOST_UA, "Referer" to pageUrl, "Origin" to origin)
    )
}

/** Resolve a clicka.cc link (tv/mix/delta) through the safego.cc captcha (graphic board or numeric OCR) to a playable stream. */
suspend fun resolveClickaStream(startUrl: String, siteReferer: String): ClickaStream? {
    val kind = Regex("https?://clicka\\.cc/a?(tv|mix|delta)/", RegexOption.IGNORE_CASE)
        .find(startUrl)?.groupValues?.get(1)?.lowercase() ?: return null
    val jar = linkedMapOf<String, MutableMap<String, String>>()
    var current = startUrl
    var referer = siteReferer

    for (hop in 0 until 6) {
        if (kind == "mix" && MD_HOST_REGEX.containsMatchIn(current)) {
            return extractMixDropStream(current)
        }
        if (kind == "tv" && current.contains("turbovid.", true)) {
            return extractXfsHost(current, "Turbovid", "Proceed+to+video", 5000L, jar)
        }
        if (kind == "delta" && current.contains("deltabit.", true)) {
            return extractXfsHost(current, "DeltaBit", "", 2500L, jar)
        }

        val page = followClicka(current, referer, jar) ?: return null
        var text = page.text
        var pageUrl = page.url

        // Redirector pages (clicka.cc/adelta|tva|amix)
        if (hostOf(current) == "clicka.cc" && Regex("^/(adelta|tva|amix)/").containsMatchIn(current.substringAfter("clicka.cc"))) {
            val next = Regex("<meta[^>]+http-equiv=[\"']?refresh[\"']?[^>]+url=[\"']?([^\"'>\\s]+)", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.let { absUrl(it, pageUrl) }
                ?: Regex("<link[^>]+rel=[\"']?canonical[\"']?[^>]+href=[\"']([^\"']+)", RegexOption.IGNORE_CASE)
                    .find(text)?.groupValues?.get(1)
                ?: Regex("<form[^>]+action=[\"']([^\"']+)", RegexOption.IGNORE_CASE)
                    .find(text)?.groupValues?.get(1)?.takeIf { it != "#" }?.let { absUrl(it, pageUrl) }
                ?: findHostUrl(text)
                ?: pageUrl
            if (next == current) return null
            referer = current
            current = next
            continue
        }

        // safego.cc graphic board ("Clicca sul riquadro con triangolo giallo"): click the matching tile.
        // Identical decoys exist and only one is accepted, so retry on the fresh board the server returns.
        var boardTries = 0
        while (hasSafegoBoard(text) && boardTries < 5) {
            boardTries++
            val img = Regex("data:image/(?:png|jpe?g);base64,[A-Za-z0-9+/=]+", RegexOption.IGNORE_CASE).find(text)?.value
                ?: return null
            val prompt = Regex("<p[^>]*>\\s*(Clicca[^<]*)</p>", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
                ?: Regex("riquadro\\s+con\\s+[^<\"]+", RegexOption.IGNORE_CASE).find(text)?.value
                ?: return null
            val (tx, ty) = solveSafegoBoard(img, decodeHtmlEntities(prompt)) ?: return null
            val form = Regex("<form\\b[^>]*id=[\"']captchaForm[\"'][^>]*>", RegexOption.IGNORE_CASE).find(text)?.value
                ?: Regex("<form\\b[^>]*>", RegexOption.IGNORE_CASE).find(text)?.value.orEmpty()
            val action = Regex("action=(?:\"([^\"]*)\"|'([^']*)')", RegexOption.IGNORE_CASE).find(form)
                ?.let { decodeHtmlEntities(it.groupValues[1].ifBlank { it.groupValues[2] }).trim() }
                ?.takeIf { it.isNotBlank() && it != "#" }?.let { absUrl(it, pageUrl) } ?: pageUrl
            val inputs = parseFormInputs(text)
            inputs["tile_x"] = tx.toString()
            inputs["tile_y"] = ty.toString()
            val postRes = followClicka(action, pageUrl, jar, inputs) ?: return null
            text = postRes.text
            pageUrl = postRes.url
            if (findProceedUrl(text) != null) break
        }
        if (hasSafegoBoard(text) && findProceedUrl(text) == null) return null

        // Solve safego.cc numeric PNG captcha if present (1 retry on bad guess)
        var tries = 0
        while (hasSafegoCaptcha(text) && tries < 2) {
            tries++
            val img = Regex("data:image/(?:png|jpe?g);base64,[^\"]+", RegexOption.IGNORE_CASE).find(text)?.value
                ?: return null
            val guess = solveSafegoOcr(img) ?: return null
            val action = Regex("<form\\b[^>]*action=(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", RegexOption.IGNORE_CASE)
                .find(text)?.let { decodeHtmlEntities(it.groupValues[1].ifBlank { it.groupValues[2] }.ifBlank { it.groupValues[3] }).trim() }
                ?.takeIf { it.isNotBlank() && it != "#" }?.let { absUrl(it, pageUrl) } ?: pageUrl
            val inputs = parseFormInputs(text)
            inputs.keys.filter { it.startsWith("capt", true) }.forEach { inputs[it] = guess }
            val postRes = followClicka(action, pageUrl, jar, inputs) ?: return null
            text = postRes.text
            pageUrl = postRes.url
            if (findProceedUrl(text) != null) break
        }
        if (hasSafegoCaptcha(text) && findProceedUrl(text) == null) return null

        findProceedUrl(text)?.takeIf { it != current }?.let {
            referer = pageUrl
            current = it
            continue
        }
        if (kind == "mix") {
            Regex("https?://[^\\s\"'>]*m[i1!]{1,2}x_?d[r]{1,2}[o0]p[^\\s\"'>]*/(?:e|f|emb|embed)/[A-Za-z0-9]+", RegexOption.IGNORE_CASE)
                .find(text)?.value?.let { return extractMixDropStream(it) }
        }
        findStreamSource(text)?.let { src ->
            return ClickaStream(src, "Stream", src.contains(".m3u8", true), mapOf("User-Agent" to CLICKA_UA))
        }
        val next = findContinueUrl(text, pageUrl) ?: return null
        if (next == current) return null
        referer = pageUrl
        current = next
    }
    return null
}

// ---------------------------------------------------------------- HTML / JS helpers

private fun hasSafegoBoard(html: String): Boolean =
    Regex("<input[^>]+\\bname=[\"']?tile_x[\"']?", RegexOption.IGNORE_CASE).containsMatchIn(html) &&
        Regex("data:image/(?:png|jpe?g);base64,", RegexOption.IGNORE_CASE).containsMatchIn(html)

private fun hasSafegoCaptcha(html: String): Boolean =
    Regex("data:image/(?:png|jpe?g);base64,", RegexOption.IGNORE_CASE).containsMatchIn(html) &&
        !html.contains("maxstream.video/uprots", true) &&
        Regex("<input[^>]+\\bname=[\"']?capt(?:cha|ch5|ch6)?[\"']?", RegexOption.IGNORE_CASE).containsMatchIn(html)

private fun parseFormInputs(html: String): LinkedHashMap<String, String> {
    val data = linkedMapOf<String, String>()
    for (m in Regex("<input\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html)) {
        val tag = m.value
        val nameM = Regex("\\bname=(?:\"([^\"]+)\"|'([^']+)'|([^\\s>]+))", RegexOption.IGNORE_CASE).find(tag) ?: continue
        val name = decodeHtmlEntities(nameM.groupValues[1].ifBlank { nameM.groupValues[2] }.ifBlank { nameM.groupValues[3] })
        val valM = Regex("\\bvalue=(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]*))", RegexOption.IGNORE_CASE).find(tag)
        val value = if (valM != null) decodeHtmlEntities(valM.groupValues[1].ifBlank { valM.groupValues[2] }.ifBlank { valM.groupValues[3] }) else ""
        if (name.isNotBlank()) data[name] = value
    }
    return data
}

private fun findHostUrl(text: String): String? =
    Regex("https?://[^\\s\"'>]*(?:deltabit\\.[a-z]+/[A-Za-z0-9]{6,}|turbovid\\.[a-z]+/[A-Za-z0-9]{6,}|m[i1!]{1,2}x_?d[r]{1,2}[o0]p[^\\s\"'>]+)", RegexOption.IGNORE_CASE)
        .find(text)?.value

private fun findProceedUrl(text: String): String? =
    Regex("https?://clicka\\.cc/(?:adelta|tva|amix)/[^\"'<>\\s]+", RegexOption.IGNORE_CASE).find(text)?.value
        ?: findHostUrl(text)
        ?: Regex("<a\\b[^>]*href=[\"']([^\"']+)[\"'][^>]*>[\\s\\S]*?Proceed\\s*to\\s*video", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)

private fun findContinueUrl(text: String, baseUrl: String): String? {
    val anchors = Regex("<a\\b[^>]*\\bhref=(?:\"([^\"]+)\"|'([^']+)'|([^\\s>]+))[^>]*>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
        .findAll(text).toList()
    for (pass in 0..1) {
        for (a in anchors) {
            val href = a.groupValues[1].ifBlank { a.groupValues[2] }.ifBlank { a.groupValues[3] }
            val label = a.groupValues[4].replace(Regex("<[^>]+>"), "").lowercase()
            if (href.isNotBlank() && "continue" in label &&
                (pass == 1 || Regex("maxstream|clicka|uprots|adelta", RegexOption.IGNORE_CASE).containsMatchIn(href))
            ) {
                absUrl(href, baseUrl).takeIf { it.isNotBlank() }?.let { return it }
            }
        }
    }
    return null
}

private fun findStreamSource(text: String): String? {
    val patterns = listOf(
        Regex("sources\\s*:\\s*\\[\\s*[\"']([^\"']+\\.(?:mp4|m3u8)[^\"']*)[\"']", RegexOption.IGNORE_CASE),
        Regex("sources\\s*:\\s*\\[\\s*\\{\\s*(?:file|src|url)\\s*:\\s*[\"']([^\"']+\\.(?:mp4|m3u8)[^\"']*)[\"']", RegexOption.IGNORE_CASE),
        Regex("(?:file|src|url)\\s*[:=]\\s*[\"'](https?://[^\"']+\\.(?:mp4|m3u8)[^\"']*)[\"']", RegexOption.IGNORE_CASE),
        Regex("[\"'](https?://[^\"']+\\.(?:mp4|m3u8)[^\"']*)[\"']", RegexOption.IGNORE_CASE)
    )
    for (re in patterns) {
        val url = re.find(text)?.groupValues?.get(1)?.replace("\\/", "/")?.replace("\\", "")
        if (!url.isNullOrBlank()) return url
    }
    return null
}

private fun unpackEval(packed: String): String? {
    val m = Regex(
        "\\}\\(\\s*'((?:\\\\.|[^'\\\\])*)'\\s*,\\s*(\\d+|\\[\\])\\s*,\\s*(\\d+)\\s*,\\s*'((?:\\\\.|[^'\\\\])*)'\\s*\\.split\\(['\"]\\|['\"]\\)"
    ).find(packed) ?: return null
    val p = m.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
    val a = if (m.groupValues[2] == "[]") 62 else m.groupValues[2].toIntOrNull() ?: 62
    val c = m.groupValues[3].toIntOrNull() ?: return null
    return unpackJs(p, a, c, m.groupValues[4].split('|'))
}

fun ClickaStream.linkType(): ExtractorLinkType =
    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
