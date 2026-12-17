// Lógica optimizada de Web Bluetooth BLE (GATT):
// - Cola O(N) para reensamblado sin realocaciones cuadráticas
// - Keep-alive activo solo durante conexión BLE real
// - Reconexión con backoff exponencial acotado (máx. 6 intentos)
const BLE_SERVICE_UUID = "7a9c1100-5b3f-4e4e-9d31-6e2b7a9c1100";
const BLE_RX_CHAR_UUID = "7a9c1101-5b3f-4e4e-9d31-6e2b7a9c1100"; // PC -> Android
const BLE_TX_CHAR_UUID = "7a9c1102-5b3f-4e4e-9d31-6e2b7a9c1100"; // Android -> PC
const MAX_FRAME_BYTES = 10 * 1024 * 1024;
const SAFE_FALLBACK_CHUNK = 20;
const RECONNECT_DELAYS_MS = [2000, 4000, 8000, 15000, 30000, 30000];
const MAX_RECONNECT_ATTEMPTS = RECONNECT_DELAYS_MS.length;
const TEXT_ENCODER = new TextEncoder();
const TEXT_DECODER = new TextDecoder("utf-8");

const notepadEl = document.getElementById("notepad");
const statusDotEl = document.getElementById("statusDot");
const statusTextEl = document.getElementById("statusText");
const btnConnectEl = document.getElementById("btnConnect");
const btnRefreshEl = document.getElementById("btnRefresh");

let activeDevice = null;
let rxCharacteristic = null;
let txCharacteristic = null;
let lastDeviceId = null;

let isConnected = false;
let isConnecting = false;
let wantConnected = false;
let isPausedWaitingFocus = false;
let reconnectAttempts = 0;
let connectionSeq = 0;

let reconnectTimer = null;
let writeChain = Promise.resolve();

// Cola O(N) para chunks entrantes BLE
let rxChunks = [];
let rxTotalBytes = 0;

const listenedDevices = typeof WeakSet !== "undefined" ? new WeakSet() : null;
const listenedChars = typeof WeakSet !== "undefined" ? new WeakSet() : null;

// Anti-eco y anti-duplicado rápido
let lastReceivedText = "";
let lastReceivedAt = 0;
let lastSentText = "";
let lastSentAt = 0;

// -------------------- Bloc de Notas local (discreción) --------------------
let noteSaveTimer = null;
chrome.storage.local.get(["notasDraft", "btWantConnected", "lastBleDeviceId"], (data) => {
  if (typeof data.notasDraft === "string") {
    notepadEl.value = data.notasDraft;
  }
  if (typeof data.lastBleDeviceId === "string") {
    lastDeviceId = data.lastBleDeviceId;
  }
  wantConnected = Boolean(data.btWantConnected);
  if (wantConnected) {
    attemptAutoReconnect(true);
  }
});

notepadEl.addEventListener("input", () => {
  if (noteSaveTimer) clearTimeout(noteSaveTimer);
  noteSaveTimer = setTimeout(() => {
    chrome.storage.local.set({ notasDraft: notepadEl.value }).catch(() => {});
  }, 300);
});

// -------------------- Estado visual y badge --------------------
function setUiStatus(mode, label) {
  statusDotEl.className = "dot";
  if (mode === "ON") {
    statusDotEl.classList.add("connected");
    btnConnectEl.textContent = "Desconectar";
    btnConnectEl.classList.add("active");
  } else if (mode === "RECONNECTING" || mode === "CONNECTING") {
    statusDotEl.classList.add("reconnecting");
    btnConnectEl.textContent = "Cancelar";
    btnConnectEl.classList.remove("active");
  } else {
    if (mode === "ERROR") statusDotEl.classList.add("error");
    btnConnectEl.textContent = "Conectar";
    btnConnectEl.classList.remove("active");
  }
  statusTextEl.textContent = label;

  chrome.runtime.sendMessage({
    target: "background",
    action: "BT_STATUS",
    status: mode
  }).catch(() => {});
}

// -------------------- Protocolo binario 4B Big-Endian + fragmentación BLE --------------------
function encodeFrame(text) {
  const payload = TEXT_ENCODER.encode(text);
  const frame = new Uint8Array(4 + payload.length);
  new DataView(frame.buffer).setInt32(0, payload.length, false);
  frame.set(payload, 4);
  return frame;
}

function getWriteStrategy() {
  const mtuSize = Number(activeDevice?.gatt?.maxWriteWithoutResponseSize) || 0;
  if (mtuSize >= 64) {
    return { size: Math.min(mtuSize, 480), preferNoResponse: true };
  }
  if (mtuSize > SAFE_FALLBACK_CHUNK) {
    return { size: mtuSize, preferNoResponse: false };
  }
  return { size: 180, preferNoResponse: false };
}

async function writeFrameInChunks(char, frame) {
  const strategy = getWriteStrategy();

  const sendAll = async (size, withoutResp) => {
    for (let offset = 0; offset < frame.length; offset += size) {
      const slice = frame.slice(offset, Math.min(offset + size, frame.length));
      if (withoutResp && typeof char.writeValueWithoutResponse === "function") {
        await char.writeValueWithoutResponse(slice);
      } else if (typeof char.writeValueWithResponse === "function") {
        await char.writeValueWithResponse(slice);
      } else {
        await char.writeValue(slice);
      }
    }
  };

  try {
    await sendAll(strategy.size, strategy.preferNoResponse);
  } catch (err) {
    if (activeDevice?.gatt?.connected && (strategy.preferNoResponse || strategy.size > SAFE_FALLBACK_CHUNK)) {
      await sendAll(SAFE_FALLBACK_CHUNK, false);
    } else {
      throw err;
    }
  }
}

async function sendTextOverBluetooth(text, force = false) {
  const clean = typeof text === "string" ? text : "";
  if (!clean.trim()) {
    return { ok: false, error: "Texto vacío." };
  }

  // Si estaba en pausa pasiva por límite de reintentos y el usuario dispara un envío, intentar reconectar 1 vez
  if (!isConnected && wantConnected && isPausedWaitingFocus && !isConnecting) {
    reconnectAttempts = 0;
    isPausedWaitingFocus = false;
    await attemptAutoReconnect(false);
  }

  if (!isConnected || !rxCharacteristic) {
    return { ok: false, error: "Sin conexión BLE activa." };
  }

  const now = Date.now();
  if (!force && clean === lastReceivedText && now - lastReceivedAt < 2500) {
    return { ok: true, skipped: "echo" };
  }
  if (clean === lastSentText && now - lastSentAt < (force ? 150 : 250)) {
    return { ok: true, skipped: "debounce" };
  }

  lastSentText = clean;
  lastSentAt = now;

  const frame = encodeFrame(clean);
  const seqAtEnqueue = connectionSeq;

  const task = writeChain.then(async () => {
    if (!isConnected || !rxCharacteristic || seqAtEnqueue !== connectionSeq) {
      return { ok: false, error: "Conexión cerrada." };
    }
    try {
      await writeFrameInChunks(rxCharacteristic, frame);
      return { ok: true };
    } catch (err) {
      console.warn("[notas-ble] Error enviando por BLE:", err);
      if (seqAtEnqueue === connectionSeq) {
        await teardownGatt(false);
        if (wantConnected) {
          scheduleReconnectIfWanted();
        } else {
          setUiStatus("OFF", "Desconectado");
        }
      }
      return { ok: false, error: err?.message || "Error BLE" };
    }
  });

  writeChain = task.catch(() => {});
  return task;
}

// -------------------- Recepción por notificaciones GATT en O(N) --------------------
function resetRxQueue() {
  rxChunks = [];
  rxTotalBytes = 0;
}

function peekHeaderInt32BE() {
  let b0 = 0, b1 = 0, b2 = 0, b3 = 0;
  let idx = 0;
  for (let i = 0; i < rxChunks.length && idx < 4; i++) {
    const c = rxChunks[i];
    for (let j = 0; j < c.length && idx < 4; j++, idx++) {
      if (idx === 0) b0 = c[j];
      else if (idx === 1) b1 = c[j];
      else if (idx === 2) b2 = c[j];
      else b3 = c[j];
    }
  }
  return (b0 << 24) | (b1 << 16) | (b2 << 8) | b3;
}

function consumeRxBytes(totalToConsume) {
  const out = new Uint8Array(totalToConsume);
  let written = 0;

  while (written < totalToConsume && rxChunks.length > 0) {
    const head = rxChunks[0];
    const remaining = totalToConsume - written;
    if (head.length <= remaining) {
      out.set(head, written);
      written += head.length;
      rxChunks.shift();
    } else {
      out.set(head.subarray(0, remaining), written);
      rxChunks[0] = head.subarray(remaining);
      written += remaining;
    }
  }

  rxTotalBytes -= totalToConsume;
  return out;
}

function onIncomingBleChunk(event) {
  const dataView = event?.target?.value;
  if (!dataView || dataView.byteLength === 0) return;

  // Copiar slice individual del evento BLE y encolar en O(1)
  const chunk = new Uint8Array(dataView.byteLength);
  chunk.set(new Uint8Array(dataView.buffer, dataView.byteOffset, dataView.byteLength));
  rxChunks.push(chunk);
  rxTotalBytes += chunk.length;

  while (rxTotalBytes >= 4) {
    const msgLength = peekHeaderInt32BE();
    if (msgLength <= 0 || msgLength > MAX_FRAME_BYTES) {
      resetRxQueue();
      break;
    }

    if (rxTotalBytes < 4 + msgLength) {
      break;
    }

    const frameBytes = consumeRxBytes(4 + msgLength);
    const payloadBytes = frameBytes.subarray(4);

    const receivedText = TEXT_DECODER.decode(payloadBytes);
    lastReceivedText = receivedText;
    lastReceivedAt = Date.now();

    chrome.runtime.sendMessage({
      target: "background",
      action: "WRITE_CLIPBOARD",
      text: receivedText
    }).catch(() => {});
  }
}

function onGattDisconnected(event) {
  if (activeDevice && event?.target && event.target !== activeDevice) {
    return;
  }
  teardownGatt(false).then(() => {
    if (wantConnected) {
      scheduleReconnectIfWanted();
    } else {
      setUiStatus("OFF", "Desconectado");
    }
  });
}

async function teardownGatt(clearDeviceRef = false) {
  connectionSeq++;
  isConnected = false;
  isConnecting = false;
  resetRxQueue();

  const tx = txCharacteristic;
  const dev = activeDevice;
  rxCharacteristic = null;
  txCharacteristic = null;

  if (tx && typeof tx.stopNotifications === "function") {
    try { await tx.stopNotifications(); } catch (_) {}
  }
  if (dev?.gatt?.connected) {
    try { dev.gatt.disconnect(); } catch (_) {}
  }

  if (clearDeviceRef) {
    activeDevice = null;
  }
}

async function attachAndConnectGattDevice(device) {
  if (!device || isConnected || isConnecting) return false;

  const seq = ++connectionSeq;
  isConnecting = true;
  setUiStatus("CONNECTING", "Conectando...");

  try {
    if (!listenedDevices || !listenedDevices.has(device)) {
      device.addEventListener("gattserverdisconnected", onGattDisconnected);
      listenedDevices?.add(device);
    }

    const server = device.gatt.connected ? device.gatt : await device.gatt.connect();
    if (seq !== connectionSeq) {
      try { server.disconnect(); } catch (_) {}
      return false;
    }

    const service = await server.getPrimaryService(BLE_SERVICE_UUID);
    if (seq !== connectionSeq) return false;

    const rxChar = await service.getCharacteristic(BLE_RX_CHAR_UUID);
    const txChar = await service.getCharacteristic(BLE_TX_CHAR_UUID);
    if (seq !== connectionSeq) return false;

    if (!listenedChars || !listenedChars.has(txChar)) {
      txChar.addEventListener("characteristicvaluechanged", onIncomingBleChunk);
      listenedChars?.add(txChar);
    }
    await txChar.startNotifications();
    if (seq !== connectionSeq) return false;

    activeDevice = device;
    lastDeviceId = device.id || lastDeviceId;
    rxCharacteristic = rxChar;
    txCharacteristic = txChar;
    resetRxQueue();
    isConnected = true;
    isConnecting = false;
    reconnectAttempts = 0;
    isPausedWaitingFocus = false;
    clearReconnectTimer();

    if (lastDeviceId) {
      chrome.storage.local.set({ lastBleDeviceId: lastDeviceId }).catch(() => {});
    }

    setUiStatus("ON", "Conectado");
    return true;
  } catch (err) {
    isConnecting = false;
    isConnected = false;
    rxCharacteristic = null;
    txCharacteristic = null;
    try {
      if (device?.gatt?.connected) device.gatt.disconnect();
    } catch (_) {}
    console.warn("[notas-ble] Error conectando GATT:", err?.message || err);
    return false;
  }
}

// -------------------- Conexión manual y reconexión con backoff acotado --------------------
function clearReconnectTimer() {
  if (reconnectTimer) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
}

function scheduleReconnectIfWanted() {
  if (!wantConnected || isConnected || isConnecting || reconnectTimer) return;

  if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
    isPausedWaitingFocus = true;
    setUiStatus("OFF", "En espera");
    return;
  }

  const delayIdx = Math.min(reconnectAttempts, RECONNECT_DELAYS_MS.length - 1);
  const waitMs = RECONNECT_DELAYS_MS[delayIdx];
  reconnectAttempts++;
  isPausedWaitingFocus = false;

  setUiStatus("RECONNECTING", "Reconectando...");
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    attemptAutoReconnect(false);
  }, waitMs);
}

async function resolveKnownDevice() {
  if (activeDevice) return activeDevice;
  if (typeof navigator?.bluetooth?.getDevices !== "function") return null;

  try {
    const devices = await navigator.bluetooth.getDevices();
    if (!Array.isArray(devices) || devices.length === 0) return null;
    if (lastDeviceId) {
      const match = devices.find((d) => d.id === lastDeviceId);
      if (match) return match;
    }
    return devices[0];
  } catch (_) {
    return null;
  }
}

async function attemptAutoReconnect(isInitialLoad = false) {
  if (!wantConnected || isConnected || isConnecting || !("bluetooth" in navigator)) return;

  const device = await resolveKnownDevice();
  if (!device) {
    if (isInitialLoad) {
      wantConnected = false;
      isPausedWaitingFocus = false;
      chrome.storage.local.set({ btWantConnected: false }).catch(() => {});
      setUiStatus("OFF", "Desconectado");
    }
    return;
  }

  const ok = await attachAndConnectGattDevice(device);
  if (!ok && wantConnected) {
    scheduleReconnectIfWanted();
  }
}

async function connectManual() {
  if (!("bluetooth" in navigator)) {
    setUiStatus("ERROR", "Web Bluetooth no disponible");
    return;
  }

  clearReconnectTimer();
  reconnectAttempts = 0;
  isPausedWaitingFocus = false;
  try {
    const device = await navigator.bluetooth.requestDevice({
      filters: [{ services: [BLE_SERVICE_UUID] }]
    });

    wantConnected = true;
    await chrome.storage.local.set({
      btWantConnected: true,
      lastBleDeviceId: device.id || ""
    });

    const ok = await attachAndConnectGattDevice(device);
    if (!ok && wantConnected) {
      scheduleReconnectIfWanted();
    }
  } catch (err) {
    if (err?.name === "NotFoundError") {
      if (!wantConnected) {
        setUiStatus("OFF", "Desconectado");
      }
      return;
    }
    console.warn("[notas-ble] Error en selector BLE:", err);
    setUiStatus("ERROR", "Error al conectar");
  }
}

async function refreshAndSearch() {
  clearReconnectTimer();
  reconnectAttempts = 0;
  isPausedWaitingFocus = false;
  if (isConnected || isConnecting) {
    await teardownGatt(true);
  } else {
    activeDevice = null;
  }
  await connectManual();
}

async function disconnectManual() {
  wantConnected = false;
  reconnectAttempts = 0;
  isPausedWaitingFocus = false;
  clearReconnectTimer();
  await chrome.storage.local.set({ btWantConnected: false });
  await teardownGatt(false);
  setUiStatus("OFF", "Desconectado");
}

btnConnectEl.addEventListener("click", () => {
  if (isPausedWaitingFocus) {
    reconnectAttempts = 0;
    isPausedWaitingFocus = false;
    if (activeDevice) {
      attemptAutoReconnect(false);
    } else {
      connectManual();
    }
  } else if (isConnected || wantConnected || isConnecting) {
    disconnectManual();
  } else {
    connectManual();
  }
});

if (btnRefreshEl) {
  btnRefreshEl.addEventListener("click", () => {
    refreshAndSearch();
  });
}

document.addEventListener("visibilitychange", () => {
  if (!document.hidden && wantConnected && !isConnected && !isConnecting) {
    clearReconnectTimer();
    reconnectAttempts = 0;
    isPausedWaitingFocus = false;
    attemptAutoReconnect(false);
  }
});

// -------------------- Mensajes desde background.js --------------------
chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (!message || message.target !== "notas") return false;

  if (message.action === "BT_SEND_TEXT") {
    sendTextOverBluetooth(message.text, Boolean(message.force)).then(sendResponse);
    return true;
  }

  if (message.action === "RETRY_RECONNECT_IF_WANTED") {
    if (wantConnected && !isConnected && !isConnecting && !isPausedWaitingFocus) {
      clearReconnectTimer();
      attemptAutoReconnect(false);
    }
    sendResponse({ ok: true, connected: isConnected, wantConnected, paused: isPausedWaitingFocus });
    return false;
  }

  if (message.action === "PING_NOTAS") {
    sendResponse({
      ok: true,
      connected: isConnected,
      wantConnected,
      paused: isPausedWaitingFocus
    });
    return false;
  }

  return false;
});
