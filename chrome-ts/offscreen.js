let supabaseClient = null;
let realtimeChannel = null;
let currentUserId = null;
let currentConfigKey = null;
let lastWrittenText = "";
let lastSentText = "";
let reconnectTimer = null;
let isSubscribed = false;

function notifyBackground(action, payload = {}) {
  chrome.runtime.sendMessage({
    target: "background",
    action,
    ...payload
  }).catch(() => {});
}

function writeToWindowsClipboard(text) {
  const helper = document.getElementById("clip-helper");
  if (!helper) return false;
  helper.value = text;
  helper.focus();
  helper.select();
  let copied = false;
  try {
    copied = document.execCommand("copy");
  } catch (e) {
    console.warn("[ts-offscreen] execCommand copy fallo:", e);
  }
  return copied;
}

function readWindowsClipboard() {
  const helper = document.getElementById("clip-helper");
  if (!helper) return "";
  helper.value = "";
  helper.focus();
  let pasted = false;
  try {
    pasted = document.execCommand("paste");
  } catch (e) {
    console.warn("[ts-offscreen] execCommand paste fallo:", e);
  }
  return pasted ? helper.value : "";
}

async function sendTextToSupabase(text, allowDuplicateSend = false) {
  if (!supabaseClient || !currentUserId) {
    return { ok: false, error: "Cliente Supabase no inicializado." };
  }
  const clean = text ?? "";
  if (!clean.trim()) {
    return { ok: false, error: "El portapapeles está vacío." };
  }
  if (!allowDuplicateSend && clean === lastSentText) {
    return { ok: true, skipped: true };
  }
  // Evitar eco si el texto coincide exactamente con lo último recibido desde Android
  if (!allowDuplicateSend && clean === lastWrittenText) {
    return { ok: true, skipped: true };
  }

  lastSentText = clean;
  const nowIso = new Date().toISOString();

  const { error } = await supabaseClient
    .from("clipboard_sync")
    .upsert(
      {
        user_id: currentUserId,
        content: clean,
        source_device: "chrome",
        updated_at: nowIso
      },
      { onConflict: "user_id" }
    );

  if (error) {
    console.error("[ts-offscreen] Error en upsert:", error);
    return { ok: false, error: error.message };
  }

  notifyBackground("STATUS_CHANGED", {
    status: isSubscribed ? "ON" : "CONNECTING",
    lastSync: {
      direction: "ENVIADO",
      preview: clean.slice(0, 60),
      at: nowIso
    }
  });

  return { ok: true };
}

function scheduleReconnect(config, session) {
  if (reconnectTimer) return;
  reconnectTimer = setTimeout(async () => {
    reconnectTimer = null;
    if (currentUserId && config && session) {
      await subscribeRealtime(config, session);
    }
  }, 3000);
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
    .channel(`clipboard-sync-${currentUserId}`)
    .on(
      "postgres_changes",
      {
        event: "*",
        schema: "public",
        table: "clipboard_sync",
        filter: `user_id=eq.${currentUserId}`
      },
      (payload) => {
        const record = payload.new;
        if (!record || record.source_device === "chrome") return;
        if (!record.content || record.content === lastWrittenText) return;

        lastWrittenText = record.content;
        const ok = writeToWindowsClipboard(record.content);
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
  if (!config?.supabaseUrl || !config?.supabaseAnonKey || !session?.access_token) {
    notifyBackground("STATUS_CHANGED", { status: "OFF" });
    return;
  }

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

      case "PING": {
        if (!supabaseClient || !currentUserId) {
          await initClient(message.config, message.session);
        } else if (!isSubscribed) {
          await subscribeRealtime(message.config, message.session);
        }
        sendResponse({ ok: true, subscribed: isSubscribed });
        break;
      }

      case "SEND_TEXT": {
        const res = await sendTextToSupabase(message.text, false);
        sendResponse(res);
        break;
      }

      case "READ_AND_SEND_CLIPBOARD": {
        const text = readWindowsClipboard();
        const res = await sendTextToSupabase(text, true);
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
