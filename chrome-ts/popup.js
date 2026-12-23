const loginView = document.getElementById("login-view");
const activeView = document.getElementById("active-view");

const usernameInput = document.getElementById("username");
const passwordInput = document.getElementById("password");
const dbUrlInput = document.getElementById("supa-url");
const apiKeyInput = document.getElementById("supa-key");
const cfgBox = document.getElementById("supa-config-box");
const btnToggleCfg = document.getElementById("btn-toggle-supa");
const btnLogin = document.getElementById("btn-login");
const loginError = document.getElementById("login-error");

const btnSendNow = document.getElementById("btn-send-now");
const btnLogout = document.getElementById("btn-logout");

function showError(msg) {
  loginError.textContent = msg;
  loginError.style.display = "block";
}

function clearError() {
  loginError.textContent = "";
  loginError.style.display = "none";
}

function normalizeEmail(rawUser) {
  const clean = rawUser.trim().toLowerCase();
  if (clean.includes("@")) return clean;
  return `${clean}@${TS_CONFIG.INTERNAL_EMAIL_DOMAIN}`;
}

function normalizeDbUrl(rawUrl) {
  let clean = String(rawUrl || "").trim();
  if (!clean) return "";
  if (!/^https?:\/\//i.test(clean)) {
    clean = `https://${clean}`;
  }
  try {
    const parsed = new URL(clean);
    return parsed.origin.replace(/\/+$/, "");
  } catch (_) {
    return clean.replace(/\/\.json$/i, "").replace(/\/+$/, "");
  }
}

async function refreshUI() {
  const stored = await chrome.storage.local.get([
    "firebaseDbUrl",
    "firebaseApiKey",
    "session"
  ]);

  const url = stored.firebaseDbUrl || TS_CONFIG.DEFAULT_FIREBASE_DB_URL || "";
  const key = stored.firebaseApiKey || TS_CONFIG.DEFAULT_FIREBASE_API_KEY || "";

  dbUrlInput.value = url;
  apiKeyInput.value = key;

  if (!url || !key) {
    cfgBox.classList.remove("hidden");
  }

  if (stored.session?.idToken && stored.session?.localId) {
    document.body.classList.remove("login-mode");
    loginView.classList.add("hidden");
    activeView.classList.remove("hidden");
  } else {
    document.body.classList.add("login-mode");
    activeView.classList.add("hidden");
    loginView.classList.remove("hidden");
  }
}

btnToggleCfg.addEventListener("click", () => {
  cfgBox.classList.toggle("hidden");
});

btnLogin.addEventListener("click", async () => {
  clearError();
  const userRaw = usernameInput.value.trim();
  const password = passwordInput.value;
  const firebaseDbUrl = normalizeDbUrl(dbUrlInput.value);
  const firebaseApiKey = apiKeyInput.value.trim();

  if (!firebaseDbUrl || !firebaseApiKey) {
    cfgBox.classList.remove("hidden");
    showError("Ingresa la URL de Realtime Database y el Web API Key de Firebase.");
    return;
  }
  if (firebaseDbUrl.includes("console.firebase.google.com")) {
    cfgBox.classList.remove("hidden");
    showError("Usa la URL de Realtime Database (*.firebaseio.com o *.firebasedatabase.app), no la de la consola.");
    return;
  }
  if (!userRaw || !password) {
    showError("Ingresa tu usuario y contraseña.");
    return;
  }

  dbUrlInput.value = firebaseDbUrl;
  btnLogin.disabled = true;
  btnLogin.textContent = "Conectando...";

  try {
    const email = normalizeEmail(userRaw);
    const resp = await fetch(
      `https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=${encodeURIComponent(firebaseApiKey)}`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          email,
          password,
          returnSecureToken: true
        })
      }
    );

    const payload = await resp.json().catch(() => ({}));
    if (!resp.ok || !payload?.idToken || !payload?.localId) {
      const apiMsg = payload?.error?.message || "Credenciales inválidas.";
      throw new Error(apiMsg);
    }

    // Verificar también que la Firebase DB URL y las Rules permitan leer /clips/$uid
    const probeResp = await fetch(
      `${firebaseDbUrl}/clips/${encodeURIComponent(payload.localId)}.json?auth=${encodeURIComponent(payload.idToken)}&shallow=true`
    );
    if (!probeResp.ok) {
      const probeErr = await probeResp.json().catch(() => ({}));
      const errDetail = typeof probeErr?.error === "string" ? probeErr.error : probeErr?.error?.message;
      if (probeResp.status === 401 || probeResp.status === 403) {
        throw new Error(`Permiso denegado en Firebase Rules (${probeResp.status}${errDetail ? `: ${errDetail}` : ""}).`);
      }
      if (probeResp.status === 404) {
        throw new Error("Base de datos no encontrada (404). Revisa tu Firebase DB URL.");
      }
      throw new Error(`Error Firebase RTDB (${probeResp.status}${errDetail ? `: ${errDetail}` : ""}).`);
    }

    const expiresInSec = Number(payload.expiresIn) || 3600;
    const session = {
      idToken: payload.idToken,
      refreshToken: payload.refreshToken || "",
      localId: payload.localId,
      expiresAtMs: Date.now() + expiresInSec * 1000
    };

    await chrome.storage.local.set({
      firebaseDbUrl,
      firebaseApiKey,
      session,
      username: userRaw
    });

    await chrome.runtime.sendMessage({ target: "background", action: "SESSION_UPDATED" });
    await refreshUI();
  } catch (err) {
    showError(err.message || "No se pudo iniciar sesión.");
  } finally {
    btnLogin.disabled = false;
    btnLogin.textContent = "Conectar";
  }
});

btnSendNow.addEventListener("click", async () => {
  try {
    const text = await navigator.clipboard.readText();
    if (text && text.trim()) {
      await chrome.runtime.sendMessage({
        target: "background",
        action: "WEB_COPY",
        text,
        force: true
      });
      return;
    }
  } catch (_) {}

  await chrome.runtime.sendMessage({
    target: "background",
    action: "FORCE_SEND_CLIPBOARD"
  });
});

btnLogout.addEventListener("click", async () => {
  await chrome.runtime.sendMessage({ target: "background", action: "LOGOUT" });
  passwordInput.value = "";
  await refreshUI();
});

refreshUI();
