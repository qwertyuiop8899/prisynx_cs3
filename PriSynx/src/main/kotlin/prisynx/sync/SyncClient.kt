package prisynx.sync

import android.os.Build
import android.util.Base64
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * SyncClient communicates with the VPS vault.
 * Uses a dedicated OkHttpClient with IPv4-first DNS (+ Cloudflare/Google DoH
 * IPv4 fallback) and generous timeouts so Android TV / Fire TV routers with
 * broken IPv6 or slow Wi-Fi DNS do not stall at 15s.
 */
object SyncClient {
    private val mapper = jacksonObjectMapper()
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val ipv4FirstDns = Dns { hostname ->
        val resolved = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrDefault(emptyList())
        val v4 = resolved.filterIsInstance<Inet4Address>()
        if (v4.isNotEmpty()) {
            v4 + resolved.filterNot { it is Inet4Address }
        } else {
            val doh = dohLookupIpv4(hostname)
            if (doh.isNotEmpty()) doh + resolved else resolved
        }
    }

    private val ipv4OnlyDns = Dns { hostname ->
        val doh = dohLookupIpv4(hostname)
        if (doh.isNotEmpty()) {
            doh
        } else {
            runCatching { Dns.SYSTEM.lookup(hostname) }
                .getOrDefault(emptyList())
                .filterIsInstance<Inet4Address>()
        }
    }

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private val primaryClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(ipv4FirstDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val fallbackClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(ipv4OnlyDns)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private fun dohLookupIpv4(hostname: String): List<InetAddress> {
        val urls = listOf(
            "https://1.1.1.1/dns-query?name=$hostname&type=A",
            "https://dns.google/resolve?name=$hostname&type=A"
        )
        for (url in urls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .build()
                dohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) continue
                    val root = mapper.readTree(resp.body.string())
                    val ips = root.path("Answer").mapNotNull { ans ->
                        if (ans.path("type").asInt(0) != 1) return@mapNotNull null
                        val ip = ans.path("data").asText("").trim()
                        runCatching { InetAddress.getByName(ip) as? Inet4Address }.getOrNull()
                    }
                    if (ips.isNotEmpty()) return ips
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    private fun postJson(url: String, jsonBody: String): Pair<Int, String> {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "PriSync-Android/3")
            .post(jsonBody.toRequestBody(JSON_MEDIA))
            .build()
        return try {
            primaryClient.newCall(req).execute().use { resp ->
                resp.code to resp.body.string()
            }
        } catch (firstErr: IOException) {
            // Retry forcing IPv4-only + DoH in case system DNS/IPv6 hung on TV.
            fallbackClient.newCall(req).execute().use { resp ->
                resp.code to resp.body.string()
            }
        }
    }

    // Obfuscated string: "https://prisync.stremio-italia.eu" (XOR 0x5A)
    private val OBFUSCATED_ENDPOINT = byteArrayOf(
        (0x32).toByte(), (0x2E).toByte(), (0x2E).toByte(), (0x2A).toByte(), (0x29).toByte(),
        (0x60).toByte(), (0x75).toByte(), (0x75).toByte(), (0x2A).toByte(), (0x28).toByte(),
        (0x33).toByte(), (0x29).toByte(), (0x23).toByte(), (0x34).toByte(), (0x39).toByte(),
        (0x74).toByte(), (0x29).toByte(), (0x2E).toByte(), (0x28).toByte(), (0x3F).toByte(),
        (0x37).toByte(), (0x33).toByte(), (0x35).toByte(), (0x77).toByte(), (0x33).toByte(),
        (0x2E).toByte(), (0x3B).toByte(), (0x36).toByte(), (0x33).toByte(), (0x3B).toByte(),
        (0x74).toByte(), (0x3F).toByte(), (0x2F).toByte()
    )

    fun getDefaultServerUrl(): String {
        val out = CharArray(OBFUSCATED_ENDPOINT.size)
        for (i in OBFUSCATED_ENDPOINT.indices) {
            out[i] = (OBFUSCATED_ENDPOINT[i].toInt() xor 0x5A).toChar()
        }
        return String(out)
    }

    data class PushResponse(
        val success: Boolean = false,
        val updatedAt: Long = 0L,
        val message: String? = null,
        val error: String? = null
    )

    data class PullResponse(
        val success: Boolean = false,
        val salt: String? = null,
        val payload: String? = null,
        val deviceName: String? = null,
        val updatedAt: Long = 0L,
        val error: String? = null
    )

    /**
     * Uploads encrypted backup to the server.
     */
    suspend fun pushVault(serverUrl: String, pin: String, plaintextJson: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val base = serverUrl.trimEnd('/')
            val saltBytes = CryptoEngine.generateSalt()
            val ciphertext = CryptoEngine.encrypt(plaintextJson, pin, saltBytes)
            val saltBase64 = Base64.encodeToString(saltBytes, Base64.NO_WRAP)
            val device = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

            val body = mapOf(
                "pin" to pin,
                "salt" to saltBase64,
                "payload" to ciphertext,
                "deviceName" to device
            )

            val jsonBody = mapper.writeValueAsString(body)
            val (code, text) = postJson("$base/api/vault/push", jsonBody)

            if (code in 200..299) {
                val parsed = mapper.readValue<PushResponse>(text)
                if (parsed.success) {
                    true to "Backup cifrato caricato con successo!"
                } else {
                    false to (parsed.error ?: "Errore sconosciuto del server")
                }
            } else {
                false to "Errore server ($code): ${text.take(100)}"
            }
        } catch (e: Exception) {
            false to "Errore di connessione: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    /**
     * Downloads encrypted backup and decrypts it locally with PIN.
     */
    suspend fun pullVault(serverUrl: String, pin: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val base = serverUrl.trimEnd('/')
            val body = mapOf("pin" to pin)
            val jsonBody = mapper.writeValueAsString(body)

            val (code, text) = postJson("$base/api/vault/pull", jsonBody)

            if (code in 200..299) {
                val parsed = mapper.readValue<PullResponse>(text)
                if (!parsed.success || parsed.payload == null || parsed.salt == null) {
                    return@withContext false to (parsed.error ?: "Risposta non valida dal server")
                }

                val saltBytes = Base64.decode(parsed.salt, Base64.NO_WRAP)
                val decryptedJson = try {
                    CryptoEngine.decrypt(parsed.payload, pin, saltBytes)
                } catch (e: Exception) {
                    return@withContext false to "Impossibile decifrare: il PIN potrebbe essere errato!"
                }

                true to decryptedJson
            } else {
                false to "Errore ($code): ${text.take(120)}"
            }
        } catch (e: Exception) {
            false to "Errore di connessione: ${e.javaClass.simpleName}: ${e.message}"
        }
    }
}
