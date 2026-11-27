package com.local.motioncam

/** 局域网查看的网页（单文件，无外部依赖） */
object LanPage {

    private const val STYLE = """
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
body{margin:0;background:#121418;color:#e8eaed;font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif}
header{padding:14px 18px;font-size:18px;font-weight:600;display:flex;align-items:center;gap:12px}
.dot{width:10px;height:10px;border-radius:50%;background:#555}.rec{background:#ff5252;animation:b 1s infinite alternate}
@keyframes b{to{opacity:.2}}
main{display:grid;grid-template-columns:minmax(0,1fr) 360px;gap:16px;padding:0 16px 16px}
@media(max-width:900px){main{grid-template-columns:1fr}}
.card{background:#1c1f26;border-radius:14px;padding:12px}
.live{width:100%;border-radius:10px;background:#000;display:block;max-height:75vh;object-fit:contain}
video{width:100%;border-radius:10px;background:#000;margin-top:10px;display:none}
.list{max-height:70vh;overflow:auto}
.item{padding:10px;border-radius:10px;cursor:pointer;display:flex;justify-content:space-between}
.item:hover,.item.on{background:#2a3442}.muted{color:#9aa3af;font-size:13px}
input,button{font-size:16px;padding:10px 14px;border-radius:10px;border:0}
button{background:#4fc3f7;color:#00263a;font-weight:600}
</style>"""

    /** error 为 null 时不显示错误；内容是服务端固定文案，不含用户输入 */
    fun login(error: String?) = """<!doctype html><html><head><meta charset="utf-8"><title>本地监控</title>$STYLE</head>
<body><div style="max-width:360px;margin:15vh auto;padding:24px" class="card">
<h2>本地监控</h2><p class="muted">请输入手机 App「设置 → 局域网查看」中显示的访问码</p>
<form action="/login" method="post"><input name="key" type="password" autofocus autocomplete="off" style="width:100%;box-sizing:border-box">
${if (error != null) "<p style=\"color:#ff5252\">$error</p>" else ""}
<p><button style="width:100%">进入</button></p></form></div></body></html>"""

    fun main() = """<!doctype html><html><head><meta charset="utf-8"><title>本地监控</title>$STYLE</head><body>
<header><span id="dot" class="dot"></span><span>本地监控</span><span id="st" class="muted"></span></header>
<main>
<div class="card"><img class="live" src="/live" alt="实时画面">
<video id="v" controls playsinline></video><div id="vt" class="muted" style="margin-top:6px"></div></div>
<div class="card"><div style="display:flex;justify-content:space-between;align-items:center">
<b>录像片段</b><span id="cnt" class="muted"></span></div><div id="list" class="list"></div></div>
</main>
<script>
const list=document.getElementById('list'),v=document.getElementById('v');
async function status(){try{const s=await (await fetch('/api/status')).json();
document.getElementById('dot').className='dot'+(s.recording?' rec':'');
document.getElementById('st').textContent=s.recording?'录像中':(s.armed?'监控中':'未布防');}catch(e){}}
async function clips(){const c=await (await fetch('/api/clips')).json();
document.getElementById('cnt').textContent='共 '+c.length+' 段';list.innerHTML='';
c.forEach(x=>{const d=document.createElement('div');d.className='item';
const a=document.createElement('span');a.textContent=(x.locked?'🔒 ':'')+x.time;
const b=document.createElement('span');b.className='muted';b.textContent=x.size;
d.append(a,b);d.onclick=()=>{document.querySelectorAll('.item').forEach(e=>e.classList.remove('on'));
d.classList.add('on');v.style.display='block';v.src='/clip/'+encodeURIComponent(x.name);v.play();
document.getElementById('vt').textContent=x.time;};list.append(d);});}
status();clips();setInterval(status,2000);setInterval(clips,30000);
</script></body></html>"""
}
