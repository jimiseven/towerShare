// Hook ligero en mundo MAIN para capturar botones web de "Copiar" (navigator.clipboard.writeText / write)
(() => {
  if (window.__tsClipboardHooked) return;
  window.__tsClipboardHooked = true;

  const EVENT_NAME = "__ts_clipboard_copied__";

  function emitCopiedText(text) {
    if (typeof text !== "string" || text.trim().length === 0) return;
    try {
      window.dispatchEvent(new CustomEvent(EVENT_NAME, { detail: text }));
    } catch (_) {}
  }

  try {
    const clip = navigator.clipboard;
    if (clip && typeof clip.writeText === "function") {
      const origWriteText = clip.writeText.bind(clip);
      clip.writeText = function (text) {
        const res = origWriteText(text);
        Promise.resolve(res).then(() => emitCopiedText(text)).catch(() => {});
        return res;
      };
    }

    if (clip && typeof clip.write === "function") {
      const origWrite = clip.write.bind(clip);
      clip.write = function (items) {
        const res = origWrite(items);
        Promise.resolve(res).then(async () => {
          try {
            if (!Array.isArray(items)) return;
            for (const item of items) {
              if (item && Array.isArray(item.types) && item.types.includes("text/plain")) {
                const blob = await item.getType("text/plain");
                const txt = await blob.text();
                emitCopiedText(txt);
                break;
              }
            }
          } catch (_) {}
        }).catch(() => {});
        return res;
      };
    }
  } catch (_) {
    // Algunos contextos restringen redefinir navigator.clipboard
  }
})();
