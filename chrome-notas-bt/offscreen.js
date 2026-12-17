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
    console.warn("[notas-offscreen] execCommand copy fallo:", e);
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

  return { ok: false, error: "No se pudo leer el portapapeles." };
}

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (!message || message.target !== "offscreen") return false;

  (async () => {
    switch (message.action) {
      case "WRITE_CLIPBOARD": {
        const ok = await writeToWindowsClipboard(message.text || "");
        sendResponse({ ok });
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
