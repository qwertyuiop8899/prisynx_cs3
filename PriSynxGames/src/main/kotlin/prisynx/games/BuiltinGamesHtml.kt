package prisynx.games

/**
 * Lightweight original HTML5 games bundled directly in PriSynxGames so the
 * arcade menu works immediately on TV remotes (D-Pad/Enter) and touch screens
 * even before uploading personal ROMs.
 */
object BuiltinGamesHtml {
    fun byId(id: String): String? = when (id) {
        "pacmaze" -> PAC_MAZE
        "snake" -> SNAKE
        "breakout" -> BREAKOUT
        "2048" -> GAME_2048
        else -> null
    }

    const val PAC_MAZE: String = """
<!DOCTYPE html><html lang="it"><head><meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"/>
<title>Pac-Maze Mini</title>
<style>html,body{margin:0;height:100%;background:#070614;color:#fff;font-family:sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;overflow:hidden}
#hud{font-size:16px;margin-bottom:10px;color:#facc15;font-weight:700}canvas{border:2px solid #3b82f6;border-radius:10px;background:#000;max-width:94vw;max-height:76vh}
.hint{margin-top:8px;font-size:12px;color:#a5a1c9}</style></head>
<body><div id="hud">Punti: 0 · Vite: 3</div><canvas id="c" width="448" height="448"></canvas>
<div class="hint">D-Pad / Frecce / Swipe · OK = ricomincia</div>
<script>
var MAP=[
"##############",
"#............#",
"#.###.##.###.#",
"#.#...##...#.#",
"#.#.#.##.#.#.#",
"#...#....#...#",
"###.#.##.#.###",
"#...#....#...#",
"#.#.#.##.#.#.#",
"#.#........#.#",
"#.###.##.###.#",
"#.....##.....#",
"#.##......##.#",
"##############"
];
var S=32,cv=document.getElementById("c"),ctx=cv.getContext("2d");
var dots,pac,ghosts,score,lives,over,tick=0;
function reset(){
  dots={}; score=0; lives=3; over=false;
  for(var y=0;y<14;y++) for(var x=0;x<14;x++) if(MAP[y][x]===".") dots[x+","+y]=1;
  spawn();
}
function spawn(){
  pac={x:1,y:1,dx:1,dy:0,ndx:1,ndy:0};
  ghosts=[{x:12,y:12,dx:-1,dy:0,c:"#ff4d6d"},{x:12,y:1,dx:0,dy:1,c:"#38bdf8"},{x:1,y:12,dx:1,dy:0,c:"#f472b6"}];
}
function wall(x,y){return y<0||y>=14||x<0||x>=14||MAP[y][x]==="#";}
function step(){
  if(over) return;
  if(!wall(pac.x+pac.ndx,pac.y+pac.ndy)){pac.dx=pac.ndx;pac.dy=pac.ndy;}
  if(!wall(pac.x+pac.dx,pac.y+pac.dy)){pac.x+=pac.dx;pac.y+=pac.dy;}
  var k=pac.x+","+pac.y;
  if(dots[k]){delete dots[k];score+=10;if(!Object.keys(dots).length){over="HAI VINTO!";}}
  ghosts.forEach(function(g){
    if(Math.random()<.28||wall(g.x+g.dx,g.y+g.dy)){
      var ds=[[1,0],[-1,0],[0,1],[0,-1]].filter(function(d){return !wall(g.x+d[0],g.y+d[1]);});
      if(ds.length){var p=ds[Math.floor(Math.random()*ds.length)];g.dx=p[0];g.dy=p[1];}
    }
    if(!wall(g.x+g.dx,g.y+g.dy)){g.x+=g.dx;g.y+=g.dy;}
    if(g.x===pac.x&&g.y===pac.y){lives--;if(lives<=0)over="GAME OVER";else spawn();}
  });
}
function draw(){
  tick++; if(tick%10===0) step();
  ctx.fillStyle="#000";ctx.fillRect(0,0,448,448);
  for(var y=0;y<14;y++) for(var x=0;x<14;x++){
    if(MAP[y][x]==="#"){ctx.fillStyle="#1d4ed8";ctx.fillRect(x*S+2,y*S+2,S-4,S-4);}
    else if(dots[x+","+y]){ctx.fillStyle="#fde047";ctx.beginPath();ctx.arc(x*S+16,y*S+16,3.5,0,7);ctx.fill();}
  }
  var ang=Math.atan2(pac.dy,pac.dx),m=.22+.2*Math.abs(Math.sin(tick*.25));
  ctx.fillStyle="#facc15";ctx.beginPath();ctx.moveTo(pac.x*S+16,pac.y*S+16);
  ctx.arc(pac.x*S+16,pac.y*S+16,12,ang+m,ang+Math.PI*2-m);ctx.closePath();ctx.fill();
  ghosts.forEach(function(g){
    ctx.fillStyle=g.c;ctx.beginPath();ctx.arc(g.x*S+16,g.y*S+14,11,Math.PI,0);
    ctx.lineTo(g.x*S+27,g.y*S+27);ctx.lineTo(g.x*S+5,g.y*S+27);ctx.closePath();ctx.fill();
  });
  document.getElementById("hud").textContent=over?(over+" · Punti: "+score+" (OK per rigiocare)"):("Punti: "+score+" · Vite: "+lives);
  requestAnimationFrame(draw);
}
document.addEventListener("keydown",function(e){
  if(e.key==="ArrowLeft"){e.preventDefault();pac.ndx=-1;pac.ndy=0;}
  else if(e.key==="ArrowRight"){e.preventDefault();pac.ndx=1;pac.ndy=0;}
  else if(e.key==="ArrowUp"){e.preventDefault();pac.ndx=0;pac.ndy=-1;}
  else if(e.key==="ArrowDown"){e.preventDefault();pac.ndx=0;pac.ndy=1;}
  else if(e.key==="Enter"&&over){reset();}
});
var tx=0,ty=0;
document.addEventListener("touchstart",function(e){tx=e.touches[0].clientX;ty=e.touches[0].clientY;});
document.addEventListener("touchend",function(e){
  var dx=e.changedTouches[0].clientX-tx,dy=e.changedTouches[0].clientY-ty;
  if(Math.max(Math.abs(dx),Math.abs(dy))<20) return;
  if(Math.abs(dx)>Math.abs(dy)){pac.ndx=dx>0?1:-1;pac.ndy=0;}else{pac.ndx=0;pac.ndy=dy>0?1:-1;}
});
reset();draw();
</script></body></html>
    """

    const val SNAKE: String = """
<!DOCTYPE html><html lang="it"><head><meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"/>
<title>Snake Neon</title>
<style>html,body{margin:0;height:100%;background:#080716;color:#fff;font-family:sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;overflow:hidden}
#hud{font-size:16px;margin-bottom:10px;color:#4ade80;font-weight:700}canvas{border:2px solid #7c3aed;border-radius:10px;background:#0f0c29;max-width:94vw;max-height:76vh}
.hint{margin-top:8px;font-size:12px;color:#a5a1c9}</style></head>
<body><div id="hud">Punti: 0 · Record: 0</div><canvas id="c" width="400" height="400"></canvas>
<div class="hint">D-Pad / Frecce / Swipe · OK = ricomincia</div>
<script>
var cv=document.getElementById("c"),ctx=cv.getContext("2d"),N=20,S=20;
var snake,dir,ndir,food,score,best=Number(localStorage.getItem("psg_snake_best")||0),over=false;
function reset(){snake=[{x:10,y:10},{x:9,y:10},{x:8,y:10}];dir={x:1,y:0};ndir={x:1,y:0};score=0;over=false;place();}
function place(){food={x:Math.floor(Math.random()*N),y:Math.floor(Math.random()*N)};}
function step(){
  if(over) return;
  dir=ndir;
  var h={x:(snake[0].x+dir.x+N)%N,y:(snake[0].y+dir.y+N)%N};
  if(snake.some(function(p){return p.x===h.x&&p.y===h.y;})){over=true;draw();return;}
  snake.unshift(h);
  if(h.x===food.x&&h.y===food.y){score+=10;if(score>best){best=score;localStorage.setItem("psg_snake_best",best);}place();}
  else snake.pop();
  draw();
}
function draw(){
  ctx.fillStyle="#0f0c29";ctx.fillRect(0,0,400,400);
  ctx.fillStyle="#f43f5e";ctx.beginPath();ctx.arc(food.x*S+10,food.y*S+10,7,0,7);ctx.fill();
  snake.forEach(function(p,i){ctx.fillStyle=i?"#22c55e":"#86efac";ctx.fillRect(p.x*S+1,p.y*S+1,S-2,S-2);});
  document.getElementById("hud").textContent=over?("GAME OVER · Punti: "+score+" (OK per rigiocare)"):("Punti: "+score+" · Record: "+best);
}
document.addEventListener("keydown",function(e){
  if(e.key==="ArrowLeft"&&dir.x!==1) ndir={x:-1,y:0};
  else if(e.key==="ArrowRight"&&dir.x!==-1) ndir={x:1,y:0};
  else if(e.key==="ArrowUp"&&dir.y!==1) ndir={x:0,y:-1};
  else if(e.key==="ArrowDown"&&dir.y!==-1) ndir={x:0,y:1};
  else if(e.key==="Enter"&&over) reset();
});
var tx=0,ty=0;
document.addEventListener("touchstart",function(e){tx=e.touches[0].clientX;ty=e.touches[0].clientY;});
document.addEventListener("touchend",function(e){
  var dx=e.changedTouches[0].clientX-tx,dy=e.changedTouches[0].clientY-ty;
  if(Math.max(Math.abs(dx),Math.abs(dy))<20) return;
  if(Math.abs(dx)>Math.abs(dy)){if(dx>0&&dir.x!==-1)ndir={x:1,y:0};else if(dx<0&&dir.x!==1)ndir={x:-1,y:0};}
  else{if(dy>0&&dir.y!==-1)ndir={x:0,y:1};else if(dy<0&&dir.y!==1)ndir={x:0,y:-1};}
});
reset();draw();setInterval(step,130);
</script></body></html>
    """

    const val BREAKOUT: String = """
<!DOCTYPE html><html lang="it"><head><meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"/>
<title>Breakout Neon</title>
<style>html,body{margin:0;height:100%;background:#080716;color:#fff;font-family:sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;overflow:hidden}
#hud{font-size:16px;margin-bottom:10px;color:#38bdf8;font-weight:700}canvas{border:2px solid #38bdf8;border-radius:10px;background:#0a091d;max-width:94vw;max-height:76vh}
.hint{margin-top:8px;font-size:12px;color:#a5a1c9}</style></head>
<body><div id="hud">Punti: 0 · Vite: 3</div><canvas id="c" width="480" height="360"></canvas>
<div class="hint">Sinistra / Destra / Touch · OK = ricomincia</div>
<script>
var cv=document.getElementById("c"),ctx=cv.getContext("2d");
var bx,by,dx,dy,px,pw=84,bricks,score,lives,over,left=false,right=false;
var cols=["#f43f5e","#fb923c","#facc15","#4ade80","#38bdf8"];
function reset(){
  score=0;lives=3;over=false;bricks=[];
  for(var r=0;r<5;r++) for(var c=0;c<8;c++) bricks.push({x:20+c*56,y:34+r*20,w:50,h:14,a:1,c:cols[r]});
  serve();
}
function serve(){bx=240;by=240;dx=3.1;dy=-3.2;px=198;}
function loop(){
  ctx.fillStyle="#0a091d";ctx.fillRect(0,0,480,360);
  if(!over){
    if(left) px=Math.max(0,px-6);
    if(right) px=Math.min(480-pw,px+6);
    bx+=dx;by+=dy;
    if(bx<7||bx>473) dx=-dx;
    if(by<7) dy=-dy;
    if(by>330&&bx>px&&bx<px+pw&&dy>0){dy=-dy;dx+=(bx-(px+pw/2))*0.06;}
    if(by>360){lives--;if(lives<=0)over="GAME OVER";else serve();}
    var alive=0;
    bricks.forEach(function(b){
      if(!b.a) return; alive++;
      if(bx>b.x&&bx<b.x+b.w&&by>b.y&&by<b.y+b.h){b.a=0;dy=-dy;score+=10;}
    });
    if(!alive) over="HAI VINTO!";
  }
  bricks.forEach(function(b){if(b.a){ctx.fillStyle=b.c;ctx.fillRect(b.x,b.y,b.w,b.h);}});
  ctx.fillStyle="#a78bfa";ctx.fillRect(px,336,pw,10);
  ctx.fillStyle="#fde047";ctx.beginPath();ctx.arc(bx,by,7,0,7);ctx.fill();
  document.getElementById("hud").textContent=over?(over+" · Punti: "+score+" (OK per rigiocare)"):("Punti: "+score+" · Vite: "+lives);
  requestAnimationFrame(loop);
}
document.addEventListener("keydown",function(e){
  if(e.key==="ArrowLeft") left=true;
  else if(e.key==="ArrowRight") right=true;
  else if(e.key==="Enter"&&over) reset();
});
document.addEventListener("keyup",function(e){if(e.key==="ArrowLeft")left=false;else if(e.key==="ArrowRight")right=false;});
cv.addEventListener("touchmove",function(e){
  var rect=cv.getBoundingClientRect();
  px=Math.max(0,Math.min(480-pw,((e.touches[0].clientX-rect.left)/rect.width)*480-pw/2));
});
reset();loop();
</script></body></html>
    """

    const val GAME_2048: String = """
<!DOCTYPE html>
<html lang="it">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
  <title>2048</title>
  <style>
    html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #14121f; color: #f3f1ff; font-family: sans-serif; display: flex; flex-direction: column; align-items: center; justify-content: center; overflow: hidden; }
    .hdr { display: flex; gap: 24px; align-items: center; margin-bottom: 14px; font-size: 20px; }
    .grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; background: #26213d; padding: 10px; border-radius: 12px; width: min(86vw, 72vh); height: min(86vw, 72vh); box-sizing: border-box; }
    .cell { display: flex; align-items: center; justify-content: center; border-radius: 8px; font-weight: 700; font-size: min(7vw, 6vh); background: #332c52; }
    .hint { margin-top: 12px; font-size: 13px; color: #b7aedb; }
  </style>
</head>
<body>
  <div class="hdr"><strong>2048</strong><span id="sc">Punti: 0</span><span id="best">Best: 0</span></div>
  <div class="grid" id="grid"></div>
  <div class="hint">Usa frecce / D-Pad / swipe · Premi OK per nuova partita</div>
  <script>
    var g, score = 0, best = Number(localStorage.getItem("psg_2048_best") || 0);
    var colors = {0:"#332c52",2:"#ede4ff",4:"#d8c4ff",8:"#b388ff",16:"#9c64ff",32:"#7c4dff",64:"#651fff",128:"#ffd54f",256:"#ffca28",512:"#ffb300",1024:"#ff8f00",2048:"#ff6f00"};
    function init(){ g=[0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]; score=0; add(); add(); draw(); }
    function add(){ var e=[]; for(var i=0;i<16;i++) if(!g[i]) e.push(i); if(e.length) g[e[Math.floor(Math.random()*e.length)]]=Math.random()<.9?2:4; }
    function slide(row){
      var r=row.filter(Boolean);
      for(var i=0;i<r.length-1;i++){ if(r[i]===r[i+1]){ r[i]*=2; score+=r[i]; r.splice(i+1,1); } }
      while(r.length<4) r.push(0);
      return r;
    }
    function move(dir){
      var old=g.join(",");
      for(var i=0;i<4;i++){
        var row;
        if(dir==="L") row=[g[i*4],g[i*4+1],g[i*4+2],g[i*4+3]];
        if(dir==="R") row=[g[i*4+3],g[i*4+2],g[i*4+1],g[i*4]];
        if(dir==="U") row=[g[i],g[i+4],g[i+8],g[i+12]];
        if(dir==="D") row=[g[i+12],g[i+8],g[i+4],g[i]];
        var nr=slide(row);
        if(dir==="L") for(var j=0;j<4;j++) g[i*4+j]=nr[j];
        if(dir==="R") for(var j=0;j<4;j++) g[i*4+3-j]=nr[j];
        if(dir==="U") for(var j=0;j<4;j++) g[i+j*4]=nr[j];
        if(dir==="D") for(var j=0;j<4;j++) g[i+(3-j)*4]=nr[j];
      }
      if(g.join(",")!==old){ add(); if(score>best){ best=score; localStorage.setItem("psg_2048_best",best); } draw(); }
    }
    function draw(){
      var el=document.getElementById("grid"); el.innerHTML="";
      for(var i=0;i<16;i++){
        var v=g[i], d=document.createElement("div"); d.className="cell";
        d.style.background=colors[v]||"#ff3d00";
        d.style.color=(v===2||v===4||v===128||v===256)?"#1c172b":"#fff";
        d.textContent=v||""; el.appendChild(d);
      }
      document.getElementById("sc").textContent="Punti: "+score;
      document.getElementById("best").textContent="Best: "+best;
    }
    document.addEventListener("keydown", function(e){
      if(e.key==="ArrowLeft"){e.preventDefault();move("L");}
      else if(e.key==="ArrowRight"){e.preventDefault();move("R");}
      else if(e.key==="ArrowUp"){e.preventDefault();move("U");}
      else if(e.key==="ArrowDown"){e.preventDefault();move("D");}
      else if(e.key==="Enter"){init();}
    });
    var tx=0,ty=0;
    document.addEventListener("touchstart",function(e){tx=e.touches[0].clientX;ty=e.touches[0].clientY;});
    document.addEventListener("touchend",function(e){
      var dx=e.changedTouches[0].clientX-tx, dy=e.changedTouches[0].clientY-ty;
      if(Math.max(Math.abs(dx),Math.abs(dy))<25) return;
      if(Math.abs(dx)>Math.abs(dy)) move(dx>0?"R":"L"); else move(dy>0?"D":"U");
    });
    init();
  </script>
</body>
</html>
    """
}
