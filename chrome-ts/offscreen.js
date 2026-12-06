let supabaseClient = null;
let realtimeChannel = null;
let currentUserId = null;
let currentConfigKey = null;
let lastConfig = null;
let lastSession = null;
let lastWrittenText = "";
let lastProcessedEpochMs = 0;
let reconnectTimer = null;
let isSubscribed = false;
let initInProgress = false;
let keepAlivePort = null;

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
  // Intentar primero con Clipboard API moderna
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch (_) {}

  // Respaldo con textarea oculto + execCommand('copy')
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
  // 1. Clipboard API moderna (requiere permiso clipboardRead y offscreen reason CLIPBOARD)
  try {
    if (navigator.clipboard && typeof navigator.clipboard.readText === "function") {
      const text = await navigator.clipboard.readText();
      if (typeof text === "string" && text.length > 0) {
        return { ok: true, text };
      }
    }
  } catch (_) {}

  // 2. Respaldo con textarea + execCommand('paste')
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

function isSocketHealthy() {
  const socketConnected = Boolean(supabaseClient?.realtime?.isConnected?.());
  const channelJoined = realtimeChannel?.state === "joined";
  return Boolean(realtimeChannel && isSubscribed && socketConnected && channelJoined);
}

function scheduleReconnect(config, session) {
  if (reconnectTimer) return;
  reconnectTimer = setTimeout(async () => {
    reconnectTimer = null;
    if (currentUserId && (config || lastConfig) && (session || lastSession)) {
      await subscribeRealtime(config || lastConfig, session || lastSession);
    }
  }, 2000);
}

window.addEventListener("online", () => {
  if (currentUserId && lastConfig && lastSession && !isSocketHealthy()) {
    subscribeRealtime(lastConfig, lastSession);
  }
});

async function handleIncomingRecord(record) {
  if (!record || record.source_device === "chrome") return;
  if (!record.content) return;

  const parsedMs = record.updated_at ? Date.parse(record.updated_at) : NaN;
  if (!Number.isNaN(parsedMs)) {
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
  if (!supabaseClient || !currentUserId) return;

  if (realtimeChannel) {
    try {
      await supabaseClient.removeChannel(realtimeChannel);
    } catch (_) {}
    realtimeChannel = null;
  }

  isSubscribed = false;
  notifyBackground("STATUS_CHANGED", { status: "CONNECTING" });

  realtimeChannel = supabaseClient
    .channel(`clipboard-sync-${currentUserId}`, {
      config: {
        broadcast: {
          self: false,
          ack: false
        }
      }
    })
    .on(
      "broadcast",
      { event: "clip" },
      async (msg) => {
        await handleIncomingRecord(msg?.payload);
      }
    )
    .on(
      "postgres_changes",
      {
        event: "*",
        schema: "public",
        table: "clipboard_sync",
        filter: `user_id=eq.${currentUserId}`
      },
      async (payload) => {
        await handleIncomingRecord(payload?.new);
      }
    )
    .subscribe((status) => {
      if (status === "SUBSCRIBED") {
        isSubscribed = true;
        notifyBackground("STATUS_CHANGED", { status: "ON" });
      } else if (status === "CHANNEL_ERROR" || status === "TIMED_OUT" || status === "CLOSED") {
        isSubscribed = false;
        notifyBackground("STATUS_CHANGED", { status: "ERROR" });
        scheduleReconnect(config, session);
      }
    });
}

async function initClient(config, session) {
  if (initInProgress) return;
  initInProgress = true;
  try {
    if (!config?.supabaseUrl || !config?.supabaseAnonKey || !session?.access_token) {
      notifyBackground("STATUS_CHANGED", { status: "OFF" });
      return;
    }

    lastConfig = config;
    lastSession = session;

    const configKey = `${config.supabaseUrl}|${config.supabaseAnonKey}`;
    if (!supabaseClient || currentConfigKey !== configKey) {
      currentConfigKey = configKey;
      supabaseClient = window.supabase.createClient(config.supabaseUrl, config.supabaseAnonKey, {
        auth: {
          persistSession: false,
          autoRefreshToken: true,
          detectSessionInUrl: false
        }
      });

      supabaseClient.auth.onAuthStateChange((event, updatedSession) => {
        if ((event === "TOKEN_REFRESHED" || event === "SIGNED_IN") && updatedSession) {
          lastSession = updatedSession;
          currentUserId = updatedSession.user?.id || currentUserId;
          notifyBackground("SAVE_SESSION", { session: updatedSession });
        }
      });
    }

    const { data, error } = await supabaseClient.auth.setSession({
      access_token: session.access_token,
      refresh_token: session.refresh_token
    });

    if (error || !data?.session?.user) {
      console.error("[ts-offscreen] Sesión inválida o expirada:", error);
      notifyBackground("STATUS_CHANGED", { status: "ERROR" });
      return;
    }

    currentUserId = data.session.user.id;
    if (data.session.access_token !== session.access_token) {
      notifyBackground("SAVE_SESSION", { session: data.session });
    }

    await subscribeRealtime(config, data.session);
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
        if (supabaseClient && message.session?.access_token) {
          lastSession = message.session;
          await supabaseClient.auth.setSession({
            access_token: message.session.access_token,
            refresh_token: message.session.refresh_token
          }).catch(() => {});
        }
        sendResponse({ ok: true });
        break;
      }

      case "PING": {
        if (!supabaseClient || !currentUserId) {
          await initClient(message.config, message.session);
        } else if (!isSocketHealthy()) {
          isSubscribed = false;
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

      case "SEND_BROADCAST": {
        let sent = false;
        if (isSocketHealthy() && message.payload) {
          try {
            realtimeChannel.send({
              type: "broadcast",
              event: "clip",
              payload: message.payload
            });
            sent = true;
          } catch (_) {
            isSubscribed = false;
          }
        } else if (supabaseClient && currentUserId && !initInProgress) {
          isSubscribed = false;
          scheduleReconnect(lastConfig, lastSession);
        }
        sendResponse({ ok: sent });
        break;
      }

      default:
        sendResponse({ ok: false });
    }
  })();

  return true;
});

notifyBackground("OFFSCREEN_READY");
