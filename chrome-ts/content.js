// Content script ligero: detecta copias (Ctrl+C / menú copiar) dentro de pestañas web
document.addEventListener("copy", () => {
  setTimeout(() => {
    try {
      const selectedText = window.getSelection()?.toString();
      if (selectedText && selectedText.trim().length > 0) {
        chrome.runtime.sendMessage({
          target: "background",
          action: "WEB_COPY",
          text: selectedText
        }).catch(() => {});
      }
    } catch (_) {
      // Ignorar si la página restringe acceso
    }
  }, 50);
});
