let eventSource = null;
let lastConfig = null;
let lastSession = null;
let lastWrittenText = "";
let lastProcessedEpochMs = 0;
let lastSseActivityAt = 0;
let reconnectTimer = null;
let refreshTimer = null;
let reconnectDelayMs = 1500;
let isSubscribed = false;
let initInProgress = false;
let keepAlivePort = null;
let currentClipState = null;

function connectKeepAlivePort() {
  try {
    keepAlivePort = chrome.runtime.connect({ name: "offscreen-keepalive" });
    keepAlivePort.onDisconnect.addListener(() => {
      keepAlivePort = null;
      setTimeout(connectKeepAlivePort, 3000);
    });
  } catch (_) {}
}

connectKeepAlivePort();
setInterval(() => {
  if (keepAlivePort) {
    try {
      keepAlivePort.postMessage({ type: "HEARTBEAT" });
    } catch (_) {
      connectKeepAlivePort();
    }
  } else {
    connectKeepAlivePort();
  }
}, 20000);

function notifyBackground(action, payload = {}) {
  chrome.runtime.sendMessage({
    target: "background",
    action,
    ...payload
  }).catch(() => {});
}

async function writeToWindowsClipboard(text) {
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch (_) {}

  const helper = document.getElementById("clip-helper");
  if (!helper) return false;
  helper.value = text;
  helper.focus();
  helper.select();
  try {
    return document.execCommand("copy");
  } catch (e) {
    console.warn("[ts-offscreen] execCommand copy fallo:", e);
    return false;
  }
}

async function readWindowsClipboard() {
  try {
    if (navigator.clipboard && typeof navigator.clipboard.readText === "function") {
      const text = await navigator.clipboard.readText();
      if (typeof text === "string" && text.length > 0) {
        return { ok: true, text };
      }
    }
  } catch (_) {}

  const helper = document.getElementById("clip-helper");
  if (!helper) return { ok: false, error: "Sin helper DOM" };
  helper.value = "";
  helper.focus();
  try {
    const pasted = document.execCommand("paste");
    const val = helper.value;
    helper.value = "";
    if (pasted && val) {
      return { ok: true, text: val };
    }
  } catch (_) {}

  return { ok: false, error: "No se pudo leer el portapapeles desde offscreen." };
}

function parseEpochMs(raw) {
  if (typeof raw === "number" && Number.isFinite(raw)) return raw;
  if (typeof raw === "string" && raw.trim()) {
    const num = Number(raw);
    if (Number.isFinite(num) && num > 0) return num;
    const parsed = Date.parse(raw);
    if (!Number.isNaN(parsed)) return parsed;
  }
  return null;
}

function isSocketHealthy() {
  const open = Boolean(eventSource && eventSource.readyState === EventSource.OPEN);
  const freshKeepAlive = (Date.now() - lastSseActivityAt) < 75000;
  return Boolean(open && isSubscribed && freshKeepAlive);
}

function closeEventSource() {
  isSubscribed = false;
  if (refreshTimer) {
    clearTimeout(refreshTimer);
    refreshTimer = null;
  }
  if (eventSource) {
    try { eventSource.close(); } catch (_) {}
    eventSource = null;
  }
}

function scheduleReconnect(delayOverrideMs = null) {
  if (reconnectTimer) return;
  const delay = typeof delayOverrideMs === "number" ? delayOverrideMs : reconnectDelayMs;
  reconnectDelayMs = Math.min(reconnectDelayMs + 1500, 6000);
  reconnectTimer = setTimeout(async () => {
    reconnectTimer = null;
    if (lastConfig && lastSession?.refreshToken) {
      await subscribeRealtime(lastConfig, lastSession);
    }
  }, delay);
}

window.addEventListener("online", () => {
  if (lastConfig && lastSession?.idToken && !isSocketHealthy()) {
    reconnectDelayMs = 1500;
    subscribeRealtime(lastConfig, lastSession);
  }
});

async function refreshFirebaseToken(config, session) {
  if (!config?.firebaseApiKey || !session?.refreshToken) return null;
  try {
    const resp = await fetch(
      `https://securetoken.googleapis.com/v1/token?key=${encodeURIComponent(config.firebaseApiKey)}`,
      {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: `grant_type=refresh_token&refresh_token=${encodeURIComponent(session.refreshToken)}`
      }
    );
    if (!resp.ok) return null;
    const data = await resp.json();
    if (!data?.id_token) return null;

    const updated = {
      idToken: data.id_token,
      refreshToken: data.refresh_token || session.refreshToken,
      localId: data.user_id || session.localId,
      expiresAtMs: Date.now() + (Number(data.expires_in) || 3600) * 1000
    };
    lastSession = updated;
    notifyBackground("SAVE_SESSION", { session: updated });
    return updated;
  } catch (e) {
    console.warn("[ts-offscreen] Error refrescando token Firebase:", e);
    return null;
  }
}

function scheduleProactiveRefresh() {
  if (refreshTimer) {
    clearTimeout(refreshTimer);
    refreshTimer = null;
  }
  const expiresAt = Number(lastSession?.expiresAtMs) || 0;
  if (!expiresAt) return;
  const msUntilRefresh = Math.max(expiresAt - Date.now() - 300000, 15000);
  refreshTimer = setTimeout(async () => {
    refreshTimer = null;
    if (!lastConfig || !lastSession?.refreshToken) return;
    const refreshed = await refreshFirebaseToken(lastConfig, lastSession);
    if (refreshed) {
      await subscribeRealtime(lastConfig, refreshed);
    }
  }, msUntilRefresh);
}

async function handleIncomingRecord(record, isInitialPut = false) {
  if (!record || typeof record !== "object") return;
  if (record.source_device === "chrome" || !record.content) return;

  const parsedMs = parseEpochMs(record.updated_at);
  if (isInitialPut) {
    if (parsedMs !== null) {
      const isFreshColdStart = lastProcessedEpochMs === 0 && (Date.now() - parsedMs) <= 30000;
      const isNewerReconnect = lastProcessedEpochMs > 0 && parsedMs > lastProcessedEpochMs;
      if (!isFreshColdStart && !isNewerReconnect) {
        if (parsedMs > lastProcessedEpochMs) lastProcessedEpochMs = parsedMs;
        return;
      }
      lastProcessedEpochMs = parsedMs;
    } else {
      return;
    }
  } else if (parsedMs !== null) {
    if (parsedMs < lastProcessedEpochMs) return;
    if (parsedMs === lastProcessedEpochMs && record.content === lastWrittenText) return;
    lastProcessedEpochMs = parsedMs;
  } else if (record.content === lastWrittenText) {
    return;
  }

  lastWrittenText = record.content;
  const ok = await writeToWindowsClipboard(record.content);
  if (ok) {
    notifyBackground("STATUS_CHANGED", {
      status: "ON",
      lastSync: {
        direction: "RECIBIDO",
        preview: record.content.slice(0, 60),
        at: new Date().toISOString()
      }
    });
  }
}

async function subscribeRealtime(config, session) {
  if (!config?.firebaseDbUrl || !session?.idToken || !session?.localId) return;

  closeEventSource();

  // Refresco preventivo si el idToken caduca en < 5 minutos
  if (!session.expiresAtMs || (session.expiresAtMs - Date.now()) < 300000) {
    const refreshed = await refreshFirebaseToken(config, session);
    if (refreshed) {
      session = refreshed;
    }
  }

  lastConfig = config;
  lastSession = session;
  notifyBackground("STATUS_CHANGED", { status: "CONNECTING" });

  const streamUrl = `${config.firebaseDbUrl}/clips/${encodeURIComponent(session.localId)}.json?auth=${encodeURIComponent(session.idToken)}`;
  let isInitialPut = true;

  const es = new EventSource(streamUrl);
  eventSource = es;

  es.addEventListener("open", () => {
    if (eventSource !== es) return;
    isSubscribed = true;
    lastSseActivityAt = Date.now();
    reconnectDelayMs = 1500;
    notifyBackground("STATUS_CHANGED", { status: "ON" });
    scheduleProactiveRefresh();
  });

  es.addEventListener("keep-alive", () => {
    if (eventSource !== es) return;
    lastSseActivityAt = Date.now();
  });

  es.addEventListener("put", async (ev) => {
    if (eventSource !== es) return;
    lastSseActivityAt = Date.now();
    try {
      const parsed = JSON.parse(ev.data);
      const path = parsed?.path || "/";
      if (path === "/") {
        currentClipState = parsed?.data && typeof parsed.data === "object" ? parsed.data : null;
        const wasInitial = isInitialPut;
        isInitialPut = false;
        await handleIncomingRecord(currentClipState, wasInitial);
      } else {
        const key = path.replace(/^\/+/, "");
        if (key) {
          currentClipState = { ...(currentClipState || {}), [key]: parsed?.data };
          await handleIncomingRecord(currentClipState, false);
        }
      }
    } catch (_) {}
  });

  es.addEventListener("patch", async (ev) => {
    if (eventSource !== es) return;
    lastSseActivityAt = Date.now();
    try {
      const parsed = JSON.parse(ev.data);
      if (parsed?.data && typeof parsed.data === "object") {
        currentClipState = { ...(currentClipState || {}), ...parsed.data };
        await handleIncomingRecord(currentClipState, false);
      }
    } catch (_) {}
  });

  es.addEventListener("auth_revoked", async () => {
    if (eventSource !== es) return;
    closeEventSource();
    notifyBackground("STATUS_CHANGED", { status: "CONNECTING" });
    const refreshed = await refreshFirebaseToken(lastConfig, lastSession);
    if (refreshed) {
      await subscribeRealtime(lastConfig, refreshed);
    } else {
      notifyBackground("STATUS_CHANGED", { status: "ERROR" });
      scheduleReconnect();
    }
  });

  es.addEventListener("cancel", () => {
    if (eventSource !== es) return;
    closeEventSource();
    notifyBackground("STATUS_CHANGED", { status: "ERROR" });
    scheduleReconnect();
  });

  es.onerror = async () => {
    if (eventSource !== es) return;
    closeEventSource();
    notifyBackground("STATUS_CHANGED", { status: "ERROR" });
    // Si el token expiró durante suspensión, refrescar antes de reintentar
    if (lastSession?.refreshToken && (!lastSession.expiresAtMs || lastSession.expiresAtMs - Date.now() < 60000)) {
      await refreshFirebaseToken(lastConfig, lastSession);
    }
    scheduleReconnect();
  };
}

async function initClient(config, session) {
  if (initInProgress) return;
  initInProgress = true;
  try {
    if (!config?.firebaseDbUrl || !config?.firebaseApiKey || !session?.idToken || !session?.localId) {
      closeEventSource();
      notifyBackground("STATUS_CHANGED", { status: "OFF" });
      return;
    }

    lastConfig = config;
    lastSession = session;
    await subscribeRealtime(config, session);
  } finally {
    initInProgress = false;
  }
}

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (!message || message.target !== "offscreen") return false;

  (async () => {
    switch (message.action) {
      case "INIT": {
        await initClient(message.config, message.session);
        sendResponse({ ok: true });
        break;
      }

      case "UPDATE_SESSION": {
        if (message.session?.idToken) {
          lastSession = message.session;
          if (lastConfig && (!isSocketHealthy())) {
            await subscribeRealtime(lastConfig, lastSession);
          } else {
            scheduleProactiveRefresh();
          }
        }
        sendResponse({ ok: true });
        break;
      }

      case "PING": {
        if (!lastConfig || !lastSession?.idToken) {
          await initClient(message.config, message.session);
        } else if (!isSocketHealthy()) {
          await subscribeRealtime(message.config, message.session);
        }
        sendResponse({ ok: true, subscribed: isSocketHealthy() });
        break;
      }

      case "READ_CLIPBOARD": {
        const res = await readWindowsClipboard();
        sendResponse(res);
        break;
      }

      default:
        sendResponse({ ok: false });
    }
  })();

  return true;
});

notifyBackground("OFFSCREEN_READY");
