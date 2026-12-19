"use strict";

// Held null until BrowserApplication delivers per-boot random SOCKS5 credentials.
// While null, EVERY network request is cancelled fail-closed.
let proxyConfig = null;

function isForbiddenLocalHost(hostname) {
  if (!hostname) return true;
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

// Layer 1: Pre-request gate — block startup race and block web pages scanning localhost/LAN.
browser.webRequest.onBeforeRequest.addListener(
  (details) => {
    if (!proxyConfig) {
      return { cancel: true };
    }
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
      return { cancel: true };
    }
    return {};
  },
  { urls: ["<all_urls>"] },
  ["blocking"]
);

// Layer 2: Supply ephemeral per-boot RFC 1929 SOCKS5 credentials & force remote DNS.
// NEVER returns { type: "direct" }.
browser.proxy.onRequest.addListener(
  (requestInfo) => {
    if (!proxyConfig) {
      // Sinkhole to unroutable loopback port 1 if ever invoked pre-config
      return {
        type: "socks",
        host: "127.0.0.1",
        port: 1,
        proxyDNS: true,
        failoverTimeout: 0
      };
    }
    try {
      const url = new URL(requestInfo.url);
      if (isForbiddenLocalHost(url.hostname)) {
        return {
          type: "socks",
          host: "127.0.0.1",
          port: 1,
          proxyDNS: true,
          failoverTimeout: 0
        };
      }
    } catch (_e) {
      return {
        type: "socks",
        host: "127.0.0.1",
        port: 1,
        proxyDNS: true,
        failoverTimeout: 0
      };
    }

    return {
      type: "socks",
      host: "127.0.0.1",
      port: proxyConfig.port,
      username: proxyConfig.username,
      password: proxyConfig.password,
      proxyDNS: true,
      failoverTimeout: 0
    };
  },
  { urls: ["<all_urls>"] }
);

// Connect to Kotlin BrowserApplication via GeckoView native messaging (with startup-race retry)
let activePort = null;

function connectToNativeHost() {
  if (proxyConfig) return;
  try {
    const port = browser.runtime.connectNative("proxy_config");
    activePort = port;
    port.onMessage.addListener((msg) => {
      if (msg && typeof msg.port === "number" && msg.username && msg.password) {
        proxyConfig = {
          port: msg.port,
          username: String(msg.username),
          password: String(msg.password)
        };
        port.postMessage({ type: "proxy_guard_ready", port: proxyConfig.port });
      }
    });
    port.onDisconnect.addListener(() => {
      activePort = null;
      if (!proxyConfig) {
        setTimeout(connectToNativeHost, 250);
      }
    });
    port.postMessage({ type: "request_proxy_config" });
  } catch (_e) {
    if (!proxyConfig) {
      setTimeout(connectToNativeHost, 250);
    }
  }
}

connectToNativeHost();
