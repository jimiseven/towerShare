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
  // Filtrar solo dobles disparos de la misma pulsación (<180ms)
  if (clean === lastSentText && now - lastSentAt < (allowRapidDuplicate ? 150 : 250)) {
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
  const payload = {
    content: clean,
    source_device: "chrome",
    updated_at: nowIso
  };

  // Vía rápida 1: Broadcast en RAM por WebSocket ya conectado (~1ms local)
  let wsBroadcastOk = false;
  try {
    const wsRes = await chrome.runtime.sendMessage({
      target: "offscreen",
      action: "SEND_BROADCAST",
      payload
    });
    wsBroadcastOk = Boolean(wsRes?.ok);
  } catch (_) {}

  const doRestBroadcast = async (accessToken) => {
    return await fetch(`${state.supabaseUrl}/realtime/v1/api/broadcast`, {
      method: "POST",
      headers: {
        "apikey": state.supabaseAnonKey,
        "Authorization": `Bearer ${accessToken}`,
        "Content-Type": "application/json"
      },
      body: JSON.stringify({
        messages: [
          {
            topic: `clipboard-sync-${state.session.user.id}`,
            event: "clip",
            payload
          }
        ]
      }),
      keepalive: true
    });
  };

  // Vía 2 (en paralelo): Persistencia REST en PostgreSQL con el mismo updated_at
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

  const runUpsertWithRetry = async () => {
    let resp = await doUpsert(state.session.access_token);
    if (resp.status === 401 || resp.status === 403) {
      const refreshed = await refreshAccessToken(state);
      if (refreshed?.access_token) {
        resp = await doUpsert(refreshed.access_token);
      }
    }
    if (!resp.ok && resp.status >= 500) {
      await new Promise((r) => setTimeout(r, 350));
      resp = await doUpsert(state.session.access_token);
    }
    return resp;
  };

  const lastSync = {
    direction: "ENVIADO",
    preview: clean.slice(0, 60),
    at: nowIso
  };

  // Si ya salió por el WebSocket caliente, persistir en segundo plano sin bloquear
  if (wsBroadcastOk) {
    scheduleLastSyncWrite(state, lastSync);
    runUpsertWithRetry().catch((e) => console.warn("[ts] Error upsert background:", e));
    return { ok: true };
  }

  // Si offscreen no estaba suscrito, lanzar REST Broadcast + UPSERT en paralelo
  try {
    const restBroadcastPromise = doRestBroadcast(state.session.access_token).catch(() => null);
    let resp = await runUpsertWithRetry();
    const bResp = await restBroadcastPromise;

    if (resp.ok || bResp?.ok) {
      scheduleLastSyncWrite(state, lastSync);
      return { ok: true };
    }

    const errText = await resp.text().catch(() => "");
    console.error("[ts] Error upsert REST:", resp.status, errText);
    return { ok: false, error: `HTTP ${resp.status}` };
  } catch (err) {
    try {
      await new Promise((r) => setTimeout(r, 400));
      const retryResp = await doUpsert(state.session.access_token);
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

// Puerto persistente desde offscreen para mantener el Service Worker caliente en RAM
chrome.runtime.onConnect.addListener((port) => {
  if (port.name !== "offscreen-keepalive") return;
  port.onMessage.addListener(() => {
    // El mensaje reinicia el temporizador de inactividad de 30s en MV3
  });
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
    // Ruta ultra-rápida (<1ms): consultar directo al content script residente sin reinyectar scripts
    try {
      const fastRes = await chrome.tabs.sendMessage(targetTab.id, {
        target: "content",
        action: "READ_SELECTION_FAST"
      });
      if (fastRes?.text && fastRes.text.trim()) {
        return await sendTextDirect(fastRes.text, true);
      }
    } catch (_) {
      // Tab abierta antes de recargar la extensión: usar scripting.executeScript como respaldo
    }

    try {
      const results = await chrome.scripting.executeScript({
        target: { tabId: targetTab.id, allFrames: true },
        func: async () => {
          // 1. Selección en input / textarea / Shadow DOM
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

          // 2. Selección normal en el documento
          try {
            const sel = window.getSelection()?.toString();
            if (sel && sel.trim()) return { text: sel, priority: 2 };
          } catch (_) {}

          // 3. Respaldo: portapapeles si el documento tiene foco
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

  // Último respaldo: leer portapapeles desde offscreen
  return await readClipboardAndSend();
}

// Atajos de teclado (Alt+V en Chrome y Ctrl+Shift+1 global)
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
