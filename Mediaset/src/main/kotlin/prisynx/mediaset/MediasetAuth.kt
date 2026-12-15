package prisynx.mediaset

import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import prisynx.providers.core.UA_PC
import prisynx.providers.core.enc
import prisynx.providers.core.json
import prisynx.providers.core.net
import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode

/**
 * Mediaset "TV login" / device-code flow.
 *
 * 1. create() asks the service for a LOGIN action (PIN + QR code).
 * 2. The user logs in on https://account.mediasetinfinity.mediaset.it/tv?pin=...
 *    (or scans the QR) with their normal browser, Google included.
 * 3. The web page completes the action with a Gigya JWT (gt).
 * 4. The TV side exchanges gt for a {sid, beToken} session.
 *
 * Nothing secret is handled here apart from that short-lived Gigya JWT.
 */
object MediasetAuth {
    private const val BASE = "https://services-ott-prod-fe.mediaset.net/ita/idm/v3.0"
    private const val ACTION_URL = "https://account.mediasetinfinity.mediaset.it/tv?pin={action_pin}"
    private const val APP_NAME = "web"
    private const val GIGYA_API_KEY =
        "3_AEqz9yB3cfIGhPz-eTIo1QaMkmJL6d2kp-RypQnJvtv4TRaZqnGKZbViAYVjFmVM"

    data class QrAction(
        val pin: String,
        val qrBase64: String,
        val ttlEpochSeconds: Long
    )

    data class Session(
        val beToken: String,
        val sid: String
    )

    private val headers = mapOf(
        "User-Agent" to UA_PC,
        "Accept" to "application/json",
        "Content-Type" to "application/json",
        "Origin" to "https://account.mediasetinfinity.mediaset.it",
        "Referer" to "https://account.mediasetinfinity.mediaset.it/tv"
    )

    fun activationUrl(pin: String): String =
        "https://account.mediasetinfinity.mediaset.it/tv?pin=${enc(pin)}"

    private suspend fun post(path: String, body: Any): String? = try {
        val payload = json.writeValueAsString(body)
        net.post(
            "$BASE$path",
            headers = headers,
            data = null,
            requestBody = payload.toRequestBody("application/json".toMediaTypeOrNull()),
            timeout = 30
        ).text
    } catch (e: Exception) {
        println("Mediaset auth: POST $path fallita: ${e.message}")
        null
    }

    private suspend fun get(path: String): String? = try {
        net.get("$BASE$path", headers = headers, timeout = 30).text
    } catch (e: Exception) {
        println("Mediaset auth: GET $path fallita: ${e.message}")
        null
    }

    suspend fun createAction(): QrAction? {
        val body = mapOf(
            "action_name" to "LOGIN",
            "action_url" to ACTION_URL,
            "action_data" to mapOf(
                "client_id" to MediasetSettings.clientId,
                "appName" to APP_NAME
            ),
            "action_info" to mapOf("msg" to "Accedi sulla TV")
        )
        val text = post("/action/create", body) ?: return null
        val response = runCatching { json.readTree(text).path("response") }.getOrNull()
            ?: return null
        val pin = response.path("action_pin").asText("").trim()
        if (pin.isBlank()) {
            println("Mediaset auth: create senza action_pin: ${text.take(300)}")
            return null
        }
        return QrAction(
            pin = pin,
            qrBase64 = response.path("action_qrcode").asText("").trim(),
            ttlEpochSeconds = response.path("action_ttl").asLong(0)
        )
    }

    data class Progress(val session: Session?, val gt: String?)

    private fun findFirst(node: JsonNode, keys: Set<String>): String? {
        if (node.isObject) {
            val fields = node.fields()
            while (fields.hasNext()) {
                val entry = fields.next()
                if (entry.key in keys && entry.value.isTextual) {
                    val value = entry.value.asText("").trim()
                    if (value.isNotBlank()) return value
                }
                findFirst(entry.value, keys)?.let { return it }
            }
        } else if (node.isArray) {
            for (child in node) findFirst(child, keys)?.let { return it }
        }
        return null
    }

    /** Reads the completed action: either a direct session or the Gigya JWT. */
    suspend fun progress(pin: String): Progress? {
        val text = get("/action/progress?action_pin=${enc(pin)}") ?: return null
        val root = runCatching { json.readTree(text) }.getOrNull() ?: return null
        val response = root.path("response")
        val beToken = findFirst(response, setOf("beToken"))
        if (beToken != null) {
            println("Mediaset auth: progress con beToken diretto")
            return Progress(Session(beToken, findFirst(response, setOf("sid")).orEmpty()), null)
        }
        val gt = findFirst(response, setOf("gt", "id_token", "idToken", "gigyaJWT"))
        if (gt != null) {
            println("Mediaset auth: progress completato con gt")
            return Progress(null, gt)
        }
        val data = response.path("action_data")
        if (data.isTextual) {
            val nested = runCatching { json.readTree(data.asText("")) }.getOrNull()
            if (nested != null) {
                val nestedToken = findFirst(nested, setOf("beToken"))
                if (nestedToken != null) {
                    return Progress(
                        Session(nestedToken, findFirst(nested, setOf("sid")).orEmpty()),
                        null
                    )
                }
                val nestedGt = findFirst(nested, setOf("gt", "id_token", "idToken"))
                if (nestedGt != null) {
                    println("Mediaset auth: progress completato con gt")
                    return Progress(null, nestedGt)
                }
            }
        }
        return null
    }

    suspend fun exchange(gt: String): Session? {
        val body = mapOf(
            "gt" to gt,
            "client_id" to MediasetSettings.clientId,
            "appName" to APP_NAME
        )
        val text = post("/account/login", body) ?: return null
        val response = runCatching { json.readTree(text).path("response") }.getOrNull()
            ?: return null
        val beToken = response.path("beToken").asText("").trim()
        val sid = response.path("sid").asText("").trim()
        if (beToken.isBlank()) {
            println("Mediaset auth: login senza beToken: ${text.take(300)}")
            return null
        }
        return Session(beToken, sid)
    }

    /** Best-effort silent refresh. The web kit calls gigya/renew with the current
     * sid and beToken; if Mediaset rejects it we simply fall back to anonymous. */
    suspend fun renew(sid: String, beToken: String): Session? {
        if (sid.isBlank() || beToken.isBlank()) return null
        val payload = json.writeValueAsString(mapOf("client_id" to MediasetSettings.clientId))
        val text = try {
            net.post(
                "$BASE/gigya/renew?sid=${enc(sid)}&apiKey=${enc(GIGYA_API_KEY)}",
                headers = headers + mapOf("Authorization" to "Bearer $beToken"),
                data = null,
                requestBody = payload.toRequestBody("application/json".toMediaTypeOrNull()),
                timeout = 25
            ).text
        } catch (e: Exception) {
            return null
        }
        val response = runCatching { json.readTree(text).path("response") }.getOrNull()
            ?: return null
        val fresh = response.path("beToken").asText("").trim()
        val newSid = response.path("sid").asText(sid).trim()
        if (fresh.isBlank()) return null
        return Session(fresh, newSid)
    }

    /** Poll helper used by the settings dialog. */
    private fun expiryEpochSeconds(token: String): Long? = runCatching {
        val payload = token.split('.').getOrNull(1) ?: return null
        val decoded = Base64.decode(
            payload,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )
        json.readTree(String(decoded, Charsets.UTF_8)).path("exp").asLong(0)
    }.getOrNull()?.takeIf { it > 0 }

    /** Returns the account token, renewing it when it is close to expiry. */
    suspend fun refreshIfNeeded(): String {
        val current = MediasetSettings.token
        if (current.isBlank()) return ""
        val exp = expiryEpochSeconds(current) ?: return current
        val now = System.currentTimeMillis() / 1000
        if (exp - now > 3_600) return current
        val session = renew(MediasetSettings.sid, current) ?: return current
        MediasetSettings.token = session.beToken
        MediasetSettings.sid = session.sid
        return session.beToken
    }

    sealed class WaitResult {
        data class Success(val session: Session) : WaitResult()
        object Timeout : WaitResult()
        object ExchangeFailed : WaitResult()
    }

    suspend fun waitForSession(
        pin: String,
        ttlEpochSeconds: Long,
        shouldStop: () -> Boolean = { false },
        onTick: (Int) -> Unit = {}
    ): WaitResult {
        val deadline = if (ttlEpochSeconds > 0) ttlEpochSeconds * 1000 else
            System.currentTimeMillis() + 5 * 60_000L
        var ticks = 0
        while (System.currentTimeMillis() < deadline && !shouldStop()) {
            delay(3_000L)
            if (shouldStop()) return WaitResult.Timeout
            ticks++
            onTick(ticks)
            val update = progress(pin) ?: continue
            update.session?.let { return WaitResult.Success(it) }
            val gt = update.gt ?: continue
            val session = exchange(gt)
            if (session != null) return WaitResult.Success(session)
            println("Mediaset auth: scambio gt -> beToken fallito")
            return WaitResult.ExchangeFailed
        }
        return WaitResult.Timeout
    }
}
