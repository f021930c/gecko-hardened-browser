"use strict";

function isForbiddenLocalHost(hostname) {
  if (!hostname) return false;
  const h = hostname.trim().toLowerCase().replace(/^\[|\]$/g, "");
  if (
    h === "localhost" ||
    h.endsWith(".localhost") ||
    h === "::1" ||
    h === "0.0.0.0"
  ) {
    return true;
  }
  const parts = h.split(".");
  if (parts.length === 4 && parts.every((p) => /^\d+$/.test(p))) {
    const a = Number(parts[0]);
    const b = Number(parts[1]);
    if (a === 127 || a === 10 || a === 0) return true;
    if (a === 169 && b === 254) return true;
    if (a === 192 && b === 168) return true;
    if (a === 172 && b >= 16 && b <= 31) return true;
    if (a === 100 && b >= 64 && b <= 127) return true;
  }
  if (h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")) {
    return true;
  }
  return false;
}

function shortUrl(raw) {
  try {
    const u = new URL(raw);
    const p = u.pathname.length > 72 ? u.pathname.slice(0, 72) + "..." : u.pathname;
    return `${u.origin}${p}`;
  } catch (_e) {
    return String(raw || "").slice(0, 120);
  }
}

let nativePort = null;

function emitDebug(category, message, isError) {
  if (!nativePort) return;
  try {
    nativePort.postMessage({
      type: "debug_event",
      category: String(category || "DBG"),
      message: String(message || "").slice(0, 360),
      is_error: Boolean(isError)
    });
  } catch (_e) {}
}

// 1. Block web content from scanning localhost or local LAN ports.
browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    try {
      const url = new URL(details.url);
      if (
        (url.protocol === "http:" ||
          url.protocol === "https:" ||
          url.protocol === "ws:" ||
          url.protocol === "wss:") &&
        isForbiddenLocalHost(url.hostname)
      ) {
        emitDebug("SSRF", `Blocked ${url.hostname}`, true);
        return { cancel: true };
      }
    } catch (_e) {
      // Ignore internal URLs
    }
    return {};
  },
  { urls: ["<all_urls>"] },
  ["blocking"]
);

// 1b. Capture HTTP 4xx/5xx and network failures (especially manifest, segment, and DRM license errors)
if (browser.webRequest && browser.webRequest.onErrorOccurred) {
  browser.webRequest.onErrorOccurred.addListener(
    (details) => {
      if (!details || !details.url || details.url.startsWith("moz-extension://")) return;
      emitDebug(
        "HTTP",
        `ERR ${details.error} (${details.type}) ${shortUrl(details.url)}`,
        true
      );
    },
    { urls: ["http://*/*", "https://*/*"] }
  );
}

if (browser.webRequest && browser.webRequest.onCompleted) {
  browser.webRequest.onCompleted.addListener(
    (details) => {
      if (!details || !details.url || details.statusCode < 400) return;
      emitDebug(
        "HTTP",
        `${details.statusCode} (${details.type}) ${shortUrl(details.url)}`,
        true
      );
    },
    { urls: ["http://*/*", "https://*/*"] }
  );
}

// 2. Dynamic Exit-Timezone Sync at document_start so OTT streaming apps (e.g. JioHotstar)
// see browser Date / Intl timezone matching the exit relay region (e.g. Asia/Kolkata).
let registeredTzScript = null;
let currentTzKey = "";

function buildTimezoneInjectionCode(tzName, offsetMin) {
  const safeTz = JSON.stringify(String(tzName));
  const hasOffset = typeof offsetMin === "number" && Number.isFinite(offsetMin);
  const safeOffset = hasOffset ? Number(offsetMin) : "null";

  // Inject into page world synchronously at document_start before any player JS executes
  const pagePayload = `(function() {
    try {
      const TARGET_TZ = ${safeTz};
      const TARGET_OFFSET = ${safeOffset};
      const OrigDTF = Intl.DateTimeFormat;
      try { new OrigDTF(undefined, { timeZone: TARGET_TZ }); } catch (_) { return; }

      function PatchedDTF(locales, options) {
        const opts = Object.assign({}, options || {});
        if (!opts.timeZone) { opts.timeZone = TARGET_TZ; }
        return new OrigDTF(locales, opts);
      }
      PatchedDTF.prototype = OrigDTF.prototype;
      PatchedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
      Object.defineProperty(Intl, "DateTimeFormat", {
        value: PatchedDTF,
        configurable: true,
        writable: true
      });

      if (typeof TARGET_OFFSET === "number") {
        Object.defineProperty(Date.prototype, "getTimezoneOffset", {
          value: function() { return TARGET_OFFSET; },
          configurable: true,
          writable: true
        });
      }
    } catch (_e) {}
  })();`;

  return `(function() {
    try {
      const s = document.createElement("script");
      s.textContent = ${JSON.stringify(pagePayload)};
      (document.documentElement || document.head || document).prepend(s);
      s.remove();
    } catch (_e) {}
  })();`;
}

async function applyTimezonePolicy(msg) {
  const wantEnabled = Boolean(msg && msg.enabled && msg.timezone);
  const nextKey = wantEnabled ? `${msg.timezone}|${msg.offsetMin}` : "off";
  if (nextKey === currentTzKey) return;
  currentTzKey = nextKey;

  if (registeredTzScript) {
    try {
      await registeredTzScript.unregister();
    } catch (_e) {}
    registeredTzScript = null;
  }

  if (wantEnabled && browser.contentScripts && browser.contentScripts.register) {
    try {
      registeredTzScript = await browser.contentScripts.register({
        matches: ["http://*/*", "https://*/*"],
        runAt: "document_start",
        allFrames: true,
        js: [{ code: buildTimezoneInjectionCode(msg.timezone, msg.offsetMin) }]
      });
    } catch (_e) {}
  }
}

// 3. Lightweight page-level DRM (EME), <video>, and JS error observer for Debug & Copy Errors
let registeredDebugScript = null;

function buildDebugObserverContentScript() {
  const pagePayload = `(function() {
    if (window.__geckoDbgInstalled) return;
    window.__geckoDbgInstalled = true;
    const host = (location && location.hostname) || "";
    const send = function(cat, msg, isErr) {
      try {
        window.postMessage({ __geckoDbg: true, cat: cat, msg: host + ": " + msg, isErr: !!isErr }, "*");
      } catch (_) {}
    };

    // Hotstar-only WebCompat shim for GeckoView Android (Mozilla WebCompat #143193/#132686):
    // 1. Shim MediaKeys.getStatusForPolicy -> "usable" (Fennec throws NotSupportedError).
    // 2. Reject Dolby/HEVC/AV1/VP9 codecs on hotstar.com so Hotstar selects stable AVC1 (H.264) + AAC (mp4a).
    if (/(^|\.)hotstar\.com$/i.test(host)) {
      const blockedCodecRe = /(ec-3|ac-3|ac-4|dtsc|dtse|dtsx|hev1|hvc1|dvh1|dvhe|av01|vp09|vp9)/i;
      if (window.MediaSource && typeof window.MediaSource.isTypeSupported === "function") {
        const origITS = window.MediaSource.isTypeSupported.bind(window.MediaSource);
        window.MediaSource.isTypeSupported = function(mime) {
          if (typeof mime === "string" && blockedCodecRe.test(mime)) return false;
          return origITS(mime);
        };
      }
      if (window.MediaKeys && window.MediaKeys.prototype) {
        try {
          Object.defineProperty(window.MediaKeys.prototype, "getStatusForPolicy", {
            value: function() { return Promise.resolve("usable"); },
            configurable: true,
            writable: true
          });
        } catch (_) {}
      }
      if (navigator && typeof navigator.requestMediaKeySystemAccess === "function") {
        const origHotstarRMKSA = navigator.requestMediaKeySystemAccess.bind(navigator);
        navigator.requestMediaKeySystemAccess = function(keySystem, configs) {
          let filtered = configs;
          try {
            if (Array.isArray(configs)) {
              const cleaned = configs.map(function(c) {
                if (!c || typeof c !== "object") return c;
                const copy = Object.assign({}, c);
                if (Array.isArray(copy.videoCapabilities)) {
                  const vc = copy.videoCapabilities.filter(function(v) {
                    return !(v && typeof v.contentType === "string" && blockedCodecRe.test(v.contentType));
                  });
                  if (vc.length > 0) copy.videoCapabilities = vc;
                }
                if (Array.isArray(copy.audioCapabilities)) {
                  const ac = copy.audioCapabilities.filter(function(a) {
                    return !(a && typeof a.contentType === "string" && blockedCodecRe.test(a.contentType));
                  });
                  if (ac.length > 0) copy.audioCapabilities = ac;
                }
                return copy;
              });
              if (cleaned.length > 0) filtered = cleaned;
            }
          } catch (_) {}
          return origHotstarRMKSA(keySystem, filtered);
        };
      }
      send("HOTSTAR", "WebCompat shim active (H.264+AAC, getStatusForPolicy=usable)", false);
    }

    // Capture uncaught page & promise errors
    window.addEventListener("error", function(ev) {
      if (ev && ev.message) {
        send("JS", ev.message + (ev.filename ? " @" + ev.filename.split("/").pop() + ":" + ev.lineno : ""), true);
      }
    }, true);
    window.addEventListener("unhandledrejection", function(ev) {
      const r = ev && ev.reason;
      send("JS", "UnhandledRejection: " + (r && r.message ? r.message : String(r)), true);
    });

    // Observe EME / Widevine requestMediaKeySystemAccess & getStatusForPolicy
    if (navigator && typeof navigator.requestMediaKeySystemAccess === "function") {
      const origRMKSA = navigator.requestMediaKeySystemAccess.bind(navigator);
      navigator.requestMediaKeySystemAccess = function(keySystem, configs) {
        let summary = keySystem;
        try {
          const c0 = configs && configs[0];
          const vc = c0 && c0.videoCapabilities ? c0.videoCapabilities.map(function(v) {
            return (v.contentType || "") + (v.robustness ? "[" + v.robustness + "]" : "");
          }).slice(0, 3).join(", ") : "";
          if (vc) summary += " (" + vc + ")";
        } catch (_) {}
        return origRMKSA(keySystem, configs).then(function(access) {
          send("DRM", "RMKSA OK: " + summary, false);
          try {
            const origCreate = access.createMediaKeys.bind(access);
            access.createMediaKeys = function() {
              return origCreate().then(function(mk) {
                if (mk && typeof mk.getStatusForPolicy === "function") {
                  const origPol = mk.getStatusForPolicy.bind(mk);
                  mk.getStatusForPolicy = function(policy) {
                    return origPol(policy).then(function(st) {
                      send("DRM", "getStatusForPolicy(" + JSON.stringify(policy || {}) + ") => " + st, st !== "usable");
                      return st;
                    }, function(e) {
                      send("DRM", "getStatusForPolicy ERR: " + (e && e.name) + " " + (e && e.message), true);
                      throw e;
                    });
                  };
                }
                return mk;
              }, function(e) {
                send("DRM", "createMediaKeys ERR: " + (e && e.name) + " " + (e && e.message), true);
                throw e;
              });
            };
          } catch (_) {}
          return access;
        }, function(err) {
          send("DRM", "RMKSA FAIL: " + summary + " -> " + (err && err.name) + ": " + (err && err.message), true);
          throw err;
        });
      };
    }

    // Observe <video> / <audio> errors, encrypted events, stalls, and playback start
    let lastWaitLog = 0;
    const mediaErrNames = { 1: "ABORTED", 2: "NETWORK", 3: "DECODE", 4: "SRC_NOT_SUPPORTED" };
    document.addEventListener("error", function(ev) {
      const el = ev && ev.target;
      if (el && (el.tagName === "VIDEO" || el.tagName === "AUDIO") && el.error) {
        const code = el.error.code;
        send("VIDEO", "ERROR " + code + " (" + (mediaErrNames[code] || "?") + "): " + (el.error.message || "") +
          " t=" + Number(el.currentTime || 0).toFixed(2) + "s rs=" + el.readyState + " ns=" + el.networkState, true);
      }
    }, true);
    document.addEventListener("encrypted", function(ev) {
      send("DRM", "encrypted event initDataType=" + (ev && ev.initDataType) + " bytes=" + (ev && ev.initData ? ev.initData.byteLength : 0), false);
    }, true);
    document.addEventListener("playing", function(ev) {
      const el = ev && ev.target;
      if (el && el.tagName === "VIDEO") {
        send("VIDEO", "playing " + el.videoWidth + "x" + el.videoHeight + " t=" + Number(el.currentTime || 0).toFixed(2) + "s", false);
      }
    }, true);
    document.addEventListener("stalled", function(ev) {
      const el = ev && ev.target;
      const now = Date.now();
      if (el && el.tagName === "VIDEO" && now - lastWaitLog > 2000) {
        lastWaitLog = now;
        send("VIDEO", "stalled t=" + Number(el.currentTime || 0).toFixed(2) + "s rs=" + el.readyState + " ns=" + el.networkState, true);
      }
    }, true);
    document.addEventListener("waiting", function(ev) {
      const el = ev && ev.target;
      const now = Date.now();
      if (el && el.tagName === "VIDEO" && now - lastWaitLog > 2000) {
        lastWaitLog = now;
        send("VIDEO", "waiting/buffering t=" + Number(el.currentTime || 0).toFixed(2) + "s rs=" + el.readyState + " ns=" + el.networkState, false);
      }
    }, true);
  })();`;

  return `(function() {
    try {
      window.addEventListener("message", function(ev) {
        if (ev && ev.source === window && ev.data && ev.data.__geckoDbg === true) {
          try {
            browser.runtime.sendMessage({
              type: "page_debug_event",
              category: ev.data.cat,
              message: ev.data.msg,
              is_error: ev.data.isErr
            });
          } catch (_) {}
        }
      });
      const s = document.createElement("script");
      s.textContent = ${JSON.stringify(pagePayload)};
      (document.documentElement || document.head || document).prepend(s);
      s.remove();
    } catch (_e) {}
  })();`;
}

async function ensureDebugObserverRegistered() {
  if (registeredDebugScript || !browser.contentScripts || !browser.contentScripts.register) return;
  try {
    registeredDebugScript = await browser.contentScripts.register({
      matches: ["http://*/*", "https://*/*"],
      runAt: "document_start",
      allFrames: true,
      js: [{ code: buildDebugObserverContentScript() }]
    });
  } catch (_e) {}
}

if (browser.runtime && browser.runtime.onMessage) {
  browser.runtime.onMessage.addListener((msg) => {
    if (msg && msg.type === "page_debug_event") {
      emitDebug(msg.category, msg.message, msg.is_error);
    }
  });
}

// 4. Connect to Kotlin RelayController via GeckoView native messaging
function connectNativePort() {
  try {
    const port = browser.runtime.connectNative("proxy_config");
    nativePort = port;
    port.onMessage.addListener((msg) => {
      if (msg && msg.type === "timezone_sync") {
        applyTimezonePolicy(msg);
      }
    });
    port.onDisconnect.addListener(() => {
      if (nativePort === port) nativePort = null;
      setTimeout(connectNativePort, 1000);
    });
    port.postMessage({ type: "proxy_guard_ready" });
    ensureDebugObserverRegistered();
  } catch (_e) {
    setTimeout(connectNativePort, 500);
  }
}

connectNativePort();
