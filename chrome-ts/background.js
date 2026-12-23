importScripts("config.js");

const OFFSCREEN_URL = "offscreen.html";
const KEEPALIVE_ALARM = "ts-keep-alive";

let creatingOffscreen = null;
let initPromise = null;
let cachedState = null;
let currentStatus = "OFF"; // "ON" | "CONNECTING" | "ERROR" | "OFF"
let syncWriteTimer = null;

// Variables para evitar doble envío en <250ms pero permitir reenviar intencionalmente después
let lastSentText = "";
let lastSentAt = 0;

function normalizeDbUrl(rawUrl) {
  let clean = String(rawUrl || "").trim();
  if (!clean) return "";
  if (!/^https?:\/\//i.test(clean)) {
    clean = `https://${clean}`;
  }
  try {
    return new URL(clean).origin.replace(/\/+$/, "");
  } catch (_) {
    return clean.replace(/\/\.json$/i, "").replace(/\/+$/, "");
  }
}

function updateBadge(status) {
  currentStatus = status;
  if (status === "ON") {
    chrome.action.setBadgeText({ text: "ON" });
    chrome.action.setBadgeBackgroundColor({ color: "#22c55e" });
  } else if (status === "CONNECTING") {
    chrome.action.setBadgeText({ text: "..." });
    chrome.action.setBadgeBackgroundColor({ color: "#f59e0b" });
  } else if (status === "ERROR") {
    chrome.action.setBadgeText({ text: "!" });
    chrome.action.setBadgeBackgroundColor({ color: "#ef4444" });
  } else {
    chrome.action.setBadgeText({ text: "" });
  }
}

function scheduleLastSyncWrite(state, lastSync) {
  state.lastSync = lastSync;
  if (syncWriteTimer) clearTimeout(syncWriteTimer);
  syncWriteTimer = setTimeout(() => {
    syncWriteTimer = null;
    chrome.storage.local.set({ lastSync }).catch(() => {});
  }, 1200);
}

async function getStoredState(forceReload = false) {
  if (cachedState && !forceReload) {
    return cachedState;
  }
  const data = await chrome.storage.local.get([
    "firebaseDbUrl",
    "firebaseApiKey",
    "session",
    "username",
    "lastSync"
  ]);
  cachedState = {
    firebaseDbUrl: normalizeDbUrl(data.firebaseDbUrl || TS_CONFIG.DEFAULT_FIREBASE_DB_URL || ""),
    firebaseApiKey: (data.firebaseApiKey || TS_CONFIG.DEFAULT_FIREBASE_API_KEY || "").trim(),
    session: data.session || null,
    username: data.username || "",
    lastSync: data.lastSync || null
  };
  return cachedState;
}

async function saveSession(session) {
  const state = await getStoredState();
  state.session = session;
  cachedState = state;
  await chrome.storage.local.set({ session });
}

/**
 * Refresca el idToken de Firebase directamente vía REST (securetoken.googleapis.com).
 */
async function refreshAccessToken(state) {
  if (!state?.session?.refreshToken || !state.firebaseApiKey) {
    return null;
  }
  const res = await fetch(
    `https://securetoken.googleapis.com/v1/token?key=${encodeURIComponent(state.firebaseApiKey)}`,
    {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: `grant_type=refresh_token&refresh_token=${encodeURIComponent(state.session.refreshToken)}`,
      keepalive: true
    }
  );
  if (!res.ok) {
    return null;
  }
  const data = await res.json();
  if (!data?.id_token) return null;

  const newSession = {
    idToken: data.id_token,
    refreshToken: data.refresh_token || state.session.refreshToken,
    localId: data.user_id || state.session.localId,
    expiresAtMs: Date.now() + (Number(data.expires_in) || 3600) * 1000
  };

  await saveSession(newSession);
  if (await hasOffscreenDocument()) {
    chrome.runtime.sendMessage({
      target: "offscreen",
      action: "UPDATE_SESSION",
      session: newSession
    }).catch(() => {});
  }
  return newSession;
}

/**
 * Envío DIRECTO vía PUT REST a Firebase RTDB desde el Service Worker:
 * 0 ms de dependencia con offscreen.js.
 */
async function sendTextDirect(text, allowRapidDuplicate = false) {
  const clean = typeof text === "string" ? text : "";
  if (!clean.trim()) {
    return { ok: false, error: "Texto vacío." };
  }

  const now = Date.now();
  if (clean === lastSentText && now - lastSentAt < (allowRapidDuplicate ? 150 : 250)) {
    return { ok: true, skipped: true };
  }

  let state = await getStoredState();
  if (!state.firebaseDbUrl || !state.firebaseApiKey || !state.session?.idToken) {
    state = await getStoredState(true);
  }
  if (!state.firebaseDbUrl || !state.firebaseApiKey || !state.session?.idToken || !state.session?.localId) {
    return { ok: false, error: "Sin sesión activa." };
  }

  // Refresco preventivo si el idToken expira en < 2 minutos
  const expiresAtMs = Number(state.session.expiresAtMs) || 0;
  if (expiresAtMs > 0 && expiresAtMs - now < 120000) {
    const refreshed = await refreshAccessToken(state);
    if (refreshed) {
      state = await getStoredState();
    }
  }

  lastSentText = clean;
  lastSentAt = now;
  const payload = {
    content: clean,
    source_device: "chrome",
    updated_at: now
  };

  const doPut = async (idToken) => {
    const url = `${state.firebaseDbUrl}/clips/${encodeURIComponent(state.session.localId)}.json?auth=${encodeURIComponent(idToken)}&print=silent`;
    return await fetch(url, {
      method: "PUT",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
      keepalive: true
    });
  };

  const lastSync = {
    direction: "ENVIADO",
    preview: clean.slice(0, 60),
    at: new Date(now).toISOString()
  };

  try {
    let resp = await doPut(state.session.idToken);
    if (resp.status === 401 || resp.status === 403) {
      const refreshed = await refreshAccessToken(state);
      if (refreshed?.idToken) {
        resp = await doPut(refreshed.idToken);
      }
    }
    if (!resp.ok && resp.status >= 500) {
      await new Promise((r) => setTimeout(r, 300));
      resp = await doPut(state.session.idToken);
    }

    if (resp.ok) {
      scheduleLastSyncWrite(state, lastSync);
      return { ok: true };
    }

    const errText = await resp.text().catch(() => "");
    console.error("[ts] Error PUT Firebase RTDB:", resp.status, errText);
    return { ok: false, error: `HTTP ${resp.status}` };
  } catch (err) {
    try {
      await new Promise((r) => setTimeout(r, 350));
      const retryResp = await doPut(state.session.idToken);
      if (retryResp.ok) {
        scheduleLastSyncWrite(state, lastSync);
        return { ok: true };
      }
    } catch (_) {}

    console.error("[ts] Error de red al enviar:", err);
    return { ok: false, error: err.message || "Error de red" };
  }
}

async function hasOffscreenDocument() {
  if (chrome.runtime.getContexts) {
    const contexts = await chrome.runtime.getContexts({
      contextTypes: ["OFFSCREEN_DOCUMENT"],
      documentUrls: [chrome.runtime.getURL(OFFSCREEN_URL)]
    });
    return contexts.length > 0;
  }
  return false;
}

async function ensureOffscreenDocument() {
  if (await hasOffscreenDocument()) {
    return true;
  }
  if (creatingOffscreen) {
    await creatingOffscreen;
    return true;
  }
  creatingOffscreen = chrome.offscreen.createDocument({
    url: OFFSCREEN_URL,
    reasons: ["CLIPBOARD"],
    justification: "Mantener stream SSE en tiempo real con Firebase y escribir/leer portapapeles de Windows."
  });
  try {
    await creatingOffscreen;
  } finally {
    creatingOffscreen = null;
  }
  return true;
}

async function closeOffscreenDocument() {
  if (await hasOffscreenDocument()) {
    await chrome.offscreen.closeDocument();
  }
  updateBadge("OFF");
}

async function initOffscreenWithSession() {
  if (initPromise) {
    return initPromise;
  }
  initPromise = (async () => {
    const state = await getStoredState(true);
    if (!state.firebaseDbUrl || !state.firebaseApiKey || !state.session?.idToken || !state.session?.localId) {
      await closeOffscreenDocument();
      return false;
    }

    updateBadge("CONNECTING");
    await ensureOffscreenDocument();
    try {
      await chrome.runtime.sendMessage({
        target: "offscreen",
        action: "INIT",
        config: {
          firebaseDbUrl: state.firebaseDbUrl,
          firebaseApiKey: state.firebaseApiKey
        },
        session: state.session
      });
      return true;
    } catch (err) {
      console.warn("[ts] Error iniciando offscreen:", err);
      updateBadge("ERROR");
      return false;
    }
  })();

  try {
    return await initPromise;
  } finally {
    initPromise = null;
  }
}

async function ensureKeepAliveAlarm() {
  const existing = await chrome.alarms.get(KEEPALIVE_ALARM);
  if (!existing) {
    chrome.alarms.create(KEEPALIVE_ALARM, { periodInMinutes: 0.4 });
  }
}

chrome.runtime.onStartup.addListener(async () => {
  await ensureKeepAliveAlarm();
  await initOffscreenWithSession();
});

chrome.runtime.onInstalled.addListener(async () => {
  await ensureKeepAliveAlarm();
  await initOffscreenWithSession();
});

chrome.alarms.onAlarm.addListener(async (alarm) => {
  if (alarm.name !== KEEPALIVE_ALARM) return;

  const state = await getStoredState();
  if (!state.session?.idToken || !state.firebaseDbUrl || !state.firebaseApiKey) {
    updateBadge("OFF");
    return;
  }

  const hadDoc = await hasOffscreenDocument();
  if (!hadDoc) {
    await initOffscreenWithSession();
    return;
  }

  try {
    await chrome.runtime.sendMessage({
      target: "offscreen",
      action: "PING",
      config: {
        firebaseDbUrl: state.firebaseDbUrl,
        firebaseApiKey: state.firebaseApiKey
      },
      session: state.session
    });
  } catch (_) {
    await initOffscreenWithSession();
  }
});

async function readClipboardAndSend() {
  const state = await getStoredState();
  if (!state.session?.idToken || !state.firebaseDbUrl || !state.firebaseApiKey) {
    return { ok: false, error: "Sin sesión activa." };
  }

  if (!(await hasOffscreenDocument())) {
    await initOffscreenWithSession();
  }

  try {
    const readRes = await chrome.runtime.sendMessage({
      target: "offscreen",
      action: "READ_CLIPBOARD"
    });
    if (readRes?.ok && readRes.text) {
      return await sendTextDirect(readRes.text, true);
    }
    return { ok: false, error: readRes?.error || "No se pudo leer el portapapeles." };
  } catch (err) {
    return { ok: false, error: err.message || "Error leyendo portapapeles." };
  }
}

chrome.runtime.onConnect.addListener((port) => {
  if (port.name !== "offscreen-keepalive") return;
  port.onMessage.addListener(() => {});
});

async function sendSelectionFromActiveTab(tab) {
  let targetTab = tab;
  if (!targetTab?.id) {
    const [active] = await chrome.tabs.query({ active: true, lastFocusedWindow: true }).catch(() => []);
    targetTab = active;
  }

  const url = targetTab?.url || "";
  const isRestricted =
    url.startsWith("chrome://") ||
    url.startsWith("edge://") ||
    url.startsWith("devtools://") ||
    url.startsWith("chrome-extension://");

  if (targetTab?.id && !isRestricted) {
    try {
      const fastRes = await chrome.tabs.sendMessage(targetTab.id, {
        target: "content",
        action: "READ_SELECTION_FAST"
      });
      if (fastRes?.text && fastRes.text.trim()) {
        return await sendTextDirect(fastRes.text, true);
      }
    } catch (_) {}

    try {
      const results = await chrome.scripting.executeScript({
        target: { tabId: targetTab.id, allFrames: true },
        func: async () => {
          let el = document.activeElement;
          while (el && el.shadowRoot && el.shadowRoot.activeElement) {
            el = el.shadowRoot.activeElement;
          }
          if (el && (el.tagName === "INPUT" || el.tagName === "TEXTAREA")) {
            try {
              const s = el.selectionStart;
              const e = el.selectionEnd;
              if (typeof s === "number" && typeof e === "number" && e > s) {
                const txt = (el.value || "").slice(s, e);
                if (txt.trim()) return { text: txt, priority: 2 };
              }
            } catch (_) {}
          }

          try {
            const sel = window.getSelection()?.toString();
            if (sel && sel.trim()) return { text: sel, priority: 2 };
          } catch (_) {}

          if (document.hasFocus() && navigator.clipboard?.readText) {
            try {
              const clip = await navigator.clipboard.readText();
              if (clip && clip.trim()) return { text: clip, priority: 1 };
            } catch (_) {}
          }
          return null;
        }
      });

      const candidates = (results || [])
        .map((r) => r?.result)
        .filter((r) => r && r.text && r.text.trim())
        .sort((a, b) => (b.priority || 0) - (a.priority || 0));

      if (candidates.length > 0) {
        return await sendTextDirect(candidates[0].text, true);
      }
    } catch (err) {
      console.warn("[ts] Error leyendo selección de pestaña activa:", err);
    }
  }

  return await readClipboardAndSend();
}

chrome.commands.onCommand.addListener(async (command, tab) => {
  if (command === "send-selection-alt-v") {
    await sendSelectionFromActiveTab(tab);
  } else if (command === "send-windows-clipboard") {
    await readClipboardAndSend();
  }
});

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (!message || message.target !== "background") return false;

  (async () => {
    switch (message.action) {
      case "OFFSCREEN_READY": {
        if (!initPromise) {
          const state = await getStoredState();
          if (state.firebaseDbUrl && state.firebaseApiKey && state.session?.idToken && state.session?.localId) {
            chrome.runtime.sendMessage({
              target: "offscreen",
              action: "INIT",
              config: {
                firebaseDbUrl: state.firebaseDbUrl,
                firebaseApiKey: state.firebaseApiKey
              },
              session: state.session
            }).catch(() => {});
          }
        }
        sendResponse({ ok: true });
        break;
      }

      case "SESSION_UPDATED": {
        cachedState = null;
        await ensureKeepAliveAlarm();
        const started = await initOffscreenWithSession();
        sendResponse({ ok: started, status: currentStatus });
        break;
      }

      case "LOGOUT": {
        cachedState = null;
        await chrome.storage.local.remove(["session", "username", "lastSync"]);
        await closeOffscreenDocument();
        sendResponse({ ok: true });
        break;
      }

      case "GET_STATUS": {
        sendResponse({ status: currentStatus });
        break;
      }

      case "STATUS_CHANGED": {
        updateBadge(message.status || "OFF");
        if (message.lastSync) {
          const state = await getStoredState();
          state.lastSync = message.lastSync;
          await chrome.storage.local.set({ lastSync: message.lastSync });
        }
        sendResponse({ ok: true });
        break;
      }

      case "SAVE_SESSION": {
        if (message.session) {
          await saveSession(message.session);
        }
        sendResponse({ ok: true });
        break;
      }

      case "WEB_COPY": {
        const res = await sendTextDirect(message.text, Boolean(message.force));
        ensureKeepAliveAlarm();
        hasOffscreenDocument().then((has) => {
          if (!has) initOffscreenWithSession();
        });
        sendResponse(res);
        break;
      }

      case "FORCE_SEND_CLIPBOARD": {
        const res = await readClipboardAndSend();
        sendResponse(res);
        break;
      }

      default:
        sendResponse({ ok: false });
    }
  })();

  return true;
});
