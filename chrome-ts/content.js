// Content script en mundo ISOLATED (todas las pestañas e iframes):
// 1. Atajo Alt + V: envía inmediatamente el texto seleccionado (sin necesidad de Ctrl+C) o el portapapeles.
// 2. Copia automática: captura Ctrl+C, Ctrl+X, menú Copiar, inputs/textareas y botones "Copiar".
(() => {
  if (window.__tsContentInstalled) return;
  window.__tsContentInstalled = true;

  const HOOK_EVENT = "__ts_clipboard_copied__";
  let lastDispatchedText = "";
  let lastDispatchedAt = 0;

  function sendToBackground(text, force = false) {
    if (typeof text !== "string" || text.trim().length === 0) return;
    const now = Date.now();
    // Evitar doble disparo en la misma pulsación (<200ms)
    if (text === lastDispatchedText && now - lastDispatchedAt < 200) {
      return;
    }
    lastDispatchedText = text;
    lastDispatchedAt = now;

    try {
      chrome.runtime.sendMessage({
        target: "background",
        action: "WEB_COPY",
        text,
        force
      }).catch(() => {});
    } catch (_) {
      // Contexto invalidado tras recargar la extensión
    }
  }

  function readActiveInputSelection() {
    let el = document.activeElement;
    while (el && el.shadowRoot && el.shadowRoot.activeElement) {
      el = el.shadowRoot.activeElement;
    }
    if (!el) return "";

    const tag = el.tagName ? el.tagName.toUpperCase() : "";
    if (tag === "INPUT" || tag === "TEXTAREA") {
      try {
        const start = el.selectionStart;
        const end = el.selectionEnd;
        if (typeof start === "number" && typeof end === "number" && end > start) {
          return (el.value || "").slice(start, end);
        }
      } catch (_) {}
    }
    return "";
  }

  function readCurrentSelection() {
    const fromInput = readActiveInputSelection();
    if (fromInput && fromInput.trim().length > 0) {
      return fromInput;
    }
    try {
      const fromSelection = window.getSelection()?.toString();
      if (fromSelection && fromSelection.trim().length > 0) {
        return fromSelection;
      }
    } catch (_) {}
    return "";
  }

  function extractCopiedText(event) {
    try {
      const fromClipData = event?.clipboardData?.getData("text/plain");
      if (fromClipData && fromClipData.trim().length > 0) {
        return fromClipData;
      }
    } catch (_) {}

    return readCurrentSelection();
  }

  function handleCopyOrCut(event) {
    const immediate = extractCopiedText(event);
    if (immediate) {
      sendToBackground(immediate);
      return;
    }

    setTimeout(() => {
      const delayed = extractCopiedText(event);
      if (delayed) {
        sendToBackground(delayed);
      } else {
        try {
          if (document.hasFocus() && navigator.clipboard && navigator.clipboard.readText) {
            navigator.clipboard.readText().then((clipText) => {
              if (clipText && clipText.trim().length > 0) {
                sendToBackground(clipText);
              }
            }).catch(() => {});
          }
        } catch (_) {}
      }
    }, 15);
  }

  // Atajo directo Alt + V: toma el texto seleccionado al instante y lo envía a Android
  function handleKeyDown(event) {
    if (!event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
    const isV = event.code === "KeyV" || (event.key && event.key.toLowerCase() === "v");
    if (!isV) return;

    const selected = readCurrentSelection();
    if (selected) {
      event.preventDefault();
      event.stopPropagation();
      sendToBackground(selected, true);
      return;
    }

    // Si este frame no tiene selección pero tiene foco, intentar leer el portapapeles de la pestaña
    if (document.hasFocus()) {
      event.preventDefault();
      event.stopPropagation();
      try {
        if (navigator.clipboard && navigator.clipboard.readText) {
          navigator.clipboard.readText().then((clipText) => {
            if (clipText && clipText.trim().length > 0) {
              sendToBackground(clipText, true);
            } else {
              chrome.runtime.sendMessage({ target: "background", action: "FORCE_SEND_CLIPBOARD" }).catch(() => {});
            }
          }).catch(() => {
            chrome.runtime.sendMessage({ target: "background", action: "FORCE_SEND_CLIPBOARD" }).catch(() => {});
          });
          return;
        }
      } catch (_) {}
      chrome.runtime.sendMessage({ target: "background", action: "FORCE_SEND_CLIPBOARD" }).catch(() => {});
    }
  }

  document.addEventListener("copy", handleCopyOrCut, true);
  document.addEventListener("cut", handleCopyOrCut, true);
  window.addEventListener("keydown", handleKeyDown, true);

  window.addEventListener(HOOK_EVENT, (ev) => {
    if (ev && typeof ev.detail === "string") {
      sendToBackground(ev.detail);
    }
  });

  // Respuesta ultra-rápida (<1ms) para Alt+V desde background.js sin reinyectar scripts
  chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
    if (!message || message.target !== "content" || message.action !== "READ_SELECTION_FAST") {
      return false;
    }

    const selected = readCurrentSelection();
    if (selected) {
      sendResponse({ text: selected });
      return false;
    }

    if (document.hasFocus() && navigator.clipboard && navigator.clipboard.readText) {
      navigator.clipboard.readText()
        .then((clip) => sendResponse({ text: clip || "" }))
        .catch(() => sendResponse({ text: "" }));
      return true;
    }

    // Si este frame no tiene selección ni foco, no responder para permitir que otro iframe responda
    return false;
  });
})();
