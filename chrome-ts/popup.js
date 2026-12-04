const loginView = document.getElementById("login-view");
const activeView = document.getElementById("active-view");

const usernameInput = document.getElementById("username");
const passwordInput = document.getElementById("password");
const supaUrlInput = document.getElementById("supa-url");
const supaKeyInput = document.getElementById("supa-key");
const supaConfigBox = document.getElementById("supa-config-box");
const btnToggleSupa = document.getElementById("btn-toggle-supa");
const btnLogin = document.getElementById("btn-login");
const loginError = document.getElementById("login-error");

const statusDot = document.getElementById("status-dot");
const statusText = document.getElementById("status-text");
const activeUserEl = document.getElementById("active-user");
const lastSyncEl = document.getElementById("last-sync");
const btnSendNow = document.getElementById("btn-send-now");
const btnLogout = document.getElementById("btn-logout");
const activeFeedback = document.getElementById("active-feedback");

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

function paintStatus(status) {
  statusDot.className = "dot";
  if (status === "ON") {
    statusDot.classList.add("on");
    statusText.textContent = "Conectado en tiempo real";
  } else if (status === "CONNECTING") {
    statusDot.classList.add("connecting");
    statusText.textContent = "Conectando con Supabase...";
  } else if (status === "ERROR") {
    statusDot.classList.add("error");
    statusText.textContent = "Reconectando / Error de sesión";
  } else {
    statusText.textContent = "Desconectado";
  }
}

async function refreshUI() {
  const stored = await chrome.storage.local.get([
    "supabaseUrl",
    "supabaseAnonKey",
    "session",
    "username",
    "lastSync"
  ]);

  const url = stored.supabaseUrl || TS_CONFIG.DEFAULT_SUPABASE_URL || "";
  const key = stored.supabaseAnonKey || TS_CONFIG.DEFAULT_SUPABASE_ANON_KEY || "";

  supaUrlInput.value = url;
  supaKeyInput.value = key;

  if (!url || !key) {
    supaConfigBox.classList.remove("hidden");
  }

  if (stored.session?.access_token) {
    loginView.classList.add("hidden");
    activeView.classList.remove("hidden");
    activeUserEl.textContent = stored.username || stored.session.user?.email || "Usuario";

    if (stored.lastSync?.preview) {
      const time = new Date(stored.lastSync.at).toLocaleTimeString();
      lastSyncEl.textContent = `${stored.lastSync.direction} (${time}): "${stored.lastSync.preview}"`;
    }

    chrome.runtime.sendMessage({ target: "background", action: "GET_STATUS" }, (res) => {
      paintStatus(res?.status || "CONNECTING");
    });
  } else {
    activeView.classList.add("hidden");
    loginView.classList.remove("hidden");
  }
}

btnToggleSupa.addEventListener("click", () => {
  supaConfigBox.classList.toggle("hidden");
});

btnLogin.addEventListener("click", async () => {
  clearError();
  const userRaw = usernameInput.value.trim();
  const password = passwordInput.value;
  const supabaseUrl = supaUrlInput.value.trim().replace(/\/+$/, "");
  const supabaseAnonKey = supaKeyInput.value.trim();

  if (!supabaseUrl || !supabaseAnonKey) {
    supaConfigBox.classList.remove("hidden");
    showError("Ingresa la URL y Anon Key de tu proyecto Supabase.");
    return;
  }
  if (!userRaw || !password) {
    showError("Ingresa tu usuario y contraseña.");
    return;
  }

  btnLogin.disabled = true;
  btnLogin.textContent = "Conectando...";

  try {
    const email = normalizeEmail(userRaw);
    const client = window.supabase.createClient(supabaseUrl, supabaseAnonKey, {
      auth: { persistSession: false, detectSessionInUrl: false }
    });

    const { data, error } = await client.auth.signInWithPassword({ email, password });
    if (error || !data?.session) {
      throw new Error(error?.message || "Credenciales inválidas.");
    }

    await chrome.storage.local.set({
      supabaseUrl,
      supabaseAnonKey,
      session: data.session,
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
  activeFeedback.textContent = "Leyendo portapapeles...";
  try {
    const text = await navigator.clipboard.readText();
    if (!text || !text.trim()) {
      activeFeedback.textContent = "El portapapeles está vacío.";
      return;
    }
    const res = await chrome.runtime.sendMessage({
      target: "background",
      action: "WEB_COPY",
      text,
      force: true
    });
    activeFeedback.textContent = res?.ok ? "✅ Enviado a Android." : "⚠️ No se pudo enviar.";
    setTimeout(refreshUI, 500);
  } catch (_) {
    const res = await chrome.runtime.sendMessage({
      target: "background",
      action: "FORCE_SEND_CLIPBOARD"
    });
    activeFeedback.textContent = res?.ok ? "✅ Enviado a Android." : (res?.error || "⚠️ No se pudo leer el portapapeles.");
    setTimeout(refreshUI, 500);
  }
});

btnLogout.addEventListener("click", async () => {
  await chrome.runtime.sendMessage({ target: "background", action: "LOGOUT" });
  passwordInput.value = "";
  await refreshUI();
});

refreshUI();
