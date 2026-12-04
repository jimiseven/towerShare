// Content script en mundo ISOLATED (todas las pestañas e iframes):
// Captura copias por Ctrl+C, menú contextual, Ctrl+X, inputs/textareas y botones "Copiar".
(() => {
  if (window.__tsContentInstalled) return;
  window.__tsContentInstalled = true;

  const HOOK_EVENT = "__ts_clipboard_copied__";
  let lastDispatchedText = "";
  let lastDispatchedAt = 0;

  function sendToBackground(text) {
    if (typeof text !== "string" || text.trim().length === 0) return;
    const now = Date.now();
    // Evitar doble disparo dentro de 250ms (ej. captura + burbuja del mismo Ctrl+C)
    if (text === lastDispatchedText && now - lastDispatchedAt < 250) {
      return;
    }
    lastDispatchedText = text;
    lastDispatchedAt = now;

    try {
      chrome.runtime.sendMessage({
        target: "background",
        action: "WEB_COPY",
        text
      }).catch(() => {});
    } catch (_) {
      // Contexto invalidado tras recargar la extensión
    }
  }

  function readActiveInputSelection() {
    let el = document.activeElement;
    // Soportar Shadow DOM activo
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
      } catch (_) {
        // Algunos tipos de input (email/number) no exponen selectionStart
      }
    }
    return "";
  }

  function extractCopiedText(event) {
    // 1. Texto puesto explícitamente por la página en clipboardData
    try {
      const fromClipData = event?.clipboardData?.getData("text/plain");
      if (fromClipData && fromClipData.trim().length > 0) {
        return fromClipData;
      }
    } catch (_) {}

    // 2. Selección dentro de <input> o <textarea> (donde window.getSelection() viene vacío)
    const fromInput = readActiveInputSelection();
    if (fromInput && fromInput.trim().length > 0) {
      return fromInput;
    }

    // 3. Selección normal en el DOM / contenteditable
    try {
      const fromSelection = window.getSelection()?.toString();
      if (fromSelection && fromSelection.trim().length > 0) {
        return fromSelection;
      }
    } catch (_) {}

    return "";
  }

  function handleCopyOrCut(event) {
    // Intento inmediato (0 ms)
    const immediate = extractCopiedText(event);
    if (immediate) {
      sendToBackground(immediate);
      return;
    }

    // Respaldo en el siguiente tick si un handler de la web modificó clipboardData después
    setTimeout(() => {
      const delayed = extractCopiedText(event);
      if (delayed) {
        sendToBackground(delayed);
      } else {
        // Último respaldo en pestaña enfocada (ej. copia generada dinámicamente en JS)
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

  // Captura en fase capture y bubble para cubrir handlers que llaman stopPropagation()
  document.addEventListener("copy", handleCopyOrCut, true);
  document.addEventListener("cut", handleCopyOrCut, true);

  // Escuchar botones "Copiar" interceptados por page-hook.js (navigator.clipboard.writeText)
  window.addEventListener(HOOK_EVENT, (ev) => {
    if (ev && typeof ev.detail === "string") {
      sendToBackground(ev.detail);
    }
  });
})();
