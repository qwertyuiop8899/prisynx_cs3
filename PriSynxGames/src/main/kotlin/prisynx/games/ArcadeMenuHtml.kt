package prisynx.games

/**
 * Retro arcade launcher served at `http://127.0.0.1:18765/menu.html`.
 * Features a lightweight 60fps animated Pac-Man neon maze background canvas,
 * ordered platform tabs, live search, and full TV D-Pad / Gamepad navigation.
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
    --panel: rgba(16, 14, 38, 0.84);
    --card: rgba(24, 21, 56, 0.88);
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
    z-index: 0; opacity: 0.55;
  }
  .vignette {
    position: fixed; inset: 0; z-index: 1; pointer-events: none;
    background: radial-gradient(circle at 50% 45%, rgba(8,7,22,0.28) 0%, rgba(8,7,22,0.88) 100%);
  }
  .shell {
    position: relative; z-index: 2; height: 100%;
    display: flex; flex-direction: column;
    padding: 18px 24px 14px;
    gap: 12px;
  }
  .topbar {
    display: flex; flex-wrap: wrap; align-items: center; gap: 12px;
    background: var(--panel); border: 1px solid rgba(167,139,250,0.28);
    border-radius: 16px; padding: 12px 18px; backdrop-filter: blur(8px);
  }
  .brand {
    display: flex; align-items: center; gap: 10px;
    font-size: 20px; font-weight: 800; letter-spacing: 0.5px;
    color: var(--accent2); text-shadow: 0 0 14px rgba(250,204,21,0.45);
  }
  .brand .sub { font-size: 12px; color: var(--muted); font-weight: 600; text-shadow: none; }
  .search {
    margin-left: auto; min-width: 180px; flex: 0 1 260px;
    background: rgba(8,7,22,0.85); color: var(--text);
    border: 1px solid rgba(167,139,250,0.35); border-radius: 10px;
    padding: 8px 12px; font-size: 14px; outline: none;
  }
  .search:focus { border-color: var(--accent2); box-shadow: 0 0 0 2px rgba(250,204,21,0.35); }
  .tabs {
    display: flex; gap: 8px; overflow-x: auto; padding-bottom: 2px;
    scrollbar-width: none;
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
    display: flex; flex-direction: column; gap: 18px;
  }
  .section-title {
    display: flex; align-items: center; gap: 10px;
    font-size: 15px; font-weight: 800; color: var(--accent);
    text-transform: uppercase; letter-spacing: 0.9px; margin: 2px 0 8px;
  }
  .count {
    font-size: 11px; padding: 2px 8px; border-radius: 999px;
    background: rgba(167,139,250,0.18); color: var(--text);
  }
  .grid {
    display: grid; gap: 12px;
    grid-template-columns: repeat(auto-fill, minmax(190px, 1fr));
  }
  .card {
    cursor: pointer; text-align: left;
    background: var(--card); color: var(--text);
    border: 1px solid rgba(167,139,250,0.22);
    border-radius: 14px; padding: 14px;
    display: flex; flex-direction: column; gap: 8px;
    transition: transform .12s, border-color .12s, box-shadow .12s;
  }
  .card:hover, .card:focus {
    outline: none;
    transform: translateY(-2px) scale(1.03);
    border-color: var(--accent2);
    box-shadow: 0 0 0 2px rgba(250,204,21,0.38), 0 10px 26px rgba(0,0,0,0.55);
  }
  .badge-row { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
  .badge {
    font-size: 10px; font-weight: 800; letter-spacing: 0.6px;
    padding: 3px 8px; border-radius: 6px; text-transform: uppercase;
  }
  .title { font-size: 15px; font-weight: 700; line-height: 1.25; }
  .meta { font-size: 11px; color: var(--muted); }
  .empty {
    background: var(--panel); border: 1px dashed rgba(167,139,250,0.4);
    border-radius: 14px; padding: 24px; text-align: center; color: var(--muted);
  }
  .footer {
    font-size: 12px; color: var(--muted); text-align: center;
    background: rgba(8,7,22,0.7); border-radius: 10px; padding: 6px 10px;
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
  </div>
  <div class="tabs" id="tabs"></div>
  <div class="content" id="content"></div>
  <div class="footer">D-Pad / Frecce = naviga · OK / Invio = gioca · Indietro = esci</div>
</div>
<script>
// ── Animated Pac-Man Neon Maze Background ──
(function(){
  var cv = document.getElementById("bg"), ctx = cv.getContext("2d");
  var W = 0, H = 0, cols = 0, rows = 0, cell = 44;
  var pac = { x: 2, y: 1, dx: 1, dy: 0, t: 0 };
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
        var pick = (nonBack.length ? nonBack : dirs)[Math.floor(Math.random() * (nonBack.length ? nonBack.length : dirs.length))];
        e.dx = pick[0]; e.dy = pick[1];
      }
    }
    if (!isWall(e.x + e.dx, e.y + e.dy)) {
      e.x += e.dx; e.y += e.dy;
    }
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

    // Subtle neon maze pillars
    ctx.strokeStyle = "rgba(59,130,246,0.42)";
    ctx.lineWidth = 2;
    for (var y = 0; y < rows; y += 2) {
      for (var x = 0; x < cols; x += 2) {
        ctx.strokeRect(x * cell + 8, y * cell + 8, cell - 16, cell - 16);
      }
    }

    // Pellets
    ctx.fillStyle = "rgba(254,240,138,0.65)";
    for (var k in dots) {
      var p = k.split(","), dx = (+p[0] + 0.5) * cell, dy = (+p[1] + 0.5) * cell;
      ctx.beginPath(); ctx.arc(dx, dy, 3, 0, Math.PI * 2); ctx.fill();
    }

    // Pac-Man
    var px = (pac.x + 0.5) * cell, py = (pac.y + 0.5) * cell;
    var ang = Math.atan2(pac.dy, pac.dx);
    var mouth = 0.25 + 0.22 * Math.abs(Math.sin(tick * 0.18));
    ctx.fillStyle = "#facc15";
    ctx.beginPath();
    ctx.moveTo(px, py);
    ctx.arc(px, py, cell * 0.34, ang + mouth, ang + Math.PI * 2 - mouth);
    ctx.closePath();
    ctx.fill();

    // Ghosts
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
    requestAnimationFrame(frame);
  }
  window.addEventListener("resize", resize);
  resize();
  frame();
})();

// ── Arcade Menu Logic ──
var PLATFORM_COLORS = {
  "Giochi HTML5": ["#7c3aed", "#f5f3ff"],
  "Arcade MAME": ["#ea580c", "#fff7ed"],
  "Neo Geo": ["#d97706", "#fffbeb"],
  "SNES": ["#6366f1", "#eef2ff"],
  "NES": ["#dc2626", "#fef2f2"],
  "Mega Drive": ["#0284c7", "#f0f9ff"],
  "Game Boy": ["#16a34a", "#f0fdf4"],
  "Game Boy Color": ["#0d9488", "#f0fdfa"],
  "Game Boy Advance": ["#4f46e5", "#eef2ff"]
};
var ORDER = ["Giochi HTML5", "Arcade MAME", "Neo Geo", "SNES", "NES", "Mega Drive", "Game Boy", "Game Boy Color", "Game Boy Advance"];

var allGames = [];
var activeTab = "Tutte";
var query = "";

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
    empty.textContent = "Nessun gioco trovato. Carica le cartelle ROM su stremiomod/rm oppure cambia filtro.";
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
        "<div class='badge-row'>" +
          "<span class='badge' style='background:" + col[0] + ";color:" + col[1] + "'>" + g.core + "</span>" +
          "<span class='meta'>" + (g.builtin ? "HTML5" : "ROM" + biosTag) + "</span>" +
        "</div>" +
        "<div class='title'></div>" +
        "<div class='meta'>" + g.platform + "</div>";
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

fetch("/api/games").then(function(r){ return r.json(); }).then(function(data){
  allGames = Array.isArray(data) ? data : [];
  document.getElementById("statusText").textContent = allGames.length + " giochi pronti";
  renderTabs();
  renderGrid();
}).catch(function(){
  document.getElementById("statusText").textContent = "Errore caricamento catalogo";
});
</script>
</body>
</html>
    """
}
