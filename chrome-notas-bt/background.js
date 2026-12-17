const NOTAS_PAGE = "notas.html";
const OFFSCREEN_URL = "offscreen.html";
const RECONNECT_ALARM = "notas-reconnect-wake";
const OFFSCREEN_IDLE_MS = 60000;

let creatingOffscreen = null;
let offscreenIdleTimer = null;
let lastSentText = "";
let lastSentAt = 0;

async function ensureReconnectAlarm() {
  const existing = await chrome.alarms.get(RECONNECT_ALARM);
  if (!existing) {
    chrome.alarms.create(RECONNECT_ALARM, { periodInMinutes: 0.5 });
  }
}

async function clearReconnectAlarm() {
  await chrome.alarms.clear(RECONNECT_ALARM).catch(() => {});
}

chrome.runtime.onInstalled.addListener(() => {
  clearReconnectAlarm();
});

chrome.runtime.onStartup.addListener(() => {
  clearReconnectAlarm();
});

chrome.alarms.onAlarm.addListener(async (alarm) => {
  if (alarm.name !== RECONNECT_ALARM) return;
  const notasTab = await findNotasTab();
  if (!notasTab?.id) return;
  chrome.tabs.sendMessage(notasTab.id, {
    target: "notas",
    action: "RETRY_RECONNECT_IF_WANTED"
  }).catch(() => {});
});

function updateBadge(status) {
  if (status === "ON") {
    chrome.action.setBadgeText({ text: "•" });
    chrome.action.setBadgeBackgroundColor({ color: "#22c55e" });
  } else if (status === "CONNECTING" || status === "RECONNECTING") {
    chrome.action.setBadgeText({ text: "•" });
    chrome.action.setBadgeBackgroundColor({ color: "#f59e0b" });
  } else if (status === "ERROR") {
    chrome.action.setBadgeText({ text: "!" });
    chrome.action.setBadgeBackgroundColor({ color: "#ef4444" });
  } else {
    chrome.action.setBadgeText({ text: "" });
  }
}

// -------------------- Pestaña fijada "Notas" --------------------
async function findNotasTab() {
  const url = chrome.runtime.getURL(NOTAS_PAGE);
  const tabs = await chrome.tabs.query({ url }).catch(() => []);
  return tabs[0] || null;
}

async function openOrFocusNotasTab() {
  const existing = await findNotasTab();
  if (existing?.id) {
    await chrome.tabs.update(existing.id, { active: true, pinned: true }).catch(() => {});
    if (existing.windowId) {
      await chrome.windows.update(existing.windowId, { focused: true }).catch(() => {});
    }
    return existing;
  }
  return await chrome.tabs.create({
    url: chrome.runtime.getURL(NOTAS_PAGE),
    pinned: true,
    active: true
  });
}

chrome.action.onClicked.addListener(async () => {
  await openOrFocusNotasTab();
});

chrome.tabs.onRemoved.addListener(async (closedTabId) => {
  const url = chrome.runtime.getURL(NOTAS_PAGE);
  const tabs = await chrome.tabs.query({ url }).catch(() => []);
  const remaining = tabs.filter((t) => t.id !== closedTabId);
  if (remaining.length === 0) {
    updateBadge("OFF");
    await clearReconnectAlarm();
    await closeOffscreenDocument();
  }
});

// -------------------- Offscreen Document (Portapapeles global con cierre inactivo) --------------------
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

async function closeOffscreenDocument() {
  if (offscreenIdleTimer) {
    clearTimeout(offscreenIdleTimer);
    offscreenIdleTimer = null;
  }
  if (await hasOffscreenDocument()) {
    await chrome.offscreen.closeDocument().catch(() => {});
  }
}

function touchOffscreenActivity() {
  if (offscreenIdleTimer) clearTimeout(offscreenIdleTimer);
  offscreenIdleTimer = setTimeout(() => {
    offscreenIdleTimer = null;
    closeOffscreenDocument();
  }, OFFSCREEN_IDLE_MS);
}

async function ensureOffscreenDocument() {
  touchOffscreenActivity();
  if (await hasOffscreenDocument()) return true;
  if (creatingOffscreen) {
    await creatingOffscreen;
    return true;
  }
  creatingOffscreen = chrome.offscreen.createDocument({
    url: OFFSCREEN_URL,
    reasons: ["CLIPBOARD"],
    justification: "Leer y escribir el portapapeles de Windows en segundo plano para Notas."
  });
  try {
    await creatingOffscreen;
  } finally {
    creatingOffscreen = null;
  }
  return true;
}

async function writeClipboardViaOffscreen(text) {
  await ensureOffscreenDocument();
  return await chrome.runtime.sendMessage({
    target: "offscreen",
    action: "WRITE_CLIPBOARD",
    text
  }).catch(() => ({ ok: false }));
}

async function dispatchTextToBluetooth(text, force = false) {
  const clean = typeof text === "string" ? text : "";
  if (!clean.trim()) return { ok: false, error: "Texto vacío." };

  const now = Date.now();
  if (clean === lastSentText && now - lastSentAt < (force ? 150 : 250)) {
    return { ok: true, skipped: true };
  }

  const notasTab = await findNotasTab();
  if (!notasTab?.id) {
    return { ok: false, error: "Abre primero la pestaña Notas." };
  }

  lastSentText = clean;
  lastSentAt = now;

  try {
    return await chrome.tabs.sendMessage(notasTab.id, {
      target: "notas",
      action: "BT_SEND_TEXT",
      text: clean,
      force
    });
  } catch (err) {
    return { ok: false, error: err?.message || "No se pudo comunicar con Notas." };
  }
}

async function readClipboardAndSend() {
  await ensureOffscreenDocument();
  try {
    const readRes = await chrome.runtime.sendMessage({
      target: "offscreen",
      action: "READ_CLIPBOARD"
    });
    if (readRes?.ok && readRes.text) {
      return await dispatchTextToBluetooth(readRes.text, true);
    }
    return { ok: false, error: readRes?.error || "Portapapeles vacío." };
  } catch (err) {
    return { ok: false, error: err?.message || "Error leyendo portapapeles." };
  }
}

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
    // Nivel A (0% impacto web): inyección bajo demanda únicamente al pulsar Alt+V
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
        return await dispatchTextToBluetooth(candidates[0].text, true);
      }
    } catch (_) {}
  }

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
      case "FORCE_SEND_CLIPBOARD": {
        const res = await readClipboardAndSend();
        sendResponse(res);
        break;
      }

      case "WRITE_CLIPBOARD": {
        const res = await writeClipboardViaOffscreen(message.text || "");
        sendResponse(res);
        break;
      }

      case "BT_STATUS": {
        const status = message.status || "OFF";
        updateBadge(status);
        if (status === "RECONNECTING") {
          await ensureReconnectAlarm();
        } else {
          await clearReconnectAlarm();
        }
        sendResponse({ ok: true });
        break;
      }

      default:
        sendResponse({ ok: false });
    }
  })();

  return true;
});
