/* The console against the /v1/dashboard JSON API. No frameworks, no build step. */
"use strict";

const $ = (id) => document.getElementById(id);

async function api(path, options = {}) {
  const response = await fetch("/v1/dashboard" + path, {
    method: options.method || "GET",
    headers: options.body ? { "Content-Type": "application/json" } : undefined,
    body: options.body ? JSON.stringify(options.body) : undefined,
    credentials: "same-origin",
  });
  if (response.status === 401 && !options.quiet) showLogin();
  if (!response.ok) {
    const error = await response.json().catch(() => ({ error: { class: "unknown" } }));
    throw new Error(error.error ? error.error.class : response.status);
  }
  return response.json();
}

function showLogin() {
  $("login").hidden = false;
  $("devices").hidden = true;
  $("model").hidden = true;
  $("usage").hidden = true;
  $("logout").hidden = true;
}

function showConsole() {
  $("login").hidden = true;
  $("register").hidden = true;
  $("devices").hidden = false;
  $("model").hidden = false;
  $("usage").hidden = false;
  $("logout").hidden = false;
  refreshModel();
}

function showRegister() {
  $("login").hidden = true;
  $("register").hidden = false;
  fetch("/v1/dashboard/signup-info").then((r) => r.json()).then((info) => {
    $("register-tier-note").textContent = "new accounts start on the " + info.defaultTier + " tier";
    if (!info.open) $("register-error").textContent = "sign-up is closed on this server";
  });
}

$("show-register").addEventListener("click", (e) => { e.preventDefault(); showRegister(); });
$("back-to-login").addEventListener("click", (e) => { e.preventDefault(); showLogin(); });

$("register-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  $("register-error").textContent = "";
  try {
    await api("/signup", {
      method: "POST",
      body: { email: $("register-email").value, password: $("register-password").value },
      quiet: true,
    });
    loadConsole();
  } catch (error) {
    const messages = { emailTaken: "that email is already registered", signupClosed: "sign-up is closed on this server" };
    $("register-error").textContent = messages[error.message] || "error: " + error.message;
  }
});

async function loadConsole() {
  try {
    const me = await api("/me");
    await Promise.all([refreshDevices(), refreshModel(), refreshUsage()]);
    $("logout").textContent = "sign out (" + me.email + ")";
    $("quota-note").textContent = "tier " + me.subscription.tier + " — " +
      me.subscription.usedToday + " of " + (me.subscription.dailyQuota < 0 ? "∞" : me.subscription.dailyQuota) + " steps today";
    $("quota").hidden = false;
    if (me.role === "admin") { $("admin").hidden = false; refreshAdmin(); } else { $("admin").hidden = true; }
    showConsole();
  } catch (error) {
    // showLogin already ran on a 401; anything else surfaces in the login panel.
    if (!$("login").hidden) $("login-error").textContent = error.message;
  }
}

async function refreshAdmin() {
  const data = await api("/admin/users");
  $("signup-switch").checked = data.signupOpen;
  const body = $("admin-rows");
  body.replaceChildren();
  data.users.forEach((u) => {
    const row = document.createElement("tr");
    const email = document.createElement("td"); email.textContent = u.email;
    const tierCell = document.createElement("td");
    const tierSelect = document.createElement("select");
    data.tiers.forEach((t) => {
      const opt = document.createElement("option");
      opt.value = t; opt.textContent = t;
      if (t === u.tier) opt.selected = true;
      tierSelect.append(opt);
    });
    tierSelect.addEventListener("change", async () => {
      await api("/admin/set-tier", { method: "POST", body: { email: u.email, tier: tierSelect.value } });
      setAdminStatus("tier saved for " + u.email);
    });
    tierCell.append(tierSelect);
    const status = document.createElement("td"); status.textContent = u.status;
    const role = document.createElement("td"); role.textContent = u.role;
    const steps = document.createElement("td"); steps.textContent = u.stepsToday;
    const actions = document.createElement("td");
    if (u.status === "active") {
      const pause = document.createElement("button");
      pause.className = "revoke"; pause.textContent = "pause";
      pause.addEventListener("click", async () => {
        await api("/admin/set-status", { method: "POST", body: { email: u.email, status: "paused" } });
        refreshAdmin();
      });
      actions.append(pause);
    } else {
      const activate = document.createElement("button");
      activate.className = "ghost"; activate.textContent = "activate";
      activate.addEventListener("click", async () => {
        await api("/admin/set-status", { method: "POST", body: { email: u.email, status: "active" } });
        refreshAdmin();
      });
      actions.append(activate);
    }
    row.append(email, tierCell, status, role, steps, actions);
    body.append(row);
  });
}

function setAdminStatus(text) { $("admin-status").textContent = text; }

$("signup-switch").addEventListener("change", async (event) => {
  await api("/admin/signup-switch", { method: "POST", body: { open: event.target.checked } });
  setAdminStatus("sign-up " + (event.target.checked ? "open" : "closed"));
});

async function refreshDevices() {
  const data = await api("/devices");
  const list = $("device-list");
  list.replaceChildren();
  data.devices.forEach((device) => {
    const item = document.createElement("li");
    const name = document.createElement("span");
    const meta = document.createElement("span");
    const revoke = document.createElement("button");
    name.className = "name";
    name.textContent = device.name;
    meta.className = "meta";
    meta.textContent = device.platform + " · " + device.id + " · " + device.status +
      (device.lastSeenAt ? " · seen " + device.lastSeenAt : " · never seen");
    revoke.className = "revoke";
    revoke.textContent = "revoke";
    revoke.addEventListener("click", async () => {
      await api("/revoke-device", { method: "POST", body: { deviceId: device.id } });
      refreshDevices();
    });
    item.append(name, meta, revoke);
    list.append(item);
  });
}

async function refreshUsage() {
  const data = await api("/usage?days=14");
  const body = $("usage-rows");
  body.replaceChildren();
  data.days.forEach((line) => {
    const m = line.match(/^(\S+) steps=(\S+) tokensIn=(\S+) tokensOut=(\S+) bytesIn=(\S+) bytesOut=(\S+)$/);
    if (!m) return;
    const row = document.createElement("tr");
    [m[1], m[2], m[3], m[4], Number(m[5]) + Number(m[6])].forEach((value) => {
      const cell = document.createElement("td");
      cell.textContent = value;
      row.append(cell);
    });
    body.append(row);
  });
  if (!data.days.length) {
    const row = document.createElement("tr");
    const cell = document.createElement("td");
    cell.colSpan = 5;
    cell.textContent = "no decided steps yet";
    row.append(cell);
    body.append(row);
  }
}

$("login-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  $("login-error").textContent = "";
  try {
    await api("/login", {
      method: "POST",
      body: { email: $("login-email").value, password: $("login-password").value },
      quiet: true,
    });
    loadConsole();
  } catch (error) {
    $("login-error").textContent = error.message === "auth" ? "wrong email or password" : "error: " + error.message;
  }
});

$("pair-code").addEventListener("click", async () => {
  const data = await api("/pair-code", { method: "POST" });
  $("pair-result").textContent = "code " + data.code + " — single use, expires in " + data.expiresMinutes + " min";
});

async function refreshModel() {
  const data = await api("/model");
  $("model-source").textContent = data.source === "personal"
    ? "personal credentials are active for your agent"
    : "your agent uses this server's default model";
  $("model-baseurl").value = data.baseUrl || "";
  $("model-name").value = data.model || "";
  $("model-apikey").value = "";
  $("model-apikey").placeholder = data.hasApiKey ? "a key is stored — leave empty to keep it" : "unchanged when left empty";
}

function setModelStatus(text) {
  $("model-status").textContent = text;
}

$("model-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  setModelStatus("");
  try {
    await api("/model/save", {
      method: "POST",
      body: { baseUrl: $("model-baseurl").value, model: $("model-name").value, apiKey: $("model-apikey").value },
    });
    setModelStatus("saved.");
    refreshModel();
  } catch (error) {
    setModelStatus("save failed: " + error.message);
  }
});

$("model-test").addEventListener("click", async () => {
  setModelStatus("testing…");
  try {
    const data = await api("/model/test", {
      method: "POST",
      body: { baseUrl: $("model-baseurl").value, model: $("model-name").value, apiKey: $("model-apikey").value },
    });
    setModelStatus("provider answered in " + data.latencyMs + " ms");
  } catch (error) {
    setModelStatus("test failed: " + error.message);
  }
});

$("model-delete").addEventListener("click", async () => {
  await api("/model/delete", { method: "POST" });
  setModelStatus("reverted to the server's default model.");
  refreshModel();
});

$("logout").addEventListener("click", async () => {
  await api("/logout", { method: "POST" });
  showLogin();
});

loadConsole();
