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

	mux.HandleFunc("/api/launch", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			URL string `json:"url"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		name, err := LaunchHardenedBrowser(zh.SocksPort(), body.URL)
		w.Header().Set("Content-Type", "application/json")
		if err != nil {
			w.WriteHeader(http.StatusBadRequest)
			_ = json.NewEncoder(w).Encode(map[string]string{"error": err.Error()})
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]string{"browser": name})
	})

	return mux
}

const dashboardHTML = `<!doctype html>
<html lang="en"><head><meta charset="utf-8"/><meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>ZeroHop Desktop</title>
<style>
:root{--bg:#0b101b;--card:#111827;--muted:#94a3b8;--text:#f1f5f9;--border:#1e293b;--accent:#22c55e;--blue:#38bdf8;--red:#ef4444}
*{box-sizing:border-box}body{margin:0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;background:var(--bg);color:var(--text);padding:24px}
.wrap{max-width:780px;margin:0 auto}
.top{display:flex;align-items:center;justify-content:space-between;margin-bottom:18px}
.brand{font-size:22px;font-weight:700;display:flex;align-items:center;gap:10px}.ver{font-size:12px;color:var(--muted);background:var(--card);padding:3px 8px;border-radius:99px;border:1px solid var(--border)}
.pill{display:inline-flex;align-items:center;gap:8px;padding:7px 14px;border-radius:99px;background:var(--card);border:1px solid var(--border);font-size:13px}
.dot{width:10px;height:10px;border-radius:50%;background:var(--red)}.dot.ok{background:var(--accent)}.dot.warn{background:#f59e0b}
.card{background:var(--card);border:1px solid var(--border);border-radius:14px;padding:18px;margin-bottom:16px}
h2{margin:0 0 12px;font-size:15px;color:#cbd5e1}
.btn{cursor:pointer;border:0;border-radius:10px;padding:10px 16px;font-weight:600;font-size:13.5px;color:#052e16;background:var(--accent)}
.btn.sec{background:#1e293b;color:var(--text)}.btn.red{background:#7f1d1d;color:#fecaca}
.ott{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:10px;margin-top:12px}
.ott button{background:#1e293b;color:var(--text);border:1px solid #334155;border-radius:10px;padding:11px;font-weight:600;cursor:pointer}
.ott button:hover{border-color:var(--blue)}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:10px;font-size:13px;color:var(--muted)}.grid b{color:var(--text)}
input,textarea{width:100%;background:#0f172a;color:var(--text);border:1px solid #334155;border-radius:8px;padding:9px 10px;margin:4px 0 10px;font-size:13px}
.prof{display:flex;align-items:center;justify-content:space-between;padding:8px 10px;border-radius:8px;background:#0f172a;margin-bottom:8px;font-size:13px}
.msg{font-size:12.5px;color:var(--blue);margin-top:8px;min-height:18px}
</style></head><body>
<div class="wrap">
  <div class="top">
    <div class="brand">ZeroHop Desktop <span class="ver">v__VERSION__</span></div>
    <div class="pill"><span id="dot" class="dot"></span><span id="statusText">Loading…</span></div>
  </div>

  <div class="card">
    <h2>Hardened Encrypted Browser (100% Widevine DRM • Zero Leaks)</h2>
    <button class="btn" onclick="launch('https://www.hotstar.com/in')">Launch ZeroHop Browser</button>
    <button class="btn sec" style="margin-left:8px" onclick="launch('https://ipleak.net/')">Check IP &amp; DNS Leaks</button>
    <div class="ott">
      <button onclick="launch('https://www.hotstar.com/in')">JioHotstar</button>
      <button onclick="launch('https://www.sonyliv.com/')">SonyLIV</button>
      <button onclick="launch('https://www.fancode.com/')">FanCode</button>
      <button onclick="launch('https://www.zee5.com/')">ZEE5</button>
    </div>
    <div id="launchMsg" class="msg"></div>
  </div>

  <div class="card">
    <h2>Live Telemetry &amp; Leak Canaries</h2>
    <div class="grid" id="stats"></div>
  </div>

  <div class="card">
    <h2>Tunnel Profiles</h2>
    <div id="profileList"></div>
    <h2 style="margin-top:14px">Add / Update Tunnel</h2>
    <input id="pName" placeholder="Profile Name (e.g. Goa Home PC)"/>
    <input id="pUrl" placeholder="Tunnel HTTPS URL (e.g. https://browser.example.com)"/>
    <input id="pPsk" type="password" placeholder="64-hex Relay PSK"/>
    <textarea id="pHdrs" rows="2" placeholder="Optional Edge Headers (Header-Name: value, one per line)"></textarea>
    <button class="btn" onclick="saveProfile()">Save &amp; Connect</button>
  </div>
</div>
<script>
async function refresh(){
  const s = await (await fetch('/api/status')).json();
  const dot = document.getElementById('dot');
  dot.className = 'dot ' + (s.state==='connected'?'ok':s.state==='connecting'?'warn':'');
  document.getElementById('statusText').textContent = s.state==='connected'
    ? (s.profile_name||'Connected') + ' • ' + s.rtt_ms + ' ms • Exit ' + s.exit_ip
    : (s.state==='connecting' ? 'Connecting…' : (s.error || 'Disconnected'));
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
  if(!st.profiles || !st.profiles.length){ el.innerHTML='<div style="color:#94a3b8;font-size:13px">No tunnel configured yet. Add one below.</div>'; return; }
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
async function launch(url){
  const r = await fetch('/api/launch',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({url})});
  const d = await r.json();
  document.getElementById('launchMsg').textContent = d.error ? ('Error: '+d.error) : ('Launched isolated hardened '+d.browser+' → '+url);
}
loadProfiles(); refresh(); setInterval(refresh, 2500);
</script></body></html>`
