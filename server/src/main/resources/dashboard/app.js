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
  $("usage").hidden = true;
  $("logout").hidden = true;
}

function showConsole() {
  $("login").hidden = true;
  $("devices").hidden = false;
  $("usage").hidden = false;
  $("logout").hidden = false;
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

$("logout").addEventListener("click", async () => {
  await api("/logout", { method: "POST" });
  showLogin();
});

loadConsole();
