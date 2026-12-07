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

async function refreshUI() {
  const stored = await chrome.storage.local.get([
    "supabaseUrl",
    "supabaseAnonKey",
    "session"
  ]);

  const url = stored.supabaseUrl || TS_CONFIG.DEFAULT_SUPABASE_URL || "";
  const key = stored.supabaseAnonKey || TS_CONFIG.DEFAULT_SUPABASE_ANON_KEY || "";

  supaUrlInput.value = url;
  supaKeyInput.value = key;

  if (!url || !key) {
    supaConfigBox.classList.remove("hidden");
  }

  if (stored.session?.access_token) {
    document.body.classList.remove("login-mode");
    loginView.classList.add("hidden");
    activeView.classList.remove("hidden");
  } else {
    document.body.classList.add("login-mode");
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
