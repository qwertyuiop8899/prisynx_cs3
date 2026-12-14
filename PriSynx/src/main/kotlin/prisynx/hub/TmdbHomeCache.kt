package prisynx.hub

import android.content.Context
import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import prisynx.providers.core.TmdbRow
import prisynx.providers.core.json
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Stale-while-revalidate disk + memory cache for TMDB Home page-1 JSON responses.
 * Returns cached rows immediately (< 20ms) and refreshes stale rows in background.
 */
object TmdbHomeCache {
    private const val TTL_MS = 15 * 60 * 1000L
    private const val STALE_TTL_MS = 7 * 24 * 60 * 60 * 1000L
    private val mem = ConcurrentHashMap<String, Pair<JsonNode, Long>>()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    @Volatile
    private var cacheDir: File? = null

    fun init(context: Context) {
        if (cacheDir == null) {
            cacheDir = File(context.applicationContext.cacheDir, "tmdb_home").apply { mkdirs() }
        }
    }

    private fun keyFor(spec: TmdbRow): String = "${spec.path}|${spec.extra}"

    private fun cacheFile(key: String): File? {
        val dir = cacheDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.json")
    }

    private fun readDisk(key: String): Pair<JsonNode, Long>? {
        val file = cacheFile(key) ?: return null
        if (!file.isFile) return null
        return runCatching {
            val wrapper = json.readTree(file)
            val ts = wrapper.path("ts").asLong(0L)
            val payload = wrapper.path("payload")
            if (ts <= 0L || payload.isMissingNode || payload.isNull) null else payload to ts
        }.getOrNull()
    }

    private fun writeDisk(key: String, payload: JsonNode) {
        val file = cacheFile(key) ?: return
        runCatching {
            val wrapper = json.createObjectNode().apply {
                put("ts", System.currentTimeMillis())
                set<JsonNode>("payload", payload)
            }
            file.parentFile?.mkdirs()
            file.writeText(json.writeValueAsString(wrapper))
        }
    }

    private fun refreshInBackground(key: String, fetch: suspend () -> JsonNode?) {
        if (!refreshing.add(key)) return
        bgScope.launch {
            try {
                val fresh = withTimeoutOrNull(6_000L) { fetch() }
                if (fresh != null && fresh.path("results").isArray && fresh.path("results").size() > 0) {
                    mem[key] = fresh to System.currentTimeMillis()
                    writeDisk(key, fresh)
                }
            } finally {
                refreshing.remove(key)
            }
        }
    }

    suspend fun getRowJson(spec: TmdbRow, fetch: suspend () -> JsonNode?): JsonNode? {
        val key = keyFor(spec)
        val now = System.currentTimeMillis()
        mem[key]?.let { (node, ts) ->
            if (now - ts < TTL_MS) return node
            refreshInBackground(key, fetch)
            return node
        }
        readDisk(key)?.let { (node, ts) ->
            if (now - ts < STALE_TTL_MS) {
                mem[key] = node to ts
                if (now - ts >= TTL_MS) refreshInBackground(key, fetch)
                return node
            }
        }
        val fresh = withTimeoutOrNull(6_000L) { fetch() } ?: return null
        if (fresh.path("results").isArray && fresh.path("results").size() > 0) {
            mem[key] = fresh to now
            writeDisk(key, fresh)
        }
        return fresh
    }

    fun clearCache() {
        mem.clear()
        runCatching { cacheDir?.listFiles()?.forEach { it.delete() } }
    }
}
