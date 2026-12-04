importScripts("config.js");

const OFFSCREEN_URL = "offscreen.html";
const KEEPALIVE_ALARM = "ts-keep-alive";

let creatingOffscreen = null;
let currentStatus = "OFF"; // "ON" | "CONNECTING" | "ERROR" | "OFF"

// Actualizar indicador visual (badge) del ícono de la extensión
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

async function getStoredState() {
  const data = await chrome.storage.local.get([
    "supabaseUrl",
    "supabaseAnonKey",
    "session",
    "username",
    "lastSync"
  ]);
  return {
    supabaseUrl: (data.supabaseUrl || TS_CONFIG.DEFAULT_SUPABASE_URL || "").trim(),
    supabaseAnonKey: (data.supabaseAnonKey || TS_CONFIG.DEFAULT_SUPABASE_ANON_KEY || "").trim(),
    session: data.session || null,
    username: data.username || "",
    lastSync: data.lastSync || null
  };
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
    justification: "Mantener conexión WebSocket Realtime con Supabase y sincronizar el portapapeles de Windows en segundo plano."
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
  const state = await getStoredState();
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

// Atajo global (Ctrl+Shift+1 por defecto)
chrome.commands.onCommand.addListener(async (command) => {
  if (command !== "send-windows-clipboard") return;

  const ok = await initOffscreenIfNeeded();
  if (!ok) {
    updateBadge("ERROR");
    return;
  }

  chrome.runtime.sendMessage({
    target: "offscreen",
    action: "READ_AND_SEND_CLIPBOARD"
  }).catch(() => {});
});

async function initOffscreenIfNeeded() {
  const state = await getStoredState();
  if (!state.session?.access_token || !state.supabaseUrl || !state.supabaseAnonKey) {
    return false;
  }
  if (!(await hasOffscreenDocument())) {
    return await initOffscreenWithSession();
  }
  return true;
}

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (!message || message.target !== "background") return false;

  (async () => {
    switch (message.action) {
      case "OFFSCREEN_READY": {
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
        sendResponse({ ok: true });
        break;
      }

      case "SESSION_UPDATED": {
        await ensureKeepAliveAlarm();
        const started = await initOffscreenWithSession();
        sendResponse({ ok: started, status: currentStatus });
        break;
      }

      case "LOGOUT": {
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
          await chrome.storage.local.set({ lastSync: message.lastSync });
        }
        sendResponse({ ok: true });
        break;
      }

      case "SAVE_SESSION": {
        if (message.session) {
          await chrome.storage.local.set({ session: message.session });
        }
        sendResponse({ ok: true });
        break;
      }

      case "WEB_COPY": {
        if (!message.text || !message.text.trim()) {
          sendResponse({ ok: false });
          break;
        }
        const ok = await initOffscreenIfNeeded();
        if (ok) {
          chrome.runtime.sendMessage({
            target: "offscreen",
            action: "SEND_TEXT",
            text: message.text
          }).catch(() => {});
        }
        sendResponse({ ok });
        break;
      }

      case "FORCE_SEND_CLIPBOARD": {
        const ok = await initOffscreenIfNeeded();
        if (!ok) {
          sendResponse({ ok: false, error: "Sin sesión activa." });
          break;
        }
        const res = await chrome.runtime.sendMessage({
          target: "offscreen",
          action: "READ_AND_SEND_CLIPBOARD"
        });
        sendResponse(res || { ok: true });
        break;
      }

      default:
        sendResponse({ ok: false });
    }
  })();

  return true;
});
