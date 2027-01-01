package client

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"strings"
)

func NewDashboardHandler(zh *ZeroHopClient, store *ProfileStore, version string) http.Handler {
	mux := http.NewServeMux()

	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write([]byte(strings.ReplaceAll(dashboardHTML, "__VERSION__", version)))
	})

	mux.HandleFunc("/api/status", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(zh.Snapshot())
	})

	mux.HandleFunc("/api/profiles", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.Method {
		case http.MethodGet:
			_ = json.NewEncoder(w).Encode(store.Load())
		case http.MethodPost:
			var p TunnelProfile
			if err := json.NewDecoder(r.Body).Decode(&p); err != nil {
				http.Error(w, err.Error(), http.StatusBadRequest)
				return
			}
			if strings.TrimSpace(p.ID) == "" {
				var b [8]byte
				_, _ = rand.Read(b[:])
				p.ID = hex.EncodeToString(b[:])
			}
			if strings.TrimSpace(p.Name) == "" {
				p.Name = "Home Server"
			}
			st := store.Load()
			updated := false
			for i := range st.Profiles {
				if st.Profiles[i].ID == p.ID {
					st.Profiles[i] = p
					updated = true
					break
				}
			}
			if !updated {
				st.Profiles = append(st.Profiles, p)
			}
			st.ActiveID = p.ID
			_ = store.Save(st)
			zh.SetProfile(&p)
			_ = json.NewEncoder(w).Encode(st)
		default:
			http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		}
	})

	mux.HandleFunc("/api/profiles/select", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			ID string `json:"id"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		st := store.Load()
		st.ActiveID = body.ID
		_ = store.Save(st)
		zh.SetProfile(st.ActiveProfile())
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(st)
	})

	mux.HandleFunc("/api/profiles/delete", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			ID string `json:"id"`
		}
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		st := store.Load()
		var kept []TunnelProfile
		for _, p := range st.Profiles {
			if p.ID != body.ID {
				kept = append(kept, p)
			}
		}
		st.Profiles = kept
		if st.ActiveID == body.ID {
			if len(kept) > 0 {
				st.ActiveID = kept[0].ID
			} else {
				st.ActiveID = ""
			}
		}
		_ = store.Save(st)
		zh.SetProfile(st.ActiveProfile())
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(st)
	})

	return mux
}

const dashboardHTML = `<!doctype html>
<html lang="en"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>Gecko Browser</title>
<link rel="icon" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 64 64'%3E%3Crect width='64' height='64' rx='16' fill='%230b101b'/%3E%3Cpath d='M32 8L12 17v15c0 13.5 8.5 24 20 28 11.5-4 20-14.5 20-28V17L32 8z' fill='%2310b981'/%3E%3Cpath d='M25 32l5 5 11-12' stroke='%23052e16' stroke-width='5' fill='none' stroke-linecap='round' stroke-linejoin='round'/%3E%3C/svg%3E"/>
<style>
:root{--bg:#070b14;--card:#111827;--card2:#0f172a;--muted:#94a3b8;--text:#f8fafc;--border:#1e293b;--green:#10b981;--blue:#38bdf8;--red:#ef4444;--amber:#f59e0b}
*{box-sizing:border-box}
body{margin:0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Inter,Roboto,sans-serif;background:radial-gradient(circle at top,#111c33 0%,var(--bg) 55%);color:var(--text);min-height:100vh;padding:28px 20px}
.wrap{max-width:860px;margin:0 auto}
.header{display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:12px;margin-bottom:24px}
.brand{display:flex;align-items:center;gap:12px;font-size:22px;font-weight:800;letter-spacing:-0.02em}
.ver{font-size:11.5px;font-weight:600;color:var(--muted);background:var(--card);padding:3px 9px;border-radius:99px;border:1px solid var(--border)}
.pill{display:inline-flex;align-items:center;gap:9px;padding:8px 15px;border-radius:99px;background:rgba(17,24,39,.9);border:1px solid var(--border);font-size:13px;font-weight:500}
.dot{width:10px;height:10px;border-radius:50%;background:var(--red);box-shadow:0 0 8px var(--red)}
.dot.ok{background:var(--green);box-shadow:0 0 8px var(--green)}.dot.warn{background:var(--amber);box-shadow:0 0 8px var(--amber)}
.search-box{display:flex;gap:10px;margin-bottom:22px}
.search-box input{flex:1;background:rgba(17,24,39,.95);color:var(--text);border:1px solid #334155;border-radius:12px;padding:13px 16px;font-size:14.5px;outline:none}
.search-box input:focus{border-color:var(--blue)}
.btn{cursor:pointer;border:0;border-radius:10px;padding:10px 16px;font-weight:600;font-size:13.5px;color:#052e16;background:var(--green);transition:.15s}
.btn:hover{filter:brightness(1.08)}.btn.sec{background:#1e293b;color:var(--text);border:1px solid #334155}.btn.red{background:#7f1d1d;color:#fecaca}
.ott-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:12px;margin-bottom:22px}
.ott-card{display:flex;flex-direction:column;align-items:center;justify-content:center;gap:10px;padding:18px 14px;border-radius:14px;background:rgba(17,24,39,.85);border:1px solid var(--border);color:var(--text);text-decoration:none;font-weight:600;font-size:14px;transition:.15s}
.ott-card:hover{border-color:var(--blue);transform:translateY(-2px);background:#162033}
.ott-icon{width:44px;height:44px;border-radius:12px;display:flex;align-items:center;justify-content:center;font-weight:800;font-size:17px;color:#fff}
.tabs{display:flex;gap:8px;margin-bottom:14px}
.tab{padding:8px 14px;border-radius:9px;background:var(--card);border:1px solid var(--border);color:var(--muted);font-size:13px;font-weight:600;cursor:pointer}
.tab.active{background:#1e293b;color:var(--text);border-color:var(--blue)}
.panel{background:rgba(17,24,39,.9);border:1px solid var(--border);border-radius:14px;padding:18px;display:none}
.panel.active{display:block}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:10px;font-size:13px;color:var(--muted)}.grid b{color:var(--text)}
.field{width:100%;background:var(--card2);color:var(--text);border:1px solid #334155;border-radius:9px;padding:10px 12px;margin:4px 0 10px;font-size:13px}
.prof{display:flex;align-items:center;justify-content:space-between;padding:9px 12px;border-radius:9px;background:var(--card2);border:1px solid var(--border);margin-bottom:8px;font-size:13px}
.hint{font-size:12px;color:var(--muted);margin-top:8px}
</style></head><body>
<div class="wrap">
  <div class="header">
    <div class="brand">
      <svg width="34" height="34" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#111827" stroke="#1e293b" stroke-width="2"/><path d="M32 10L14 18v14c0 12.2 7.8 21.8 18 25.5 10.2-3.7 18-13.3 18-25.5V18L32 10z" fill="#10b981"/><path d="M25 32l5 5 11-12" stroke="#052e16" stroke-width="5" fill="none" stroke-linecap="round" stroke-linejoin="round"/></svg>
      Gecko Browser <span class="ver">v__VERSION__</span>
    </div>
    <div class="pill"><span id="dot" class="dot"></span><span id="statusText">Connecting…</span></div>
  </div>

  <form class="search-box" onsubmit="return goUrl()">
    <input id="urlInput" placeholder="Search Google or enter any website URL (100% encrypted via tunnel)…" autocomplete="off"/>
    <button class="btn" type="submit">Go</button>
  </form>

  <div class="ott-grid">
    <a class="ott-card" href="https://www.hotstar.com/in" target="_blank"><div class="ott-icon" style="background:linear-gradient(135deg,#0f172a,#1d4ed8)">JH</div>JioHotstar</a>
    <a class="ott-card" href="https://www.sonyliv.com/" target="_blank"><div class="ott-icon" style="background:linear-gradient(135deg,#7c3aed,#db2777)">SL</div>SonyLIV</a>
    <a class="ott-card" href="https://www.fancode.com/" target="_blank"><div class="ott-icon" style="background:linear-gradient(135deg,#ea580c,#f59e0b)">FC</div>FanCode</a>
    <a class="ott-card" href="https://www.zee5.com/" target="_blank"><div class="ott-icon" style="background:linear-gradient(135deg,#4f46e5,#9333ea)">Z5</div>ZEE5</a>
  </div>

  <div class="tabs">
    <button class="tab active" onclick="showTab('tunnels',this)">Tunnel Settings</button>
    <button class="tab" onclick="showTab('audit',this)">Security &amp; Leak Audit</button>
    <a class="tab" href="https://ipleak.net/" target="_blank" style="text-decoration:none">Test IP &amp; DNS Leak ↗</a>
  </div>

  <div id="tab-tunnels" class="panel active">
    <div id="profileList"></div>
    <div style="margin-top:14px;font-weight:600;font-size:13.5px;color:#cbd5e1">Add / Update Tunnel Profile</div>
    <input class="field" id="pName" placeholder="Profile Name (e.g. Goa Home PC)"/>
    <input class="field" id="pUrl" placeholder="Tunnel HTTPS URL (e.g. https://browser.example.com)"/>
    <input class="field" id="pPsk" type="password" placeholder="64-hex Relay PSK"/>
    <textarea class="field" id="pHdrs" rows="2" placeholder="Optional Edge Headers (Header-Name: value, one per line)"></textarea>
    <button class="btn" onclick="saveProfile()">Save &amp; Connect</button>
    <div class="hint">All browsing in this window is fail-closed through your encrypted tunnel with remote DNS, WebRTC blocked, and QUIC disabled. Close this browser window when done to disconnect cleanly.</div>
  </div>

  <div id="tab-audit" class="panel">
    <div class="grid" id="stats"></div>
  </div>
</div>
<script>
function showTab(id,btn){
  document.querySelectorAll('.panel').forEach(p=>p.classList.remove('active'));
  document.querySelectorAll('.tab').forEach(b=>b.classList.remove('active'));
  document.getElementById('tab-'+id).classList.add('active');
  btn.classList.add('active');
}
function goUrl(){
  let q = document.getElementById('urlInput').value.trim();
  if(!q) return false;
  let u = /^https?:\/\//i.test(q) ? q : (q.includes('.') && !q.includes(' ') ? 'https://'+q : 'https://www.google.com/search?q='+encodeURIComponent(q));
  window.open(u, '_blank');
  document.getElementById('urlInput').value = '';
  return false;
}
async function refresh(){
  const s = await (await fetch('/api/status')).json();
  const dot = document.getElementById('dot');
  dot.className = 'dot ' + (s.state==='connected'?'ok':s.state==='connecting'?'warn':'');
  document.getElementById('statusText').textContent = s.state==='connected'
    ? (s.profile_name||'Connected') + ' • ' + s.rtt_ms + ' ms • Exit ' + s.exit_ip
    : (s.state==='connecting' ? 'Connecting…' : (s.error || 'Unconfigured — Add Tunnel Below'));
  document.getElementById('stats').innerHTML =
    '<div>Transport: <b>'+s.transport+'</b></div>'+
    '<div>Local SOCKS5: <b>127.0.0.1:'+s.socks_port+'</b></div>'+
    '<div>Remote-DNS Streams: <b>'+s.domain_connects+'</b> (Raw-IP: <b>'+s.raw_ip_connects+'</b>)</div>'+
    '<div>Active Streams: <b>'+s.active_local_streams+'</b> • SSRF Blocked: <b>'+s.blocked_ssrf+'</b></div>'+
    '<div>Server: <b>'+(s.server_hostname||'-')+' (v'+(s.server_version||'-')+')</b></div>'+
    '<div>Last Stream: <b>'+(s.last_stream||'-')+'</b></div>';
}
async function loadProfiles(){
  const st = await (await fetch('/api/profiles')).json();
  const el = document.getElementById('profileList');
  if(!st.profiles || !st.profiles.length){ el.innerHTML='<div style="color:#94a3b8;font-size:13px">No tunnel configured yet. Add one below to start browsing.</div>'; return; }
  el.innerHTML = st.profiles.map(p =>
    '<div class="prof"><div><b>'+(p.id===st.active_id?'● ':'○ ')+p.name+'</b> <span style="color:#94a3b8">('+p.server_url+')</span></div>'+
    '<div><button class="btn sec" style="padding:5px 10px" onclick="selectProf(\''+p.id+'\')">Use</button> '+
    '<button class="btn red" style="padding:5px 10px" onclick="delProf(\''+p.id+'\')">Delete</button></div></div>'
  ).join('');
}
async function saveProfile(){
  const hdrs = document.getElementById('pHdrs').value.split('\n').map(l=>{
    const i=l.indexOf(':'); return i>0?{name:l.slice(0,i).trim(),value:l.slice(i+1).trim()}:null;
  }).filter(Boolean);
  await fetch('/api/profiles',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({
    name:document.getElementById('pName').value.trim(),
    server_url:document.getElementById('pUrl').value.trim(),
    relay_psk:document.getElementById('pPsk').value.trim(),
    edge_headers:hdrs
  })});
  document.getElementById('pPsk').value='';
  await loadProfiles(); await refresh();
}
async function selectProf(id){ await fetch('/api/profiles/select',{method:'POST',body:JSON.stringify({id})}); await loadProfiles(); await refresh(); }
async function delProf(id){ await fetch('/api/profiles/delete',{method:'POST',body:JSON.stringify({id})}); await loadProfiles(); await refresh(); }
loadProfiles(); refresh(); setInterval(refresh, 2500);
</script></body></html>`
