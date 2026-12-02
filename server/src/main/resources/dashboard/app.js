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
  $("devices").hidden = false;
  $("model").hidden = false;
  $("usage").hidden = false;
  $("logout").hidden = false;
  refreshModel();
}

async function loadConsole() {
  try {
    const me = await api("/me");
    await Promise.all([refreshDevices(), refreshUsage()]);
    $("logout").textContent = "sign out (" + me.email + ")";
    showConsole();
  } catch (error) {
    // showLogin already ran on a 401; anything else surfaces in the login panel.
    if (!$("login").hidden) $("login-error").textContent = error.message;
  }
}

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
