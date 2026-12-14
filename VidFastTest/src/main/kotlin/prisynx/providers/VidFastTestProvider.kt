package prisynx.providers

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import prisynx.providers.core.AudioSync
import prisynx.providers.core.MediaMeta
import prisynx.providers.core.MediaRef
import prisynx.providers.core.ProviderOptions
import prisynx.providers.core.TmdbProvider
import prisynx.providers.core.UA_PC
import prisynx.providers.core.VixMedia
import prisynx.providers.core.absUrl
import prisynx.providers.core.fetchVixMaster
import prisynx.providers.core.json
import prisynx.providers.core.net
import prisynx.providers.core.originOf
import prisynx.providers.core.publishCombinedMaster
import prisynx.providers.core.qualityFromHeight
import prisynx.providers.core.qualityFromText
import prisynx.providers.core.qualityLabel
import prisynx.providers.core.vixAudio
import prisynx.providers.core.vixDelayedTracks
import prisynx.providers.core.vixEnglishAudio
import prisynx.providers.core.vixMedia
import prisynx.providers.core.vixSubtitles
import java.net.URI
import java.util.Collections

/**
 * Standalone experimental provider testing direct `vidfast.vc` extraction on
 * Android via an off-screen WebView (with `WebViewResolver` fallback) plus
 * live diagnostics, VixSrc Italian audio, and AutoSync offsets.
 */
class VidFastTestProvider : TmdbProvider("VidFastTest", "https://vidfast.vc") {

    companion object {
        @Volatile
        var appContext: Context? = null

        private const val TAG = "VidFastTest"
        private const val WEBVIEW_TIMEOUT_MS = 25_000L
        private const val POLL_INTERVAL_MS = 700L

        private val STREAM_URL_RE = Regex(
            "^(?!.*(?:doubleclick|googlesyndication|adservice|analytics|telemetry|/wyzie|/cdn-cgi/|/_next/|/_protection/|/vf/events))https?://.*(?:\\.m3u8(?:$|\\?|#)|master\\.txt(?:$|\\?|#)|/playlist/|/hls/)",
            RegexOption.IGNORE_CASE
        )
        private val ASSET_EXT_RE = Regex(
            "\\.(?:js|css|png|jpe?g|webp|gif|svg|woff2?|ttf|ico|vfm)(?:$|\\?)",
            RegexOption.IGNORE_CASE
        )

        private const val PROBE_JS = """
(function(){
  if (!window.__vfState) {
    window.__vfState = { streamUrl: "", calls: [], err: "", clicked: false, title: "" };
    var st = window.__vfState;
    function pushCall(tag) {
      if (st.calls.length < 12) st.calls.push(tag);
    }
    function noteUrl(u, body) {
      if (!u || typeof u !== "string") return;
      if (!st.streamUrl && body && body.indexOf("#EXTM3U") !== -1) {
        st.streamUrl = u;
      } else if (!st.streamUrl && (/\.m3u8(?:$|\?|#)|master\.txt(?:$|\?|#)/i).test(u) && u.indexOf("vidfast.vc") === -1) {
        st.streamUrl = u;
      }
    }
    if (window.fetch && !window.fetch.__vfHooked) {
      var origFetch = window.fetch;
      window.fetch = function(input, init) {
        var u = typeof input === "string" ? input : (input && input.url ? input.url : "");
        return origFetch.apply(this, arguments).then(function(res) {
          try {
            if (u && (u.indexOf("/n/") !== -1 || u.indexOf("/_protection/") !== -1 || u.indexOf("/cdn-cgi/") !== -1 || res.status >= 400 || (/\.m3u8|master|playlist|hls/i).test(u))) {
              var shortU = u.replace(/^https?:\/\/[^\/]+/, "").slice(0, 48);
              pushCall(res.status + ":" + shortU);
            }
            var ct = (res.headers && res.headers.get("content-type")) || "";
            if (res.ok && (ct.indexOf("mpegurl") !== -1 || ct.indexOf("text") !== -1 || (/\.m3u8|master|playlist|hls/i).test(u))) {
              res.clone().text().then(function(t) { noteUrl(u, t); }).catch(function(){});
            }
          } catch (e) {}
          return res;
        }).catch(function(err) {
          pushCall("ERR:" + String(u).slice(0, 40));
          throw err;
        });
      };
      window.fetch.__vfHooked = true;
    }
    if (window.XMLHttpRequest && !XMLHttpRequest.prototype.__vfHooked) {
      var origOpen = XMLHttpRequest.prototype.open;
      var origSend = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function(m, u) {
        this.__vfUrl = typeof u === "string" ? u : String(u || "");
        return origOpen.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function() {
        var xhr = this;
        xhr.addEventListener("load", function() {
          try {
            var u = xhr.__vfUrl || "";
            if (u && (u.indexOf("/n/") !== -1 || u.indexOf("/_protection/") !== -1 || xhr.status >= 400 || (/\.m3u8|master|playlist/i).test(u))) {
              pushCall(xhr.status + ":" + u.replace(/^https?:\/\/[^\/]+/, "").slice(0, 48));
            }
            if (xhr.status >= 200 && xhr.status < 400 && typeof xhr.responseText === "string") {
              noteUrl(u, xhr.responseText);
            }
          } catch (e) {}
        });
        return origSend.apply(this, arguments);
      };
      XMLHttpRequest.prototype.__vfHooked = true;
    }
  }
  var st = window.__vfState;
  st.title = (document.title || "").slice(0, 60);
  var bodyTxt = (document.body && document.body.innerText ? document.body.innerText : "").replace(/\s+/g, " ").trim();
  if (/Attention Required|Sorry, you have been blocked|Just a moment|Checking your browser/i.test(st.title + " " + bodyTxt)) {
    st.err = "Cloudflare block";
  } else if (/All playback servers failed|Internal player status/i.test(bodyTxt)) {
    st.err = bodyTxt.slice(0, 90);
  }
  var vids = document.querySelectorAll("video");
  for (var i = 0; i < vids.length; i++) {
    var src = vids[i].currentSrc || vids[i].src || "";
    if (src && src.indexOf("http") === 0 && src.indexOf("vidfast.vc") === -1 && !st.streamUrl) {
      st.streamUrl = src;
    }
    if (vids[i].paused && !st.err) {
      try { vids[i].muted = true; vids[i].play(); } catch (e) {}
    }
  }
  if (!st.streamUrl && !st.clicked && !st.err) {
    var btn = document.querySelector('[aria-label*="Play" i], button[class*="play" i]');
    if (btn) {
      st.clicked = true;
      try { btn.click(); } catch (e) {}
    }
  }
  if (!st.streamUrl && window.performance && performance.getEntriesByType) {
    var entries = performance.getEntriesByType("resource") || [];
    for (var j = 0; j < entries.length; j++) {
      var n = entries[j].name || "";
      if ((/\.m3u8(?:$|\?|#)|master\.txt(?:$|\?|#)/i).test(n) && n.indexOf("vidfast.vc") === -1) {
        st.streamUrl = n;
        break;
      }
    }
  }
  return JSON.stringify(st);
})();
"""
    }

    private val qualities = listOf(2160, 1440, 1080, 720)

    private data class CapturedStream(
        val url: String,
        val headers: Map<String, String>,
        val referer: String,
        val cdnHost: String
    )

    private data class CaptureResult(
        val stream: CapturedStream? = null,
        val diagnostic: String = ""
    )

    private data class Source(
        val url: String,
        val quality: Int,
        val premeasuredLength: Double? = null
    )

    override suspend fun resolve(
        ref: MediaRef,
        meta: MediaMeta,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (meta.title.isBlank() && meta.originalTitle.isBlank()) return false

        val season = ref.season ?: 1
        val episode = ref.episode ?: 1
        val pageUrl = if (ref.isTv) {
            "$mainUrl/tv/${ref.id}/$season/$episode?autoPlay=true"
        } else {
            "$mainUrl/movie/${ref.id}?autoPlay=true"
        }

        val (capture, master, info, wyzieSubs) = coroutineScope {
            val web = async { captureStream(pageUrl) }
            val vix = async { fetchVixMaster(ref.id, ref.isTv, season, episode) }
            val sync = async { AudioSync.lookup(meta.imdbId, ref.isTv, season, episode) }
            val subs = async { fetchWyzieSubtitles(ref, season, episode, pageUrl) }
            Quad(web.await(), vix.await(), sync.await(), subs.await())
        }

        val captured = capture.stream
        if (captured == null) {
            val msg = capture.diagnostic.ifBlank { "nessun flusso m3u8 intercettato (${WEBVIEW_TIMEOUT_MS / 1000}s)" }
            Log.w(TAG, "VidFastTest failed for $pageUrl: $msg")
            showToast("VidFastTest: $msg")
            return false
        }

        val sources = expandPlaylist(captured.url, captured.headers)
        if (sources.isEmpty()) {
            showToast("VidFastTest: playlist vuota (${captured.cdnHost})")
            return false
        }

        val topSource = sources.maxByOrNull { it.quality } ?: sources.first()
        val length = topSource.premeasuredLength
            ?: AudioSync.playlistLength(topSource.url, captured.headers)

        val tracks = master?.let { vixMedia(it.text, it.url) }.orEmpty()
        val audio = vixAudio(tracks)
        val vixSubs = vixSubtitles(tracks)
        val sync = AudioSync.verdict(info, length, "vidfast")

        if (audio != null && master != null && !sync.measured && length >= 30 && info.jobs.status == null) {
            val reportLength = length.takeIf { it >= 30 } ?: ((meta.runtime ?: 90) * 60.0)
            AudioSync.report(
                mediaKey = info.mediaKey,
                itaAudio = audio.uri,
                engAudio = vixEnglishAudio(tracks)?.uri,
                audioHeaders = master.headers,
                items = listOf(
                    mapOf(
                        "provider" to "vidfast",
                        "server" to captured.cdnHost.ifBlank { "vidfast" },
                        "video_duration" to reportLength,
                        "headers" to captured.headers,
                        "renditions" to sources.map { mapOf("resolution" to it.quality, "url" to it.url) }
                    )
                )
            )
        }

        val extraSubs = selectSubtitles(wyzieSubs)
        extraSubs.forEach { sub ->
            subtitleCallback(newSubtitleFile(sub.name.ifBlank { sub.language }, sub.uri))
        }

        val hostTag = captured.cdnHost.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()
        val syncedOnly = ProviderOptions.syncedOnly
        var emitted = 0

        for (source in sources.sortedByDescending { it.quality }) {
            if (audio != null && master != null && (!syncedOnly || sync.delayMs != null)) {
                val delay = sync.delayMs
                val shifted = if (delay != null && delay != 0) {
                    vixDelayedTracks(audio, vixSubs, master.headers, delay)
                } else {
                    audio to vixSubs
                }
                if (shifted != null || !syncedOnly) {
                    val (itaAudio, itaSubs) = shifted ?: (audio to vixSubs)
                    emit(
                        callback = callback,
                        url = publishCombinedMaster(source.url, source.quality, itaAudio, itaSubs + extraSubs),
                        label = "VidFastTest ${qualityLabel(source.quality)} ITA ${sync.badge}$hostTag",
                        quality = source.quality,
                        type = ExtractorLinkType.M3U8,
                        referer = captured.referer,
                        headers = captured.headers
                    )
                    emitted++
                }
            }
            if (!syncedOnly) {
                emit(
                    callback = callback,
                    url = source.url,
                    label = "VidFastTest ${qualityLabel(source.quality)} solo video$hostTag",
                    quality = source.quality,
                    type = ExtractorLinkType.M3U8,
                    referer = captured.referer,
                    headers = captured.headers
                )
                emitted++
            }
        }
        return emitted > 0
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private suspend fun captureStream(pageUrl: String): CaptureResult {
        val ctx = appContext
        if (ctx != null) {
            return captureWithAndroidWebView(ctx, pageUrl)
        }
        return captureWithWebViewResolver(pageUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun captureWithAndroidWebView(ctx: Context, pageUrl: String): CaptureResult {
        val deferred = CompletableDeferred<CaptureResult>()
        val mainHandler = Handler(Looper.getMainLooper())
        val notes = Collections.synchronizedList(mutableListOf<String>())
        var webViewRef: WebView? = null
        var webViewUa = UA_PC
        var pollRunnable: Runnable? = null

        fun addNote(entry: String) {
            if (notes.size < 12 && !notes.contains(entry)) notes.add(entry)
        }

        fun buildStream(url: String, reqHeaders: Map<String, String>): CapturedStream {
            val referer = reqHeaders["Referer"]?.ifBlank { null }
                ?: reqHeaders["referer"]?.ifBlank { null }
                ?: "$mainUrl/"
            val origin = reqHeaders["Origin"]?.ifBlank { null }
                ?: reqHeaders["origin"]?.ifBlank { null }
                ?: originOf(referer).ifBlank { mainUrl }
            val headers = linkedMapOf(
                "User-Agent" to (reqHeaders["User-Agent"] ?: webViewUa),
                "Referer" to referer,
                "Origin" to origin
            )
            val cookie = reqHeaders["Cookie"]?.takeIf { it.isNotBlank() }
                ?: runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() }
            if (cookie != null) headers["Cookie"] = cookie
            val host = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
            return CapturedStream(url, headers, referer, host)
        }

        fun finish(result: CaptureResult) {
            if (deferred.isCompleted) return
            deferred.complete(result)
            mainHandler.post {
                pollRunnable?.let { mainHandler.removeCallbacks(it) }
                runCatching {
                    webViewRef?.stopLoading()
                    webViewRef?.destroy()
                }
                webViewRef = null
            }
        }

        mainHandler.post {
            try {
                val wv = WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    webViewUa = settings.userAgentString ?: UA_PC
                }
                webViewRef = wv
                runCatching {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(wv, true)
                }
                val wSpec = View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY)
                val hSpec = View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
                wv.measure(wSpec, hSpec)
                wv.layout(0, 0, 1280, 720)

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        view?.evaluateJavascript(PROBE_JS, null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        view?.evaluateJavascript(PROBE_JS, null)
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val url = request.url.toString()
                        if (STREAM_URL_RE.containsMatchIn(url)) {
                            Log.i(TAG, "Intercepted stream: $url")
                            finish(CaptureResult(stream = buildStream(url, request.requestHeaders)))
                            return null
                        }
                        if (!ASSET_EXT_RE.containsMatchIn(url) &&
                            (url.contains("/n/") || url.contains("/_protection/") || url.contains("/cdn-cgi/"))
                        ) {
                            addNote(url.substringAfter("vidfast.vc").take(45))
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        if (Build.VERSION.SDK_INT >= 23 && request != null && errorResponse != null) {
                            val code = errorResponse.statusCode
                            val u = request.url.toString()
                            if (u.contains("vidfast.vc") && !ASSET_EXT_RE.containsMatchIn(u)) {
                                val shortU = u.substringAfter("vidfast.vc").take(40)
                                addNote("HTTP$code:$shortU")
                                if (request.isForMainFrame && (code == 403 || code >= 500)) {
                                    finish(CaptureResult(diagnostic = "HTTP $code su vidfast.vc (Cloudflare/blocco)"))
                                }
                            }
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (Build.VERSION.SDK_INT >= 23 && request?.isForMainFrame == true) {
                            addNote("WebErr:${error?.errorCode}:${error?.description}")
                        }
                    }

                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?
                    ) {
                        handler?.proceed()
                    }
                }

                val poller = object : Runnable {
                    override fun run() {
                        if (deferred.isCompleted) return
                        wv.evaluateJavascript(PROBE_JS) { raw ->
                            parseProbeResult(raw)?.let { state ->
                                val streamUrl = state.path("streamUrl").asText("").trim()
                                val err = state.path("err").asText("").trim()
                                val title = state.path("title").asText("").trim()
                                val jsCalls = state.path("calls").mapNotNull { it.asText("").ifBlank { null } }
                                jsCalls.forEach(::addNote)
                                if (streamUrl.startsWith("http://") || streamUrl.startsWith("https://")) {
                                    Log.i(TAG, "JS captured stream: $streamUrl")
                                    finish(CaptureResult(stream = buildStream(streamUrl, emptyMap())))
                                    return@evaluateJavascript
                                }
                                if (err.isNotBlank()) {
                                    val tail = notes.takeLast(4).joinToString(", ")
                                    finish(CaptureResult(diagnostic = "$err | $title | $tail"))
                                    return@evaluateJavascript
                                }
                            }
                        }
                        if (!deferred.isCompleted) {
                            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
                        }
                    }
                }
                pollRunnable = poller
                mainHandler.postDelayed(poller, POLL_INTERVAL_MS)
                wv.loadUrl(pageUrl, mapOf("Referer" to "$mainUrl/"))
            } catch (e: Exception) {
                finish(CaptureResult(diagnostic = "WebView init error: ${e.message}"))
            }
        }

        val result = try {
            withTimeoutOrNull(WEBVIEW_TIMEOUT_MS) { deferred.await() }
        } finally {
            if (!deferred.isCompleted) {
                finish(CaptureResult(diagnostic = "cancelled"))
            }
        }
        if (result != null) return result

        val tail = notes.takeLast(5).joinToString(" | ")
        val diag = if (tail.isNotBlank()) "timeout 25s ($tail)" else "timeout 25s (nessuna chiamata player)"
        finish(CaptureResult(diagnostic = diag))
        return CaptureResult(diagnostic = diag)
    }

    private fun parseProbeResult(raw: String?): com.fasterxml.jackson.databind.JsonNode? {
        if (raw.isNullOrBlank() || raw == "null") return null
        val unquoted = if (raw.startsWith("\"") && raw.endsWith("\"")) {
            runCatching { json.readTree(raw).asText("") }.getOrNull() ?: return null
        } else {
            raw
        }
        return runCatching { json.readTree(unquoted) }.getOrNull()
    }

    private suspend fun captureWithWebViewResolver(pageUrl: String): CaptureResult {
        val resolver = WebViewResolver(
            interceptUrl = STREAM_URL_RE,
            userAgent = null,
            useOkhttp = false,
            timeout = WEBVIEW_TIMEOUT_MS
        )
        val req: Request = try {
            resolver.resolveUsingWebView(url = pageUrl, referer = "$mainUrl/").first
        } catch (e: Exception) {
            null
        } ?: return CaptureResult(diagnostic = "WebViewResolver timeout/null")

        val streamUrl = req.url.toString()
        val ua = req.header("User-Agent")
            ?: WebViewResolver.webViewUserAgent
            ?: UA_PC
        val referer = req.header("Referer")?.ifBlank { null } ?: "$mainUrl/"
        val origin = req.header("Origin")?.ifBlank { null }
            ?: originOf(referer).ifBlank { mainUrl }
        val headers = linkedMapOf(
            "User-Agent" to ua,
            "Referer" to referer,
            "Origin" to origin
        )
        req.header("Cookie")?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
        val host = runCatching { URI(streamUrl).host.orEmpty() }.getOrDefault("")
        return CaptureResult(stream = CapturedStream(streamUrl, headers, referer, host))
    }

    private fun showToast(message: String) {
        val ctx = appContext ?: return
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(ctx, message.take(160), Toast.LENGTH_LONG).show() }
        }
    }

    private suspend fun expandPlaylist(
        url: String,
        headers: Map<String, String>
    ): List<Source> {
        val text = try {
            net.get(url, headers = headers, timeout = 15).text
        } catch (e: Exception) {
            return listOf(Source(url, inferQuality(url, 1080)))
        }
        if (text.contains("#EXT-X-STREAM-INF")) {
            val byQuality = linkedMapOf<Int, Pair<Int, String>>()
            val lines = text.split('\n')
            for (i in 0 until lines.size - 1) {
                val line = lines[i].trim()
                if (!line.startsWith("#EXT-X-STREAM-INF:")) continue
                val resMatch = Regex("RESOLUTION=(\\d+)x(\\d+)").find(line)
                val width = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val height = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                val bandwidth = Regex("BANDWIDTH=(\\d+)").find(line)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val quality = when {
                    width >= 3200 || height >= 2000 -> 2160
                    width >= 2400 || height >= 1350 -> 1440
                    width >= 1800 || height >= 1000 -> 1080
                    width >= 1100 || height >= 700 -> 720
                    else -> qualityFromHeight(height).takeIf { it > 0 } ?: continue
                }
                if (quality !in qualities && quality < 720) continue
                val uri = lines[i + 1].trim()
                if (uri.isBlank() || uri.startsWith("#")) continue
                val prev = byQuality[quality]
                if (prev == null || bandwidth > prev.first) {
                    byQuality[quality] = bandwidth to absUrl(uri, url)
                }
            }
            if (byQuality.isNotEmpty()) {
                return byQuality.entries.map { Source(it.value.second, it.key) }
            }
        }
        if (text.contains("#EXTM3U") && text.contains("#EXTINF:")) {
            return listOf(
                Source(
                    url = url,
                    quality = inferQuality(url, 1080),
                    premeasuredLength = AudioSync.playlistLength(text)
                )
            )
        }
        return listOf(Source(url, inferQuality(url, 1080)))
    }

    private fun inferQuality(url: String, fallback: Int): Int =
        qualityFromText(url).takeIf { it > 0 } ?: fallback

    private suspend fun fetchWyzieSubtitles(
        ref: MediaRef,
        season: Int,
        episode: Int,
        referer: String
    ): List<VixMedia> {
        val wyzieUrl = if (ref.isTv) {
            "$mainUrl/wyzie?id=${ref.id}&season=$season&episode=$episode"
        } else {
            "$mainUrl/wyzie?id=${ref.id}"
        }
        val headers = mapOf(
            "User-Agent" to UA_PC,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to referer,
            "Origin" to mainUrl
        )
        val body = try {
            net.get(wyzieUrl, headers = headers, timeout = 6).text
        } catch (e: Exception) {
            return emptyList()
        }
        val root = runCatching { json.readTree(body) }.getOrNull() ?: return emptyList()
        if (!root.isArray) return emptyList()
        val out = mutableListOf<VixMedia>()
        root.forEach { node ->
            val url = node.path("url").asText("").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) return@forEach
            val lang = node.path("language").asText("").trim().lowercase()
            val display = node.path("display").asText("").trim().ifBlank { lang }
            out.add(
                VixMedia(
                    uri = url,
                    type = "SUBTITLES",
                    language = lang,
                    name = display,
                    forced = false
                )
            )
        }
        return out
    }

    private fun selectSubtitles(all: List<VixMedia>): List<VixMedia> {
        val priority = listOf("it", "ita", "en", "eng")
        return all.filter { sub ->
            val l = sub.language.lowercase()
            val n = sub.name.lowercase()
            l in priority || n.contains("italian") || n.contains("english")
        }.distinctBy { it.uri }.take(12)
    }
}
