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

// Block web content from scanning localhost or local LAN ports.
// Core SOCKS5 routing & fail-closed enforcement runs natively in Gecko C++ via geckoview-config.yaml
// + LoopbackSocks5Server (zero startup race or proxy.onRequest private-browsing deadlock).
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
      // Ignore internal moz-extension / about URLs
    }
    return {};
  },
  { urls: ["<all_urls>"] },
  ["blocking"]
);

// Notify Kotlin RelayController that the built-in SSRF guard extension is active
try {
  const port = browser.runtime.connectNative("proxy_config");
  port.postMessage({ type: "proxy_guard_ready" });
} catch (_e) {
  // Non-fatal
}
