package prisynx.providers

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import prisynx.providers.core.AudioSync
import prisynx.providers.core.ProviderOptions
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.absUrl
import prisynx.providers.core.publishCombinedMaster
import prisynx.providers.core.enc
import prisynx.providers.core.fetchVixMaster
import prisynx.providers.core.json
import prisynx.providers.core.net
import prisynx.providers.core.qualityLabel
import prisynx.providers.core.vixAudio
import prisynx.providers.core.vixDelayedTracks
import prisynx.providers.core.vixEnglishAudio
import prisynx.providers.core.vixMedia
import prisynx.providers.core.vixSubtitles
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DualSync: 4K/1080p video from Cinejoy (native pure-Kotlin lumen-gate-v2
 * P-256 ECDH + HKDF-SHA256 + AES-256-GCM, zero enc-dec.app/WASM dependency)
 * with the Italian VixSrc audio track, delivered as one HLS master. The master
 * is served from loopback HTTP because CloudStream's HLS stack has no data: support.
 * A plain video-only rendition is emitted as a fallback.
 */
class DualSyncProvider : TmdbProvider("DualSync", "https://cinejoy.pk") {

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private data class Encode(
        val server: String,
        val headers: Map<String, String>,
        val renditions: Map<Int, String>
    )

    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (meta.title.isBlank() && meta.originalTitle.isBlank()) return false
        val headers = cinejoyHeaders()
        val servers = getServers(headers)
        if (servers.isEmpty()) return false

        val encodes = mutableListOf<Encode>()
        for (server in servers) {
            if (encodes.any { it.renditions.containsKey(2160) } &&
                encodes.any { it.renditions.containsKey(1080) }
            ) break
            val encode = openServer(server, ref, meta, headers) ?: continue
            if (encode.renditions.isEmpty()) continue
            encodes.add(encode)
        }
        if (encodes.isEmpty()) return false

        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        val (master, info) = coroutineScope {
            val master = async { fetchVixMaster(ref.id, ref.isTv, season, episode) }
            val info = async { AudioSync.lookup(meta.imdbId, ref.isTv, season, episode) }
            master.await() to info.await()
        }
        val tracks = master?.let { vixMedia(it.text, it.url) }.orEmpty()
        val audio = vixAudio(tracks)
        val subs = vixSubtitles(tracks)

        // ToastFlix keys its measurements on the playlist length of the encode's top rendition.
        class Candidate(val encode: Encode, val quality: Int, val url: String, val length: Double, val sync: AudioSync.Verdict)
        val candidates = coroutineScope {
            encodes.map { encode ->
                async {
                    var length = 0.0
                    for (q in listOf(2160, 1080)) {
                        val url = encode.renditions[q] ?: continue
                        length = AudioSync.playlistLength(url, encode.headers)
                        if (length > 0) break
                    }
                    val sync = AudioSync.verdict(info, length, "cinejoy")
                    listOf(2160, 1080).mapNotNull { q ->
                        encode.renditions[q]?.let { Candidate(encode, q, it, length, sync) }
                    }
                }
            }.awaitAll().flatten()
        }

        if (audio != null && master != null) {
            val unmeasured = candidates.filter { !it.sync.measured && it.length >= 30 && info.jobs.status == null }
                .distinctBy { it.encode.server to it.quality }
                .groupBy { it.encode.server }
                .map { (server, list) ->
                    mapOf(
                        "provider" to "cinejoy",
                        "server" to server,
                        "video_duration" to list.maxOf { it.length },
                        "headers" to list.first().encode.headers,
                        "renditions" to list.map { mapOf("resolution" to it.quality, "url" to it.url) }
                    )
                }
            AudioSync.report(info.mediaKey, audio.uri, vixEnglishAudio(tracks)?.uri, master.headers, unmeasured)
        }

        var emitted = 0
        for (quality in listOf(2160, 1080)) {
            val best = candidates.filter { it.quality == quality }.minByOrNull { it.sync.rank } ?: continue
            val video = best.url
            val syncedOnly = ProviderOptions.syncedOnly
            if (audio != null && master != null && (!syncedOnly || best.sync.delayMs != null)) {
                val delay = best.sync.delayMs
                val shifted = if (delay != null && delay != 0) {
                    vixDelayedTracks(audio, subs, master.headers, delay)
                } else {
                    audio to subs
                }
                if (shifted == null && syncedOnly) continue
                val (itaAudio, itaSubs) = shifted ?: (audio to subs)
                emit(
                    callback = callback,
                    url = publishCombinedMaster(video, quality, itaAudio, itaSubs),
                    label = "DualSync ${qualityLabel(quality)} ITA ${best.sync.badge}",
                    quality = quality,
                    type = ExtractorLinkType.M3U8,
                    referer = "https://cinejoy.pk/",
                    headers = best.encode.headers
                )
            }
            if (syncedOnly) {
                emitted++
                continue
            }
            emit(
                callback = callback,
                url = video,
                label = "DualSync ${qualityLabel(quality)} solo video",
                quality = quality,
                type = ExtractorLinkType.M3U8,
                referer = "https://cinejoy.pk/",
                headers = best.encode.headers
            )
            emitted++
        }
        return emitted > 0
    }

    // ------------------------------------------------------------ Cinejoy

    private fun pct(value: String): String = enc(value).replace("+", "%20")

    private fun cinejoyHeaders(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Accept" to "*/*",
        "Origin" to "https://cinejoy.pk",
        "Referer" to "https://cinejoy.pk/"
    )

    private suspend fun getServers(headers: Map<String, String>): List<String> {
        val root = try {
            json.readTree(
                net.get("https://api.wing.st/servers", headers = headers, timeout = 15).text
            )
        } catch (e: Exception) {
            return emptyList()
        }
        return root.path("servers").mapNotNull { node ->
            if (node.path("status").asText("") != "ok") return@mapNotNull null
            val name = node.path("name").asText("")
            if (name.isBlank()) return@mapNotNull null
            val is4k = node.path("4k").asBoolean(false) == true ||
                Regex("4k", RegexOption.IGNORE_CASE).containsMatchIn(
                    "$name ${node.path("description").asText("")}"
                )
            name to is4k
        }.sortedByDescending { it.second }.map { it.first }
    }

    private suspend fun openServer(
        server: String,
        ref: MediaRef,
        meta: MediaMeta,
        headers: Map<String, String>
    ): Encode? {
        val opened = fetchServerNative(server, ref, headers)
            ?: fetchServerEncDec(server, ref, meta, headers)
            ?: return null
        if (opened.path("status").asInt(0) !in 200..299) return null

        val renditions = linkedMapOf<Int, String>()
        opened.path("data").path("stream").forEach { stream ->
            val playlist = stream.path("playlist").asText("")
            if (playlist.isBlank()) return@forEach
            resolvePlaylist(playlist, headers)?.forEach { (quality, url) ->
                if (!renditions.containsKey(quality)) renditions[quality] = url
            }
        }
        if (renditions.isEmpty()) return null
        return Encode(server, headers, renditions)
    }

    private suspend fun fetchServerNative(
        server: String,
        ref: MediaRef,
        headers: Map<String, String>
    ): JsonNode? {
        val route = if (ref.isTv) "series" else "movie"
        val payload = linkedMapOf("tmdb" to ref.id.toString())
        if (ref.isTv) {
            payload["season"] = (ref.season ?: 1).toString()
            payload["episode"] = (ref.episode ?: 1).toString()
        }
        val requestJson = json.writeValueAsString(mapOf("path" to "/$server/$route", "payload" to payload))
            .toByteArray(Charsets.UTF_8)
        val sealed = try {
            sealLumenGate(requestJson)
        } catch (e: Exception) {
            return null
        }
        val answer = try {
            net.post(
                "https://api.wing.st/g",
                headers = headers + mapOf("Content-Type" to "text/plain;charset=UTF-8"),
                data = null,
                requestBody = sealed.body.toRequestBody("text/plain;charset=UTF-8".toMediaTypeOrNull()),
                timeout = 20
            ).body.bytes()
        } catch (e: Exception) {
            return null
        }
        if (answer.size < 12 + 16) return null
        return try {
            val clear = openLumenGate(answer, sealed.s2cKey, sealed.ephemPub)
            json.readTree(clear)
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun fetchServerEncDec(
        server: String,
        ref: MediaRef,
        meta: MediaMeta,
        headers: Map<String, String>
    ): JsonNode? {
        val params = linkedMapOf(
            "title" to (meta.originalTitle.ifBlank { meta.title }),
            "type" to if (ref.isTv) "series" else "movie",
            "year" to (meta.year?.toString() ?: ""),
            "imdb" to (meta.imdbId ?: ""),
            "tmdb" to ref.id.toString(),
            "server" to server
        )
        if (ref.isTv) {
            params["season"] = (ref.season ?: 1).toString()
            params["episode"] = (ref.episode ?: 1).toString()
        }
        val target = "https://api.wing.st/?" + params.entries.joinToString("&") {
            "${it.key}=${pct(it.value)}"
        }
        val sealed = encCinejoy(target) ?: return null
        val body = base64ToBytes(sealed.path("data").asText(""))
        if (body.isEmpty()) return null
        val answer = try {
            net.post(
                "https://api.wing.st/g",
                headers = headers + mapOf("Content-Type" to "text/plain;charset=UTF-8"),
                data = null,
                requestBody = body.toRequestBody("text/plain;charset=UTF-8".toMediaTypeOrNull()),
                timeout = 20
            ).body.bytes()
        } catch (e: Exception) {
            return null
        }
        if (answer.isEmpty()) return null
        return decCinejoy(base64Url(answer), sealed.path("state"))
    }

    private suspend fun encCinejoy(url: String): JsonNode? {
        val text = try {
            net.get(
                "https://enc-dec.app/api/enc-cinejoy?url=${enc(url)}",
                headers = mapOf("Accept" to "application/json"),
                timeout = 12
            ).text
        } catch (e: Exception) {
            return null
        }
        val root = runCatching { json.readTree(text) }.getOrNull() ?: return null
        if (root.path("status").asInt(0) != 200) return null
        return root.path("result").takeIf { it.has("data") && it.has("state") }
    }

    private suspend fun decCinejoy(text: String, state: JsonNode): JsonNode? {
        val body = json.writeValueAsString(mapOf("text" to text, "state" to state))
        val response = try {
            net.post(
                "https://enc-dec.app/api/dec-cinejoy",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json"
                ),
                data = null,
                requestBody = body.toRequestBody("application/json".toMediaTypeOrNull()),
                timeout = 12
            ).text
        } catch (e: Exception) {
            return null
        }
        val root = runCatching { json.readTree(response) }.getOrNull() ?: return null
        if (root.path("status").asInt(0) != 200) return null
        return root.path("result")
    }

    private fun base64ToBytes(value: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val clean = value.replace('-', '+').replace('_', '/').filter { it in alphabet }
        val out = ByteArray(clean.length * 3 / 4 + 3)
        var buf = 0
        var bits = 0
        var n = 0
        for (ch in clean) {
            buf = ((buf shl 6) or alphabet.indexOf(ch)) and 0xffffff
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[n++] = ((buf ushr bits) and 255).toByte()
            }
        }
        return out.copyOf(n)
    }

    private fun base64Url(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = StringBuilder()
        var i = 0
        while (i + 2 < bytes.size) {
            val n = ((bytes[i].toInt() and 255) shl 16) or
                ((bytes[i + 1].toInt() and 255) shl 8) or
                (bytes[i + 2].toInt() and 255)
            out.append(alphabet[(n ushr 18) and 63])
            out.append(alphabet[(n ushr 12) and 63])
            out.append(alphabet[(n ushr 6) and 63])
            out.append(alphabet[n and 63])
            i += 3
        }
        if (bytes.size - i == 1) {
            val n = (bytes[i].toInt() and 255) shl 16
            out.append(alphabet[(n ushr 18) and 63])
            out.append(alphabet[(n ushr 12) and 63])
            out.append("==")
        } else if (bytes.size - i == 2) {
            val n = ((bytes[i].toInt() and 255) shl 16) or
                ((bytes[i + 1].toInt() and 255) shl 8)
            out.append(alphabet[(n ushr 18) and 63])
            out.append(alphabet[(n ushr 12) and 63])
            out.append(alphabet[(n ushr 6) and 63])
            out.append("=")
        }
        return out.toString().replace('+', '-').replace('/', '_').trimEnd('=')
    }

    // ------------------------------------------------------------ lumen-gate-v2

    private class SealedRequest(
        val body: ByteArray,
        val s2cKey: ByteArray,
        val ephemPub: ByteArray
    )

    private fun sealLumenGate(plaintext: ByteArray): SealedRequest {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = kpg.generateKeyPair()
        val ephemPubKey = keyPair.public as ECPublicKey
        val ephemPub = encodeUncompressedP256(ephemPubKey)

        val serverPoint = ECPoint(
            BigInteger(1, SERVER_PUB_BYTES, 1, 32),
            BigInteger(1, SERVER_PUB_BYTES, 33, 32)
        )
        val serverPubKey = KeyFactory.getInstance("EC")
            .generatePublic(ECPublicKeySpec(serverPoint, ephemPubKey.params))

        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(keyPair.private)
        ka.doPhase(serverPubKey, true)
        val shared = ka.generateSecret()

        val c2sKey = hkdfSha256(shared, ephemPub, C2S_INFO, 32)
        val s2cKey = hkdfSha256(shared, ephemPub, S2C_INFO, 32)

        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(c2sKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(lumenAad(dir = 1, keyId = KEY_ID, ephemPub = ephemPub))
        val ct = cipher.doFinal(plaintext)

        val body = ByteArray(2 + ephemPub.size + iv.size + ct.size)
        body[0] = PROTO_VERSION
        body[1] = KEY_ID
        System.arraycopy(ephemPub, 0, body, 2, ephemPub.size)
        System.arraycopy(iv, 0, body, 2 + ephemPub.size, iv.size)
        System.arraycopy(ct, 0, body, 2 + ephemPub.size + iv.size, ct.size)
        return SealedRequest(body, s2cKey, ephemPub)
    }

    private fun openLumenGate(encrypted: ByteArray, s2cKey: ByteArray, ephemPub: ByteArray): ByteArray {
        val iv = encrypted.copyOfRange(0, 12)
        val ct = encrypted.copyOfRange(12, encrypted.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(s2cKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(lumenAad(dir = 2, keyId = KEY_ID, ephemPub = ephemPub))
        return cipher.doFinal(ct)
    }

    private fun lumenAad(dir: Byte, keyId: Byte, ephemPub: ByteArray): ByteArray {
        val out = ByteArray(PROTO_LABEL.size + 3 + ephemPub.size)
        System.arraycopy(PROTO_LABEL, 0, out, 0, PROTO_LABEL.size)
        out[PROTO_LABEL.size] = 0
        out[PROTO_LABEL.size + 1] = dir
        out[PROTO_LABEL.size + 2] = keyId
        System.arraycopy(ephemPub, 0, out, PROTO_LABEL.size + 3, ephemPub.size)
        return out
    }

    private fun encodeUncompressedP256(key: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        val x = toFixed32(key.w.affineX)
        val y = toFixed32(key.w.affineY)
        System.arraycopy(x, 0, out, 1, 32)
        System.arraycopy(y, 0, out, 33, 32)
        return out
    }

    private fun toFixed32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        if (raw.size == 32) return raw
        val out = ByteArray(32)
        if (raw.size > 32) {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        }
        return out
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copy = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copy)
            offset += copy
            counter++
        }
        return out
    }

    private suspend fun resolvePlaylist(
        url: String,
        headers: Map<String, String>
    ): Map<Int, String>? {
        val text = try {
            net.get(url, headers = headers, timeout = 20).text
        } catch (e: Exception) {
            return null
        }
        if (!text.contains("#EXT-X-STREAM-INF")) return null
        val found = linkedMapOf<Int, Pair<Int, String>>()
        val lines = text.split('\n')
        for (i in 0 until lines.size - 1) {
            val line = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue
            val width = Regex("RESOLUTION=(\\d+)x\\d+").find(line)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val bandwidth = Regex("BANDWIDTH=(\\d+)").find(line)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val quality = when {
                width >= 3200 -> 2160
                width >= 1800 -> 1080
                else -> continue
            }
            val uri = lines[i + 1].trim()
            if (uri.isBlank() || uri.startsWith("#")) continue
            val previous = found[quality]
            if (previous == null || bandwidth > previous.first) {
                found[quality] = bandwidth to absUrl(uri, url)
            }
        }
        if (found.isEmpty()) return null
        return found.mapValues { it.value.second }
    }

    // ------------------------------------------------------------ constants

    private companion object {
        const val PROTO_VERSION: Byte = 2
        const val KEY_ID: Byte = 2
        val PROTO_LABEL = "lumen-gate-v2".toByteArray(Charsets.UTF_8)
        val C2S_INFO = "lumen-gate-v2|c2s".toByteArray(Charsets.UTF_8)
        val S2C_INFO = "lumen-gate-v2|s2c".toByteArray(Charsets.UTF_8)
        val SERVER_PUB_BYTES = (
            "045c88a0ae33c683a4872590b04b22f4774a4fe1c6ecf74785c74a919a71207c" +
                "a94f9e6b5a7854c3aa3b44ee46bc444fea694b9f23bcd80f864ecbef48c1ef6e14"
            ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
