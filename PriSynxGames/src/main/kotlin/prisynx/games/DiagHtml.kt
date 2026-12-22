package prisynx.games

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Device / WebView diagnostics page, used to understand slow or stuttering games (TV boxes). */
object DiagHtml {
    @Suppress("DEPRECATION")
    fun deviceJson(): String {
        val o = JSONObject()
        runCatching {
            o.put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            o.put("android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            o.put("hardware", if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE)
            o.put("cores", Runtime.getRuntime().availableProcessors())
            val freqs = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { i ->
                runCatching {
                    File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() / 1000
                }.getOrNull()
            }.distinct()
            o.put("cpuMaxMhz", freqs.joinToString(" / "))
            o.put("isTv", GamesSettings.isTvDevice)
            o.put("lowPerf", GamesSettings.lowPerf)
            o.put("perfMode", GamesSettings.perfMode)
            o.put("showFps", GamesSettings.showFps)
            o.put("engine", JSONObject(NativeEngine.infoJson()))
        }
        runCatching {
            val ctx = GamesSettings.appContext
            val am = ctx?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                o.put("ramMb", mi.totalMem / (1024 * 1024))
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                val pkg = WebView.getCurrentWebViewPackage()
                o.put("webview", "${pkg?.packageName} ${pkg?.versionName}")
            }
        }
        runCatching {
            val activity = com.lagradost.cloudstream3.CommonActivity.activity
            if (activity != null && Build.VERSION.SDK_INT >= 23) {
                val d = activity.windowManager.defaultDisplay
                val m = d.mode
                o.put("displayMode", "${m.physicalWidth}x${m.physicalHeight} @ ${"%.2f".format(m.refreshRate)} Hz")
                val modes = JSONArray()
                d.supportedModes.sortedWith(compareBy({ -it.physicalWidth }, { -it.refreshRate })).forEach {
                    modes.put("${it.physicalWidth}x${it.physicalHeight} @ ${"%.2f".format(it.refreshRate)} Hz")
                }
                o.put("supportedModes", modes)
            }
        }
        return o.toString()
    }

    val HTML: String = """
<!DOCTYPE html>
<html lang="it">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>PriSynx Games · Diagnostica</title>
<style>
  body { margin: 0; padding: 18px; background: #0b0a1a; color: #f5f3ff; font-family: sans-serif; font-size: 15px; }
  h1 { margin: 0 0 6px; font-size: 20px; color: #facc15; }
  .row { display: flex; gap: 10px; padding: 5px 0; border-bottom: 1px solid #241f4a; }
  .k { width: 210px; color: #a5a1c9; flex-shrink: 0; }
  .v { font-weight: 600; word-break: break-word; }
  .bad { color: #f87171; } .ok { color: #4ade80; } .warn { color: #fbbf24; }
  .verdict { margin: 12px 0; padding: 10px 12px; border-radius: 10px; background: #1a1640; line-height: 1.5; }
  button { margin: 10px 10px 0 0; padding: 12px 18px; font-size: 15px; border-radius: 10px; border: 2px solid #a78bfa; background: #1e1a45; color: #fff; }
  button:focus { outline: 3px solid #facc15; }
</style>
</head>
<body>
<h1>Diagnostica prestazioni</h1>
<div id="status">Misurazione in corso (5 secondi)…</div>
<div id="verdict" class="verdict" style="display:none"></div>
<div id="rows"></div>
<button id="fpsBtn">Contatore FPS nei giochi</button>
<button id="againBtn">Ripeti test</button>
<button id="backBtn">Torna al menu</button>
<script>
var rowsEl = document.getElementById("rows");
function row(k, v, cls){
  var d = document.createElement("div"); d.className = "row";
  d.innerHTML = "<div class='k'></div><div class='v'></div>";
  d.children[0].textContent = k; d.children[1].textContent = v;
  if (cls) d.children[1].className = "v " + cls;
  rowsEl.appendChild(d);
}
function webglInfo(){
  var c = document.createElement("canvas"), gl2 = null, gl = null;
  try { gl2 = c.getContext("webgl2"); } catch(e){}
  try { gl = gl2 || c.getContext("webgl"); } catch(e){}
  if (!gl) return { renderer: "nessun WebGL", webgl2: false };
  var r = gl.getParameter(gl.RENDERER);
  try { var ext = gl.getExtension("WEBGL_debug_renderer_info"); if (ext) r = gl.getParameter(ext.UNMASKED_RENDERER_WEBGL); } catch(e){}
  return { renderer: r, webgl2: !!gl2 };
}
function cpuBench(){
  var t0 = performance.now(), x = 0;
  for (var i = 0; i < 30000000; i++) { x = (x + i * 7) ^ (x >>> 3); }
  window.__b = x;
  return Math.round(performance.now() - t0);
}
function measureRaf(ms, cb){
  var frames = 0, slow = 0, last = 0, start = 0;
  function f(t){
    if (!start) { start = t; last = t; }
    else { frames++; if (t - last > 25) slow++; last = t; }
    if (t - start < ms) requestAnimationFrame(f); else cb(frames * 1000 / (t - start), slow, frames);
  }
  requestAnimationFrame(f);
}
function run(){
  rowsEl.innerHTML = "";
  document.getElementById("status").textContent = "Misurazione in corso (5 secondi)…";
  document.getElementById("verdict").style.display = "none";
  fetch("/api/diag").then(function(r){ return r.json(); }).catch(function(){ return {}; }).then(function(dev){
    setTimeout(function(){
      var bench = cpuBench();
      measureRaf(4000, function(hz, slow, frames){
        var gli = webglInfo();
        var hzCls = hz >= 57 ? "ok" : (hz >= 48 ? "bad" : "bad");
        row("Dispositivo", dev.device || "?");
        row("Android", dev.android || "?");
        row("Chip", dev.hardware || "?");
        row("CPU", (dev.cores || "?") + " core · max " + (dev.cpuMaxMhz || "?") + " MHz");
        row("RAM", dev.ramMb ? dev.ramMb + " MB" : "?");
        row("WebView", dev.webview || navigator.userAgent);
        row("Uscita video", dev.displayMode || "?", dev.displayMode && parseFloat(dev.displayMode.split("@")[1]) < 59 ? "bad" : "");
        row("Modalità disponibili", (dev.supportedModes || []).join(" · ") || "?");
        row("Fotogrammi misurati", hz.toFixed(1) + " Hz (" + slow + " scatti su " + frames + ")", hzCls);
        row("Test CPU JavaScript", bench + " ms (più basso = meglio)", bench < 120 ? "ok" : (bench < 300 ? "warn" : "bad"));
        row("WebGL", gli.renderer + (gli.webgl2 ? " · WebGL2" : " · solo WebGL1"), gli.webgl2 ? "" : "warn");
        row("Schermo pagina", window.innerWidth + "x" + window.innerHeight + " · densità " + window.devicePixelRatio);
        row("TV rilevata / Modalità leggera", (dev.isTv ? "sì" : "no") + " / " + (dev.lowPerf ? "attiva" : "spenta") + " (" + (dev.perfMode || "auto") + ")");
        if (dev.engine) row("Motore nativo", "modalità " + dev.engine.mode + " · ABI " + dev.engine.abi + " · " + (dev.engine.loaded ? "caricato" : "non ancora caricato") + (dev.engine.lastError ? " · errore: " + dev.engine.lastError : ""), dev.engine.lastError ? "bad" : "");
        row("Contatore FPS nei giochi", dev.showFps ? "attivo" : "spento");
        var v = [];
        if (hz < 57) v.push("⚠ Lo schermo aggiorna a " + hz.toFixed(0) + " Hz: i giochi sono a 60 fps, quindi scattano e rallentano. Imposta 60 Hz nelle impostazioni video del TV/box (es. 1080p 60Hz).");
        if (slow > frames * 0.05) v.push("⚠ Molti fotogrammi persi anche a vuoto: il dispositivo fatica già a disegnare la pagina.");
        if (bench >= 300) v.push("⚠ CPU lenta per l'emulazione nel browser: NES/Game Boy possono andare, SNES/GBA/Arcade/N64 difficilmente a piena velocità.");
        if (!v.length) v.push("✓ Frequenza e CPU sembrano a posto. Attiva il contatore FPS e guarda il valore dentro al gioco: se è sotto 60 il limite è l'emulazione.");
        var vd = document.getElementById("verdict"); vd.innerHTML = v.join("<br/>"); vd.style.display = "block";
        document.getElementById("status").textContent = "Fatto. Fai una foto di questa pagina (anche sul telefono, per confronto).";
        document.getElementById("fpsBtn").textContent = dev.showFps ? "Disattiva contatore FPS nei giochi" : "Attiva contatore FPS nei giochi";
        document.getElementById("fpsBtn").onclick = function(){
          fetch("/api/diag?fps=" + (dev.showFps ? "0" : "1")).then(function(){ run(); });
        };
      });
    }, 300);
  });
}
document.getElementById("againBtn").onclick = run;
document.getElementById("backBtn").onclick = function(){ location.href = "/menu.html"; };
document.getElementById("backBtn").focus();
run();
</script>
</body>
</html>
"""
}
