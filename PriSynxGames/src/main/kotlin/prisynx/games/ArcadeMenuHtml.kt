package prisynx.games

/**
 * Retro arcade launcher served at `http://127.0.0.1:18765/menu.html`.
 * Features a 60fps animated Pac-Man neon maze background canvas,
 * ordered platform tabs, live search, integrated Options drawer (Repo, neogeo.zip,
 * and Touch Control Styles), and full TV D-Pad / Gamepad navigation.
 */
object ArcadeMenuHtml {
    const val HTML: String = """
<!DOCTYPE html>
<html lang="it">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<title>PriSynx Games · Sala Giochi</title>
<style>
  :root {
    --bg: #080716;
    --panel: rgba(16, 14, 38, 0.86);
    --card: rgba(24, 21, 56, 0.9);
    --accent: #a78bfa;
    --accent2: #facc15;
    --maze: #3b82f6;
    --text: #f5f3ff;
    --muted: #a5a1c9;
  }
  * { box-sizing: border-box; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: var(--bg); color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    overflow: hidden;
  }
  #bg {
    position: fixed; inset: 0; width: 100%; height: 100%;
    z-index: 0; opacity: 0.62;
  }
  .vignette {
    position: fixed; inset: 0; z-index: 1; pointer-events: none;
    background: radial-gradient(circle at 50% 45%, rgba(8,7,22,0.22) 0%, rgba(8,7,22,0.86) 100%);
  }
  .shell {
    position: relative; z-index: 2; height: 100%;
    display: flex; flex-direction: column;
    padding: 16px 20px 12px;
    gap: 10px;
  }
  .topbar {
    display: flex; flex-wrap: wrap; align-items: center; gap: 10px;
    background: var(--panel); border: 1px solid rgba(167,139,250,0.3);
    border-radius: 16px; padding: 10px 14px; backdrop-filter: blur(8px);
  }
  .brand {
    display: flex; align-items: center; gap: 10px;
    font-size: 19px; font-weight: 800; letter-spacing: 0.5px;
    color: var(--accent2); text-shadow: 0 0 14px rgba(250,204,21,0.45);
  }
  .brand .sub { font-size: 12px; color: var(--muted); font-weight: 600; text-shadow: none; }
  .search {
    margin-left: auto; min-width: 150px; flex: 1 1 200px; max-width: 280px;
    background: rgba(8,7,22,0.88); color: var(--text);
    border: 1px solid rgba(167,139,250,0.38); border-radius: 10px;
    padding: 8px 12px; font-size: 14px; outline: none;
  }
  .search:focus { border-color: var(--accent2); box-shadow: 0 0 0 2px rgba(250,204,21,0.35); }
  .opt-btn {
    cursor: pointer; background: rgba(167,139,250,0.2); color: var(--text);
    border: 1px solid rgba(167,139,250,0.45); border-radius: 10px;
    padding: 8px 13px; font-size: 13px; font-weight: 700;
  }
  .opt-btn:focus, .opt-btn:hover {
    outline: none; border-color: var(--accent2); color: var(--accent2);
    box-shadow: 0 0 0 2px rgba(250,204,21,0.35);
  }
  .tabs {
    display: flex; gap: 8px; overflow-x: auto; padding-bottom: 2px; scrollbar-width: none;
  }
  .tabs::-webkit-scrollbar { display: none; }
  .tab {
    flex: 0 0 auto; cursor: pointer;
    background: var(--panel); color: var(--muted);
    border: 1px solid rgba(167,139,250,0.24);
    border-radius: 999px; padding: 7px 14px; font-size: 13px; font-weight: 700;
    transition: transform .12s, background .12s, border-color .12s, color .12s;
  }
  .tab.active { background: var(--accent); color: #120d26; border-color: var(--accent); }
  .tab:focus { outline: none; border-color: var(--accent2); transform: scale(1.06); color: #fff; }
  .content {
    flex: 1; overflow-y: auto; padding-right: 4px;
    display: flex; flex-direction: column; gap: 16px;
  }
  .section-title {
    display: flex; align-items: center; gap: 10px;
    font-size: 14px; font-weight: 800; color: var(--accent);
    text-transform: uppercase; letter-spacing: 0.9px; margin: 2px 0 8px;
  }
  .count {
    font-size: 11px; padding: 2px 8px; border-radius: 999px;
    background: rgba(167,139,250,0.18); color: var(--text);
  }
  .grid {
    display: grid; gap: 11px;
    grid-template-columns: repeat(auto-fill, minmax(185px, 1fr));
  }
  .card {
    cursor: pointer; text-align: left;
    background: var(--card); color: var(--text);
    border: 1px solid rgba(167,139,250,0.22);
    border-radius: 14px; padding: 10px;
    display: flex; align-items: center; gap: 11px;
    transition: transform .12s, border-color .12s, box-shadow .12s;
  }
  .thumb {
    width: 54px; height: 74px; border-radius: 8px; object-fit: cover; flex: 0 0 auto;
    background: rgba(12,10,30,0.9); border: 1px solid rgba(167,139,250,0.28);
  }
  .card-body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 6px; }
  .card:hover, .card:focus {
    outline: none;
    transform: translateY(-2px) scale(1.03);
    border-color: var(--accent2);
    box-shadow: 0 0 0 2px rgba(250,204,21,0.38), 0 10px 26px rgba(0,0,0,0.55);
  }
  .card:focus .play-pill, .card:hover .play-pill { background: var(--accent2); color: #120d26; }
  .badge-row { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
  .badge {
    font-size: 10px; font-weight: 800; letter-spacing: 0.6px;
    padding: 3px 8px; border-radius: 6px; text-transform: uppercase;
  }
  .play-pill {
    font-size: 10px; font-weight: 800; padding: 2px 8px; border-radius: 999px;
    background: rgba(167,139,250,0.18); color: var(--accent2);
  }
  .title { font-size: 15px; font-weight: 700; line-height: 1.25; }
  .meta { font-size: 11px; color: var(--muted); }
  .empty {
    background: var(--panel); border: 1px dashed rgba(167,139,250,0.4);
    border-radius: 14px; padding: 24px; text-align: center; color: var(--muted);
  }
  .footer {
    font-size: 12px; color: var(--muted); text-align: center;
    background: rgba(8,7,22,0.72); border-radius: 10px; padding: 6px 10px;
  }
  .modal-bg {
    position: fixed; inset: 0; z-index: 20; background: rgba(4,3,14,0.82);
    display: none; align-items: center; justify-content: center; padding: 16px;
  }
  .modal-bg.open { display: flex; }
  .modal {
    width: min(560px, 100%); max-height: 90vh; overflow-y: auto;
    background: #13102a; border: 1px solid rgba(167,139,250,0.45);
    border-radius: 18px; padding: 18px; display: flex; flex-direction: column; gap: 12px;
    box-shadow: 0 20px 60px rgba(0,0,0,0.75);
  }
  .modal h2 { margin: 0; font-size: 18px; color: var(--accent2); }
  body.lite .topbar { backdrop-filter: none; background: #120f2c; }
  body.lite *, body.lite *::before, body.lite *::after {
    transition: none !important; animation: none !important;
    box-shadow: none !important; text-shadow: none !important; filter: none !important;
  }
  body.lite .vignette { display: none; }
  .field label { display: block; font-size: 12px; color: var(--muted); margin-bottom: 5px; font-weight: 600; }
  .field input {
    width: 100%; background: #090717; color: #fff;
    border: 1px solid rgba(167,139,250,0.38); border-radius: 10px; padding: 9px 11px; font-size: 13px;
  }
  .touch-grid { display: grid; grid-template-columns: repeat(2, 1fr); gap: 8px; }
  .pill-choice {
    cursor: pointer; text-align: left; background: #1d1942; color: #e2e8f0;
    border: 1px solid rgba(167,139,250,0.28); border-radius: 10px; padding: 9px 11px; font-size: 12px;
  }
  .pill-choice.selected { border-color: var(--accent2); background: rgba(250,204,21,0.14); color: #fef08a; font-weight: 700; }
  .modal-actions { display: flex; flex-wrap: wrap; gap: 8px; justify-content: flex-end; margin-top: 4px; }
  .btn {
    cursor: pointer; border-radius: 10px; padding: 9px 14px; font-size: 13px; font-weight: 700;
    border: 1px solid rgba(167,139,250,0.4); background: #221d4a; color: #fff;
  }
  .btn.primary { background: var(--accent); color: #120d26; border-color: var(--accent); }
  .btn.warn { background: rgba(239,68,68,0.2); border-color: #f87171; color: #fecaca; }
  .pv-box {
    position: relative; height: 150px; border-radius: 12px; overflow: hidden;
    background: linear-gradient(180deg, #0b091c 0%, #05040d 100%);
    border: 1px solid rgba(167,139,250,0.32); padding: 10px 14px 18px;
    display: flex; flex-direction: column; justify-content: space-between;
  }
  .pv-screen {
    margin: 0 auto; width: 66%; height: 54px; border-radius: 6px;
    background: radial-gradient(circle, rgba(59,130,246,0.22), rgba(8,7,22,0.9));
    border: 1px solid rgba(59,130,246,0.45); display: flex; align-items: center; justify-content: center;
    font-size: 11px; color: #cbd5e1; font-weight: 700;
  }
  .pv-controls {
    display: flex; align-items: flex-end; justify-content: space-between; gap: 8px;
  }
  .pv-dpad {
    width: 44px; height: 44px; position: relative; display: grid;
    grid-template-columns: repeat(3,1fr); grid-template-rows: repeat(3,1fr); gap: 2px;
  }
  .pv-dpad span { display: block; background: rgba(255,255,255,0.28); border-radius: 3px; }
  .pv-dpad span.empty { background: transparent; border: 0; padding: 0; border-radius: 0; }
  .pv-stick {
    width: 44px; height: 44px; border-radius: 999px; border: 2px solid #a78bfa;
    background: radial-gradient(circle, #facc15 35%, rgba(167,139,250,0.2) 38%);
    box-shadow: 0 0 10px rgba(167,139,250,0.55);
  }
  .pv-mid { display: flex; flex-direction: column; gap: 4px; align-items: center; }
  .pv-row { display: flex; gap: 5px; }
  .pv-pill {
    font-size: 9px; padding: 2px 6px; border-radius: 4px;
    border: 1px solid rgba(255,255,255,0.35); background: rgba(255,255,255,0.1); color: #fff; font-weight: 700;
  }
  .pv-abxy { display: grid; grid-template-columns: repeat(3,16px); grid-template-rows: repeat(3,16px); gap: 2px; }
  .pv-btn {
    width: 16px; height: 16px; border-radius: 999px; font-size: 8px; font-weight: 800;
    display: flex; align-items: center; justify-content: center;
    border: 1px solid rgba(255,255,255,0.45); background: rgba(255,255,255,0.12); color: #fff;
  }
  .pv-safe {
    position: absolute; left: 8px; right: 8px; bottom: 3px; border-top: 1px dashed rgba(250,204,21,0.45);
    font-size: 9px; color: #facc15; text-align: center; padding-top: 1px;
  }
</style>
</head>
<body>
<canvas id="bg"></canvas>
<div class="vignette"></div>
<div class="shell">
  <div class="topbar">
    <div class="brand">
      <span>● PRISYNX ARCADE</span>
      <span class="sub" id="statusText">Caricamento catalogo…</span>
    </div>
    <input class="search" id="search" type="search" placeholder="Cerca gioco o console…" />
    <button class="opt-btn" id="openOptBtn">⚙ Opzioni</button>
  </div>
  <div class="tabs" id="tabs"></div>
  <div class="content" id="content"></div>
  <div class="footer">D-Pad / Frecce = naviga · OK / Invio = gioca · ⚙ Opzioni = Repo, neogeo.zip &amp; Stili Touch</div>
</div>

<div class="modal-bg" id="optModal">
  <div class="modal">
    <h2>⚙ Opzioni PriSynx Games</h2>
    <div class="field">
      <label for="optRepo">Repo GitHub ROM / catalog.json (default attiva)</label>
      <input id="optRepo" type="url" />
    </div>
    <div class="field">
      <label for="optBios">BIOS neogeo.zip (default attivo per Neo Geo &amp; Arcade)</label>
      <input id="optBios" type="url" />
    </div>
    <div class="field">
      <label for="optToken">Token GitHub (solo per repo privato · vuoto = mantieni · "-" = rimuovi)</label>
      <input id="optToken" type="password" autocomplete="off" />
    </div>
    <div class="field">
      <label>Stile Comandi Touch</label>
      <div class="touch-grid" id="touchChoices">
        <button class="pill-choice" data-style="off"><strong>OFF · TV / Gamepad</strong><br/>Nessun tasto su schermo</button>
        <button class="pill-choice" data-style="classic"><strong>Stile 1 · Ayu Retro</strong><br/>Crimson + Amber/Cyan (85%)</button>
        <button class="pill-choice" data-style="compact"><strong>Stile 2 · Compatto</strong><br/>Piccoli, trasparenti, dentro</button>
        <button class="pill-choice" data-style="neon"><strong>Stile 3 · Cabinato Neon</strong><br/>Leva Touch + Tasti Colorati</button>
      </div>
    </div>
    <div class="field">
      <label>Anteprima Posizione &amp; Stile Comandi</label>
      <div class="pv-box" id="touchPreview"></div>
    </div>
    <div class="field">
      <label>Motore di emulazione</label>
      <div class="touch-grid" id="engineChoices">
        <button class="pill-choice" data-engine="auto"><strong>Auto</strong><br/>Nativo veloce ovunque (comandi touch, menu, salvataggi), web se non supportato</button>
        <button class="pill-choice" data-engine="native"><strong>Nativo (veloce)</strong><br/>Core libretro come RetroArch · tutte le console</button>
        <button class="pill-choice" data-engine="web"><strong>Web (EmulatorJS)</strong><br/>Emulatore nel browser (più lento)</button>
      </div>
    </div>
    <div class="field">
      <label>Prestazioni (Modalità TV leggera)</label>
      <div class="touch-grid" id="perfChoices">
        <button class="pill-choice" data-perf="auto"><strong>Auto</strong><br/>Leggera solo su Android TV / Fire TV</button>
        <button class="pill-choice" data-perf="on"><strong>Leggera</strong><br/>Menu statico, frameskip, risoluzione ridotta</button>
        <button class="pill-choice" data-perf="off"><strong>Massima qualità</strong><br/>Effetti e risoluzione piena</button>
      </div>
    </div>
    <div class="field">
      <label>Motore cloudstream-games (NES / GBA)</label>
      <div class="touch-grid" id="ayuChoices">
        <button class="pill-choice" data-ayu="fast"><strong>Veloce · EmulatorJS</strong><br/>Core WASM, più gamepad</button>
        <button class="pill-choice" data-ayu="original"><strong>Originale Ayu</strong><br/>Emulatore JavaScript del plugin</button>
      </div>
    </div>
    <div class="meta" id="cacheInfo"></div>
    <div class="modal-actions">
      <button class="btn" id="diagBtn" onclick="location.href='/diag.html'">Diagnostica</button>
      <button class="btn warn" id="clearCacheBtn">Svuota Cache</button>
      <button class="btn" id="resetOptBtn">Ripristina Default</button>
      <button class="btn" id="closeOptBtn">Chiudi</button>
      <button class="btn primary" id="saveOptBtn">Salva &amp; Ricarica</button>
    </div>
  </div>
</div>

<script>
// ── Animated Pac-Man Neon Maze Background ──
(function(){
  var cv = document.getElementById("bg"), ctx = cv.getContext("2d");
  var LITE = document.body.classList.contains("lite");
  var W = 0, H = 0, cols = 0, rows = 0, cell = 44;
  var pac = { x: 2, y: 1, dx: 1, dy: 0 };
  var ghosts = [
    { x: 10, y: 3, dx: -1, dy: 0, color: "#ff4d6d" },
    { x: 14, y: 5, dx: 0, dy: 1, color: "#38bdf8" },
    { x: 6, y: 7, dx: 1, dy: 0, color: "#f472b6" },
    { x: 12, y: 9, dx: 0, dy: -1, color: "#fb923c" }
  ];
  var dots = {};
  function resize(){
    W = cv.width = window.innerWidth;
    H = cv.height = window.innerHeight;
    cols = Math.max(8, Math.floor(W / cell));
    rows = Math.max(6, Math.floor(H / cell));
    dots = {};
    for (var y = 1; y < rows; y += 2) {
      for (var x = 1; x < cols; x += 2) {
        dots[x + "," + y] = true;
      }
    }
  }
  function isWall(cx, cy){
    if (cx < 0 || cy < 0 || cx >= cols || cy >= rows) return true;
    return (cx % 2 === 0 && cy % 2 === 0);
  }
  function stepEntity(e, isPac){
    var nx = e.x + e.dx, ny = e.y + e.dy;
    var turn = Math.random() < (isPac ? 0.25 : 0.32) || isWall(nx, ny);
    if (turn) {
      var dirs = [[1,0],[-1,0],[0,1],[0,-1]].filter(function(d){
        return !isWall(e.x + d[0], e.y + d[1]);
      });
      if (dirs.length) {
        var nonBack = dirs.filter(function(d){ return !(d[0] === -e.dx && d[1] === -e.dy); });
        var list = nonBack.length ? nonBack : dirs;
        var pick = list[Math.floor(Math.random() * list.length)];
        e.dx = pick[0]; e.dy = pick[1];
      }
    }
    if (!isWall(e.x + e.dx, e.y + e.dy)) { e.x += e.dx; e.y += e.dy; }
    if (isPac) {
      delete dots[e.x + "," + e.y];
      if (Object.keys(dots).length < 5) resize();
    }
  }
  var tick = 0;
  function frame(){
    tick++;
    if (tick % 14 === 0) {
      stepEntity(pac, true);
      for (var i = 0; i < ghosts.length; i++) stepEntity(ghosts[i], false);
    }
    ctx.fillStyle = "#080716";
    ctx.fillRect(0, 0, W, H);
    ctx.strokeStyle = "rgba(59,130,246,0.44)";
    ctx.lineWidth = 2;
    for (var y = 0; y < rows; y += 2) {
      for (var x = 0; x < cols; x += 2) {
        ctx.strokeRect(x * cell + 8, y * cell + 8, cell - 16, cell - 16);
      }
    }
    ctx.fillStyle = "rgba(254,240,138,0.68)";
    for (var k in dots) {
      var p = k.split(","), dx = (+p[0] + 0.5) * cell, dy = (+p[1] + 0.5) * cell;
      ctx.beginPath(); ctx.arc(dx, dy, 3, 0, Math.PI * 2); ctx.fill();
    }
    var px = (pac.x + 0.5) * cell, py = (pac.y + 0.5) * cell;
    var ang = Math.atan2(pac.dy, pac.dx);
    var mouth = 0.25 + 0.22 * Math.abs(Math.sin(tick * 0.18));
    ctx.fillStyle = "#facc15";
    ctx.beginPath();
    ctx.moveTo(px, py);
    ctx.arc(px, py, cell * 0.34, ang + mouth, ang + Math.PI * 2 - mouth);
    ctx.closePath();
    ctx.fill();
    for (var g = 0; g < ghosts.length; g++) {
      var gh = ghosts[g], gx = (gh.x + 0.5) * cell, gy = (gh.y + 0.5) * cell, r = cell * 0.32;
      ctx.fillStyle = gh.color;
      ctx.beginPath();
      ctx.arc(gx, gy - r * 0.1, r, Math.PI, 0);
      ctx.lineTo(gx + r, gy + r * 0.85);
      ctx.lineTo(gx + r * 0.4, gy + r * 0.55);
      ctx.lineTo(gx, gy + r * 0.85);
      ctx.lineTo(gx - r * 0.4, gy + r * 0.55);
      ctx.lineTo(gx - r, gy + r * 0.85);
      ctx.closePath();
      ctx.fill();
      ctx.fillStyle = "#fff";
      ctx.beginPath();
      ctx.arc(gx - r * 0.3, gy - r * 0.1, r * 0.22, 0, Math.PI * 2);
      ctx.arc(gx + r * 0.3, gy - r * 0.1, r * 0.22, 0, Math.PI * 2);
      ctx.fill();
      ctx.fillStyle = "#1e3a8a";
      ctx.beginPath();
      ctx.arc(gx - r * 0.3 + gh.dx * 2, gy - r * 0.1 + gh.dy * 2, r * 0.11, 0, Math.PI * 2);
      ctx.arc(gx + r * 0.3 + gh.dx * 2, gy - r * 0.1 + gh.dy * 2, r * 0.11, 0, Math.PI * 2);
      ctx.fill();
    }
    if (!LITE) requestAnimationFrame(frame);
  }
  window.addEventListener("resize", function(){ resize(); if (LITE) frame(); });
  resize();
  frame();
})();

// ── Arcade Menu + Options Logic ──
var PLATFORM_COLORS = {
  "Giochi HTML5": ["#7c3aed", "#f5f3ff"],
  "Arcade MAME": ["#ea580c", "#fff7ed"],
  "Neo Geo": ["#d97706", "#fffbeb"],
  "SNES": ["#6366f1", "#eef2ff"],
  "NES": ["#dc2626", "#fef2f2"],
  "Mega Drive": ["#0284c7", "#f0f9ff"],
  "Game Boy": ["#16a34a", "#f0fdf4"],
  "Game Boy Color": ["#0d9488", "#f0fdfa"],
  "Game Boy Advance": ["#4f46e5", "#eef2ff"],
  "Nintendo 64": ["#059669", "#ecfdf5"]
};
var ORDER = ["Giochi HTML5", "cloudstream-games", "Arcade MAME", "Neo Geo", "SNES", "Nintendo 64", "NES", "Mega Drive", "Game Boy", "Game Boy Color", "Game Boy Advance"];

var allGames = [];
var activeTab = "Tutte";
var query = "";
var selectedTouchStyle = "classic";

function renderTouchPreview(style){
  var box = document.getElementById("touchPreview");
  if (!box) return;
  if (style === "off") {
    box.innerHTML = "<div class='pv-screen'>Schermo Pieno · Telecomando TV / Gamepad</div><div class='pv-safe'>Comandi touch nascosti</div>";
    return;
  }
  var isNeon = style === "neon";
  var isCompact = style === "compact";
  var isAyu = !isNeon && !isCompact;
  var ayuArm = isAyu ? "background:rgba(75,85,99,.92);border:1px solid rgba(255,255,255,.24)" : "";
  var leftHtml = isNeon
    ? "<div class='pv-stick'></div>"
    : "<div style='" + (isAyu ? "padding:4px;border-radius:50%;background:rgba(17,24,39,.72);border:1.5px solid rgba(255,255,255,.18);" : "") + "'>" +
      "<div class='pv-dpad' style='transform:scale(" + (isCompact ? "0.84" : "1") + ");opacity:" + (isCompact ? "0.6" : "0.95") + "'>" +
      "<span class='empty'></span><span style='" + ayuArm + "'></span><span class='empty'></span>" +
      "<span style='" + ayuArm + "'></span><span style='" + ayuArm + "'></span><span style='" + ayuArm + "'></span>" +
      "<span class='empty'></span><span style='" + ayuArm + "'></span><span class='empty'></span></div></div>";
  var aStyle = isNeon ? "border-color:#22c55e;color:#bbf7d0;background:rgba(34,197,94,.2)"
    : (isAyu ? "width:20px;height:20px;font-size:10px;border-color:rgba(252,165,165,.55);background:radial-gradient(circle at 35% 30%,#d32f2f,#8b0000)" : "");
  var bStyle = isNeon ? "border-color:#ef4444;color:#fecaca;background:rgba(239,68,68,.2)" : aStyle;
  var yStyle = isNeon ? "border-color:#facc15;color:#fef08a;background:rgba(250,204,21,.2)"
    : (isAyu ? "border-color:rgba(245,158,11,.7);color:#f59e0b;background:#1f2937" : "");
  var xStyle = isNeon ? "border-color:#38bdf8;color:#bae6fd;background:rgba(56,189,248,.2)"
    : (isAyu ? "border-color:rgba(56,189,248,.7);color:#38bdf8;background:#1f2937" : "");
  var pillStyle = isNeon ? "border-color:#a78bfa;color:#fef08a"
    : (isCompact ? "opacity:.65;font-size:8px" : "border-color:rgba(255,255,255,.22);background:rgba(31,41,55,.8);color:#d1d5db");
  var title = isNeon ? "Cabinato Neon" : (isCompact ? "Compatto" : "Ayu Retro · 85%");
  var abHtml = isAyu
    ? "<div style='display:grid;grid-template-columns:repeat(2,22px);gap:4px;align-items:center'>" +
        "<div class='pv-btn' style='" + yStyle + "'>Y</div><div class='pv-btn' style='" + xStyle + "'>X</div>" +
        "<div class='pv-btn' style='" + bStyle + "'>B</div><div class='pv-btn' style='" + aStyle + "'>A</div>" +
      "</div>"
    : "<div class='pv-abxy' style='transform:scale(" + (isCompact ? "0.86" : "1") + ");opacity:" + (isCompact ? "0.6" : "0.98") + "'>" +
        "<span></span><div class='pv-btn' style='" + xStyle + "'>X</div><span></span>" +
        "<div class='pv-btn' style='" + yStyle + "'>Y</div><span></span><div class='pv-btn' style='" + aStyle + "'>A</div>" +
        "<span></span><div class='pv-btn' style='" + bStyle + "'>B</div><span></span>" +
      "</div>";
  box.innerHTML =
    "<div class='pv-screen'>Gioco (" + title + ")</div>" +
    "<div class='pv-controls'>" +
      leftHtml +
      "<div class='pv-mid'>" +
        "<div class='pv-row'><span class='pv-pill' style='" + pillStyle + "'>Coin</span><span class='pv-pill' style='" + pillStyle + "'>Start</span></div>" +
        "<div class='pv-row'><span class='pv-pill' style='" + pillStyle + "'>Fast</span><span class='pv-pill' style='" + pillStyle + "'>Slow</span></div>" +
      "</div>" +
      abHtml +
    "</div>" +
    "<div class='pv-safe'>Area sicura sopra la barra Android (Fast / Slow ben visibili)</div>";
}

function selectTouchChoice(style){
  selectedTouchStyle = style || "classic";
  document.querySelectorAll("#touchChoices .pill-choice").forEach(function(b){
    b.classList.toggle("selected", b.getAttribute("data-style") === selectedTouchStyle);
  });
  renderTouchPreview(selectedTouchStyle);
}

var selectedPerf = "auto", selectedAyu = "fast", selectedEngine = "auto";
function selectEngineChoice(v){
  selectedEngine = v || "auto";
  document.querySelectorAll("#engineChoices .pill-choice").forEach(function(b){
    b.classList.toggle("selected", b.getAttribute("data-engine") === selectedEngine);
  });
}
document.querySelectorAll("#engineChoices .pill-choice").forEach(function(b){
  b.onclick = function(){ selectEngineChoice(b.getAttribute("data-engine")); };
});
function selectPerfChoice(v){
  selectedPerf = v || "auto";
  document.querySelectorAll("#perfChoices .pill-choice").forEach(function(b){
    b.classList.toggle("selected", b.getAttribute("data-perf") === selectedPerf);
  });
}
function selectAyuChoice(v){
  selectedAyu = v || "fast";
  document.querySelectorAll("#ayuChoices .pill-choice").forEach(function(b){
    b.classList.toggle("selected", b.getAttribute("data-ayu") === selectedAyu);
  });
}
document.querySelectorAll("#perfChoices .pill-choice").forEach(function(b){
  b.onclick = function(){ selectPerfChoice(b.getAttribute("data-perf")); };
});
document.querySelectorAll("#ayuChoices .pill-choice").forEach(function(b){
  b.onclick = function(){ selectAyuChoice(b.getAttribute("data-ayu")); };
});

function loadSettingsUi(){
  fetch("/api/settings").then(function(r){ return r.json(); }).then(function(s){
    document.getElementById("optRepo").value = s.serverUrl || s.defaultSource || "";
    document.getElementById("optBios").value = s.biosUrl || s.defaultBios || "";
    document.getElementById("optToken").value = "";
    document.getElementById("optToken").placeholder = s.hasToken ? "•••••• token salvato" : "ghp_… / github_pat_…";
    selectTouchChoice(s.touchStyle || "classic");
    selectPerfChoice(s.perfMode);
    selectEngineChoice(s.engine);
    selectAyuChoice(s.ayuEngine);
    document.getElementById("cacheInfo").textContent = "Cache ROM/BIOS attuale: " + (s.cacheMb || "0.0") + " MB · Touch attivo: " + (s.touchStyle || "classic") +
      " · TV rilevata: " + (s.isTv ? "sì" : "no") + " · Modalità leggera: " + (s.lowPerf ? "attiva" : "spenta");
  }).catch(function(){});
}

document.querySelectorAll("#touchChoices .pill-choice").forEach(function(btn){
  btn.onclick = function(){ selectTouchChoice(btn.getAttribute("data-style")); };
});
document.getElementById("openOptBtn").onclick = function(){
  loadSettingsUi();
  document.getElementById("optModal").classList.add("open");
};
document.getElementById("closeOptBtn").onclick = function(){
  document.getElementById("optModal").classList.remove("open");
};
document.getElementById("saveOptBtn").onclick = function(){
  var body = "serverUrl=" + encodeURIComponent(document.getElementById("optRepo").value) +
             "&biosUrl=" + encodeURIComponent(document.getElementById("optBios").value) +
             "&touchStyle=" + encodeURIComponent(selectedTouchStyle) +
             "&githubToken=" + encodeURIComponent(document.getElementById("optToken").value) +
             "&perfMode=" + encodeURIComponent(selectedPerf) +
             "&engine=" + encodeURIComponent(selectedEngine) +
             "&ayuEngine=" + encodeURIComponent(selectedAyu);
  fetch("/api/settings", { method: "POST", body: body }).then(function(){
    location.reload();
  });
};
document.getElementById("resetOptBtn").onclick = function(){
  fetch("/api/settings", { method: "POST", body: "reset=1" }).then(function(){
    loadSettingsUi();
    loadGames(true);
  });
};
document.getElementById("clearCacheBtn").onclick = function(){
  fetch("/api/cache/clear", { method: "POST" }).then(function(){
    loadSettingsUi();
  });
};

function renderTabs(){
  var seen = {};
  allGames.forEach(function(g){ seen[g.platform] = (seen[g.platform] || 0) + 1; });
  var names = Object.keys(seen).sort(function(a,b){
    var ia = ORDER.indexOf(a), ib = ORDER.indexOf(b);
    return (ia === -1 ? 99 : ia) - (ib === -1 ? 99 : ib) || a.localeCompare(b);
  });
  var tabs = ["Tutte"].concat(names);
  var el = document.getElementById("tabs");
  el.innerHTML = "";
  tabs.forEach(function(name){
    var btn = document.createElement("button");
    btn.className = "tab" + (activeTab === name ? " active" : "");
    btn.textContent = name === "Tutte" ? "Tutte (" + allGames.length + ")" : name + " (" + seen[name] + ")";
    btn.onclick = function(){ activeTab = name; renderTabs(); renderGrid(); };
    el.appendChild(btn);
  });
}

function renderGrid(){
  var content = document.getElementById("content");
  content.innerHTML = "";
  var q = query.trim().toLowerCase();
  var filtered = allGames.filter(function(g){
    if (activeTab !== "Tutte" && g.platform !== activeTab) return false;
    if (!q) return true;
    return g.title.toLowerCase().indexOf(q) !== -1 || g.platform.toLowerCase().indexOf(q) !== -1;
  });
  if (!filtered.length) {
    var empty = document.createElement("div");
    empty.className = "empty";
    empty.textContent = "Nessun gioco trovato. Controlla ⚙ Opzioni oppure cambia ricerca.";
    content.appendChild(empty);
    return;
  }
  var groups = {};
  filtered.forEach(function(g){
    if (!groups[g.platform]) groups[g.platform] = [];
    groups[g.platform].push(g);
  });
  var keys = Object.keys(groups).sort(function(a,b){
    var ia = ORDER.indexOf(a), ib = ORDER.indexOf(b);
    return (ia === -1 ? 99 : ia) - (ib === -1 ? 99 : ib) || a.localeCompare(b);
  });
  keys.forEach(function(plat){
    var sec = document.createElement("div");
    var h = document.createElement("div");
    h.className = "section-title";
    h.innerHTML = "<span>" + plat + "</span><span class='count'>" + groups[plat].length + "</span>";
    sec.appendChild(h);

    var grid = document.createElement("div");
    grid.className = "grid";
    var col = PLATFORM_COLORS[plat] || ["#64748b", "#f8fafc"];
    groups[plat].forEach(function(g){
      var c = document.createElement("button");
      c.className = "card";
      var biosTag = g.bios ? " · BIOS" : "";
      c.innerHTML =
        "<img class='thumb' loading='lazy' alt=''/>" +
        "<div class='card-body'>" +
          "<div class='badge-row'>" +
            "<span class='badge' style='background:" + col[0] + ";color:" + col[1] + "'>" + g.core + "</span>" +
            "<span class='play-pill'>▶ GIOCA</span>" +
          "</div>" +
          "<div class='title'></div>" +
          "<div class='meta'>" + (g.builtin ? "HTML5 Integrato" : g.platform + biosTag) + "</div>" +
        "</div>";
      c.querySelector(".thumb").src = g.posterUrl || "";
      c.querySelector(".title").textContent = g.title;
      c.onclick = function(){ location.href = g.launchUrl; };
      grid.appendChild(c);
    });
    sec.appendChild(grid);
    content.appendChild(sec);
  });
  var firstCard = content.querySelector(".card");
  if (firstCard && document.activeElement === document.body) firstCard.focus();
}

document.getElementById("search").addEventListener("input", function(e){
  query = e.target.value || "";
  renderGrid();
});

function loadGames(force){
  document.getElementById("statusText").textContent = "Caricamento catalogo…";
  fetch(force ? "/api/games?refresh=1" : "/api/games").then(function(r){ return r.json(); }).then(function(data){
    allGames = Array.isArray(data) ? data : [];
    document.getElementById("statusText").textContent = allGames.length + " giochi pronti";
    renderTabs();
    renderGrid();
  }).catch(function(){
    document.getElementById("statusText").textContent = "Errore caricamento catalogo";
  });
}

loadSettingsUi();
loadGames(false);
</script>
</body>
</html>
    """
}
