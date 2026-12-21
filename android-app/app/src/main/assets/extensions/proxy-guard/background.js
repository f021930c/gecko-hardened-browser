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

// 3. Connect to Kotlin RelayController via GeckoView native messaging
function connectNativePort() {
  try {
    const port = browser.runtime.connectNative("proxy_config");
    port.onMessage.addListener((msg) => {
      if (msg && msg.type === "timezone_sync") {
        applyTimezonePolicy(msg);
      }
    });
    port.postMessage({ type: "proxy_guard_ready" });
  } catch (_e) {
    setTimeout(connectNativePort, 500);
  }
}

connectNativePort();
