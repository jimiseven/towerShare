importScripts("config.js");

const OFFSCREEN_URL = "offscreen.html";
const KEEPALIVE_ALARM = "ts-keep-alive";

let creatingOffscreen = null;
let initPromise = null;
let cachedState = null;
let currentStatus = "OFF"; // "ON" | "CONNECTING" | "ERROR" | "OFF"
let flashTimer = null;

// Variables para evitar doble envío en <250ms pero permitir reenviar intencionalmente después
let lastSentText = "";
let lastSentAt = 0;

function updateBadge(status) {
  currentStatus = status;
  if (flashTimer) return; // Esperar a que termine el destello "✓"
  applyBadgeForStatus(status);
}

function applyBadgeForStatus(status) {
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

function flashSentBadge(ok) {
  if (flashTimer) {
    clearTimeout(flashTimer);
    flashTimer = null;
  }
  chrome.action.setBadgeText({ text: ok ? "✓" : "!" });
  chrome.action.setBadgeBackgroundColor({ color: ok ? "#2563eb" : "#ef4444" });
  flashTimer = setTimeout(() => {
    flashTimer = null;
    applyBadgeForStatus(currentStatus);
  }, 1100);
}

async function getStoredState(forceReload = false) {
  if (cachedState && !forceReload) {
    return cachedState;
  }
  const data = await chrome.storage.local.get([
    "supabaseUrl",
    "supabaseAnonKey",
    "session",
    "username",
    "lastSync"
  ]);
  cachedState = {
    supabaseUrl: (data.supabaseUrl || TS_CONFIG.DEFAULT_SUPABASE_URL || "").trim().replace(/\/+$/, ""),
    supabaseAnonKey: (data.supabaseAnonKey || TS_CONFIG.DEFAULT_SUPABASE_ANON_KEY || "").trim(),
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
 * Refresca el access_token directamente vía REST si expiró.
 */
async function refreshAccessToken(state) {
  if (!state?.session?.refresh_token || !state.supabaseUrl || !state.supabaseAnonKey) {
    return null;
  }
  const res = await fetch(`${state.supabaseUrl}/auth/v1/token?grant_type=refresh_token`, {
    method: "POST",
    headers: {
      "apikey": state.supabaseAnonKey,
      "Content-Type": "application/json"
    },
    body: JSON.stringify({ refresh_token: state.session.refresh_token }),
    keepalive: true
  });
  if (!res.ok) {
    return null;
  }
  const newSession = await res.json();
  if (!newSession?.access_token) return null;

  await saveSession(newSession);
  // Sincronizar nuevo token con offscreen si está abierto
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
 * Envío DIRECTO vía REST desde el Service Worker:
 * 0 ms de dependencia con offscreen.js o estado de WebSocket.
 */
async function sendTextDirect(text, allowRapidDuplicate = false) {
  const clean = typeof text === "string" ? text : "";
  if (!clean.trim()) {
    return { ok: false, error: "Texto vacío." };
  }

  const now = Date.now();
  if (!allowRapidDuplicate && clean === lastSentText && now - lastSentAt < 250) {
    return { ok: true, skipped: true };
  }

  let state = await getStoredState();
  if (!state.supabaseUrl || !state.supabaseAnonKey || !state.session?.access_token) {
    state = await getStoredState(true);
  }
  if (!state.supabaseUrl || !state.supabaseAnonKey || !state.session?.access_token || !state.session?.user?.id) {
    return { ok: false, error: "Sin sesión activa." };
  }

  // Refresco preventivo si el token expira en <60s
  const expiresAtSec = state.session.expires_at || 0;
  if (expiresAtSec > 0 && expiresAtSec - Math.floor(now / 1000) < 60) {
    const refreshed = await refreshAccessToken(state);
    if (refreshed) {
      state = await getStoredState();
    }
  }

  lastSentText = clean;
  lastSentAt = now;
  const nowIso = new Date().toISOString();

  const doUpsert = async (accessToken) => {
    return await fetch(`${state.supabaseUrl}/rest/v1/clipboard_sync?on_conflict=user_id`, {
      method: "POST",
      headers: {
        "apikey": state.supabaseAnonKey,
        "Authorization": `Bearer ${accessToken}`,
        "Content-Type": "application/json",
        "Prefer": "resolution=merge-duplicates,return=minimal"
      },
      body: JSON.stringify({
        user_id: state.session.user.id,
        content: clean,
        source_device: "chrome",
        updated_at: nowIso
      }),
      keepalive: true
    });
  };

  try {
    let resp = await doUpsert(state.session.access_token);

    // Si expiró el token, refrescar y reintentar de inmediato
    if (resp.status === 401 || resp.status === 403) {
      const refreshed = await refreshAccessToken(state);
      if (refreshed?.access_token) {
        resp = await doUpsert(refreshed.access_token);
      }
    }

    // Reintento breve si hubo un fallo transitorio de red o 5xx
    if (!resp.ok && resp.status >= 500) {
      await new Promise((r) => setTimeout(r, 400));
      resp = await doUpsert(state.session.access_token);
    }

    if (!resp.ok) {
      const errText = await resp.text().catch(() => "");
      console.error("[ts] Error upsert REST:", resp.status, errText);
      flashSentBadge(false);
      return { ok: false, error: `HTTP ${resp.status}` };
    }

    const lastSync = {
      direction: "ENVIADO",
      preview: clean.slice(0, 60),
      at: nowIso
    };
    state.lastSync = lastSync;
    await chrome.storage.local.set({ lastSync });
    flashSentBadge(true);
    return { ok: true };
  } catch (err) {
    // Último reintento por micro-corte de red
    try {
      await new Promise((r) => setTimeout(r, 450));
      const retryResp = await doUpsert(state.session.access_token);
      if (retryResp.ok) {
        const lastSync = { direction: "ENVIADO", preview: clean.slice(0, 60), at: nowIso };
        state.lastSync = lastSync;
        await chrome.storage.local.set({ lastSync });
        flashSentBadge(true);
        return { ok: true };
      }
    } catch (_) {}

    console.error("[ts] Error de red al enviar:", err);
    flashSentBadge(false);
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
    reasons: ["CLIPBOARD", "WORKERS"],
    justification: "Mantener conexión WebSocket Realtime con Supabase y escribir/leer portapapeles de Windows."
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
    if (!state.supabaseUrl || !state.supabaseAnonKey || !state.session?.access_token) {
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
          supabaseUrl: state.supabaseUrl,
          supabaseAnonKey: state.supabaseAnonKey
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
  if (!state.session?.access_token || !state.supabaseUrl || !state.supabaseAnonKey) {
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
        supabaseUrl: state.supabaseUrl,
        supabaseAnonKey: state.supabaseAnonKey
      },
      session: state.session
    });
  } catch (_) {
    await initOffscreenWithSession();
  }
});

async function readClipboardAndSend() {
  const state = await getStoredState();
  if (!state.session?.access_token || !state.supabaseUrl || !state.supabaseAnonKey) {
    flashSentBadge(false);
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
    flashSentBadge(false);
    return { ok: false, error: readRes?.error || "No se pudo leer el portapapeles." };
  } catch (err) {
    flashSentBadge(false);
    return { ok: false, error: err.message || "Error leyendo portapapeles." };
  }
}

// Atajo global (Ctrl+Shift+1 por defecto)
chrome.commands.onCommand.addListener(async (command) => {
  if (command !== "send-windows-clipboard") return;
  await readClipboardAndSend();
});

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (!message || message.target !== "background") return false;

  (async () => {
    switch (message.action) {
      case "OFFSCREEN_READY": {
        // Solo responder con INIT si no hay un initOffscreenWithSession() en progreso
        if (!initPromise) {
          const state = await getStoredState();
          if (state.supabaseUrl && state.supabaseAnonKey && state.session?.access_token) {
            chrome.runtime.sendMessage({
              target: "offscreen",
              action: "INIT",
              config: {
                supabaseUrl: state.supabaseUrl,
                supabaseAnonKey: state.supabaseAnonKey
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
        // Envío directo e inmediato vía REST (~80-150 ms) sin esperar a offscreen
        const res = await sendTextDirect(message.text, Boolean(message.force));
        // Asegurar en segundo plano que offscreen siga vivo para recibir desde Android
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
