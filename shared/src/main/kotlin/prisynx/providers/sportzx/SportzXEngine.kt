package prisynx.providers.sportzx

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * Native cryptographic engine and API client for SportzX (es.bandspx.com).
 *
 * Implements the 1:1 ChaCha-style AEAD cipher with sponge hashing for decrypting
 * live sports events and channels, and includes HLS segment de-obfuscation (PNG stripping).
 */
object SportzXEngine {
    private const val BASE = "https://es.bandspx.com"
    private const val UA = "Dalvik/2.1.0 (Linux; Android 13)"
    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

    private val json: ObjectMapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private val SECRET_A = byteArrayOf(
        0x16, 0x76, 0xec.toByte(), 0x7d, 0xb4.toByte(), 0x77, 0x1b, 0x0d,
        0x82.toByte(), 0x6d, 0x70, 0x36, 0x9b.toByte(), 0x57, 0x96.toByte(), 0x84.toByte(),
        0xb1.toByte(), 0x82.toByte(), 0xd2.toByte(), 0xc0.toByte(), 0x13, 0x3b, 0xe0.toByte(), 0x41,
        0xbd.toByte(), 0xd5.toByte(), 0x5f, 0x5d, 0x6d, 0x79, 0xa9.toByte(), 0x8b.toByte()
    )

    private val SECRET_B = byteArrayOf(
        -79, 101, 125, -29, 9, -42, -25, -112, 96, 122, 92, 78, -25, -47, -81, 72,
        83, -11, 113, -123, 125, -55, 101, -26, 92, -75, 103, 67, -110, 58, 69, 121
    )

    private val QR = arrayOf(
        intArrayOf(0, 4, 8, 12), intArrayOf(1, 5, 9, 13),
        intArrayOf(2, 6, 10, 14), intArrayOf(3, 7, 11, 15),
        intArrayOf(0, 5, 10, 15), intArrayOf(1, 6, 11, 12),
        intArrayOf(2, 7, 8, 13), intArrayOf(3, 4, 9, 14)
    )

    private fun rotl(x: Int, n: Int): Int = (x shl n) or (x ushr (32 - n))

    private fun permute(s: IntArray) {
        for (r in 0 until 10) {
            for (q in QR) {
                val a = q[0]; val b = q[1]; val c = q[2]; val d = q[3]
                s[a] = s[a] + s[b]
                s[d] = rotl(s[a] xor s[d], 13)
                s[c] = s[c] + s[d]
                s[b] = rotl(s[b] xor s[c], 17)
                s[a] = s[a] + s[b]
                s[d] = rotl(s[a] xor s[d], 9)
                s[c] = s[c] + s[d]
                s[b] = rotl(s[c] xor s[b], 25)
            }
        }
    }

    private fun wordsLE(buf: ByteArray, offset: Int = 0, length: Int = buf.size - offset): IntArray {
        val n = length shr 2
        val words = IntArray(n)
        val bb = ByteBuffer.wrap(buf, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) words[i] = bb.int
        return words
    }

    private fun bytesLE(words: IntArray, wordOffset: Int = 0, wordCount: Int = words.size - wordOffset): ByteArray {
        val bb = ByteBuffer.allocate(wordCount * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in wordOffset until (wordOffset + wordCount)) {
            bb.putInt(words[i])
        }
        return bb.array()
    }

    private fun spongeHash(data: ByteArray): ByteArray {
        val st = IntArray(16) { i -> -1640531527 * (i + 1) }
        val padLen = ((data.size / 32) + 1) * 32
        val buf = ByteArray(padLen)
        System.arraycopy(data, 0, buf, 0, data.size)
        buf[data.size] = 0x80.toByte()

        for (off in 0 until padLen step 32) {
            val blk = wordsLE(buf, off, 32)
            for (i in 0 until 8) {
                st[i] = st[i] xor blk[i]
            }
            permute(st)
        }
        return bytesLE(st, 0, 8)
    }

    /**
     * Decrypts an AEAD payload from es.bandspx.com.
     * Layout: [0x03 version][16B salt][12B nonce][ciphertext][16B MAC]
     */
    fun decryptPayload(dataB64: String): String {
        val normalized = dataB64.replace('-', '+').replace('_', '/')
        val pad = (4 - (normalized.length % 4)) % 4
        val p = Base64.getDecoder().decode(normalized + "=".repeat(pad))
        if (p.size < 46) throw IllegalArgumentException("Payload too short (${p.size} bytes)")

        val salt = p.copyOfRange(1, 17)
        val kdfData = "SXR3/kdf".toByteArray(Charsets.UTF_8) + SECRET_A + SECRET_B + salt
        val master = spongeHash(kdfData)

        val j = wordsLE(spongeHash(master + byteArrayOf(1)))
        val g2 = spongeHash(master + byteArrayOf(2))

        val macCheckData = g2 + p.copyOfRange(0, p.size - 16) + g2
        val mac = spongeHash(macCheckData).copyOfRange(0, 16)
        val expectedMac = p.copyOfRange(p.size - 16, p.size)
        if (!mac.contentEquals(expectedMac)) {
            throw SecurityException("MAC mismatch on SportzX payload")
        }

        val j2 = wordsLE(p, 17, 12)
        val body = p.copyOfRange(29, p.size - 16)

        for (i in body.indices step 64) {
            val st = intArrayOf(
                1398297139, -1640531527, 2101127200, -1028477379,
                j[0], j[1], j[2], j[3], j[4], j[5], j[6], j[7],
                i / 64, j2[0], j2[1], j2[2]
            )
            val ks = st.clone()
            permute(ks)
            for (k in 0 until 16) {
                ks[k] = ks[k] + st[k]
            }
            val kb = bytesLE(ks)
            val n = minOf(64, body.size - i)
            for (k in 0 until n) {
                body[i + k] = (body[i + k].toInt() xor kb[k].toInt()).toByte()
            }
        }
        return String(body, Charsets.UTF_8)
    }

    // --- API Calls ---

    suspend fun fetchEvents(): List<SportzEvent> {
        val resp = app.get(
            "$BASE/events.json",
            headers = mapOf(
                "User-Agent" to UA,
                "Accept" to "application/json,*/*"
            )
        ).text

        val envelope: Map<String, Any> = json.readValue(resp)
        val dataStr = envelope["data"] as? String ?: return emptyList()
        val decryptedJson = decryptPayload(dataStr)

        val rawList: List<RawEvent> = json.readValue(decryptedJson)
        val now = System.currentTimeMillis()

        return rawList.map { raw ->
            val start = parseDate(raw.eventInfo?.startTime)
            val end = parseDate(raw.eventInfo?.endTime)
            val isLive = (start != null && start <= now && (end == null || end >= now)) ||
                    (end != null && end >= now && start != null && start <= now)

            SportzEvent(
                id = raw.id.toString(),
                title = raw.title ?: raw.eventInfo?.eventName ?: "Event ${raw.id}",
                category = raw.cat ?: "Sport",
                eventName = raw.eventInfo?.eventName ?: "",
                image = raw.image?.takeIf { it.startsWith("http") }
                    ?: raw.eventInfo?.teamAFlag?.takeIf { it.startsWith("http") },
                startTime = start ?: now,
                isLive = isLive
            )
        }.sortedWith(compareByDescending<SportzEvent> { it.isLive }.thenBy { it.startTime })
    }

    suspend fun fetchChannels(eventId: String): List<SportzChannel> {
        val resp = app.get(
            "$BASE/channels/$eventId.json",
            headers = mapOf(
                "User-Agent" to UA,
                "Accept" to "application/json,*/*"
            )
        ).text

        val envelope: Map<String, Any> = json.readValue(resp)
        val dataStr = envelope["data"] as? String ?: return emptyList()
        val decryptedJson = decryptPayload(dataStr)

        return json.readValue(decryptedJson)
    }

    private fun parseDate(dateStr: String?): Long? {
        if (dateStr.isNullOrBlank()) return null
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
            sdf.parse(dateStr)?.time
        } catch (e: Exception) {
            null
        }
    }

    // --- Link & Stream Parsing ---

    data class ParsedLink(
        val url: String,
        val headers: Map<String, String>
    )

    fun parseLink(rawLink: String): ParsedLink {
        val parts = rawLink.split("|")
        val url = parts[0].trim()
        val headers = mutableMapOf<String, String>()

        if (parts.size > 1) {
            val seg = parts[1]
            seg.split("&").forEach { kv ->
                val eq = kv.indexOf("=")
                if (eq > 0) {
                    val k = kv.substring(0, eq).trim()
                    val v = kv.substring(eq + 1).trim()
                    headers[k] = v
                }
            }
        }
        return ParsedLink(url, headers)
    }

    // --- File 1: TS Segment De-obfuscation (Fake PNG Stripping) ---

    private fun findTsOffset(bytes: ByteArray): Int {
        val limit = minOf(bytes.size - 188, 65536)
        for (i in 0 until limit) {
            if (bytes[i] == 0x47.toByte() && bytes[i + 188] == 0x47.toByte()) {
                return i
            }
        }
        return -1
    }

    private fun indexOfBytes(source: ByteArray, target: ByteArray): Int {
        if (target.isEmpty() || source.size < target.size) return -1
        outer@ for (i in 0..source.size - target.size) {
            for (j in target.indices) {
                if (source[i + j] != target[j]) continue@outer
            }
            return i
        }
        return -1
    }

    /**
     * Strips fake PNG headers prepended to TS video segments by anti-scraping hosts.
     * Looks for \x89PNG...IEND and returns the real MPEG-TS stream starting at 0x47.
     */
    fun stripSegmentPayload(bytes: ByteArray): ByteArray {
        if (bytes.size < 4 || bytes[0] == 0x47.toByte()) return bytes

        // Check for PNG magic: 0x89 0x50 0x4E 0x47
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
            val iend = indexOfBytes(bytes, "IEND".toByteArray(Charsets.US_ASCII))
            if (iend >= 0 && iend + 8 < bytes.size) {
                return bytes.copyOfRange(iend + 8, bytes.size)
            }
        }

        val tsAt = findTsOffset(bytes)
        if (tsAt >= 0) return bytes.copyOfRange(tsAt, bytes.size)
        return bytes
    }

    // --- Models ---

    data class RawEvent(
        @param:JsonProperty("id") val id: Any,
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("cat") val cat: String? = null,
        @param:JsonProperty("image") val image: String? = null,
        @param:JsonProperty("eventInfo") val eventInfo: RawEventInfo? = null
    )

    data class RawEventInfo(
        @param:JsonProperty("eventName") val eventName: String? = null,
        @param:JsonProperty("startTime") val startTime: String? = null,
        @param:JsonProperty("endTime") val endTime: String? = null,
        @param:JsonProperty("teamAFlag") val teamAFlag: String? = null,
        @param:JsonProperty("teamBFlag") val teamBFlag: String? = null
    )

    data class SportzEvent(
        val id: String,
        val title: String,
        val category: String,
        val eventName: String,
        val image: String?,
        val startTime: Long,
        val isLive: Boolean
    )

    data class SportzChannel(
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("link") val link: String? = null,
        @param:JsonProperty("api") val api: String? = null
    )
}
