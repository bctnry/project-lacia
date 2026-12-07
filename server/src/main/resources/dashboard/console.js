/* The user console against the /v1/dashboard JSON API. Vanilla, no build step. */
"use strict";

const $ = (id) => document.getElementById(id);

let toastTimer = null;

function toast(text, isError = false) {
  const el = $("toast");
  el.textContent = text;
  el.className = "toast" + (isError ? " error" : "");
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, isError ? 9000 : 4000);
}

async function api(path, options = {}) {
  const response = await fetch("/v1/dashboard" + path, {
    method: options.method || "GET",
    headers: options.body ? { "Content-Type": "application/json" } : undefined,
    body: options.body ? JSON.stringify(options.body) : undefined,
    credentials: "same-origin",
  });
  if (response.status === 401 && !options.quiet) showSignedOut();
  if (!response.ok) {
    const error = await response.json().catch(() => ({ error: { class: "unknown" } }));
    throw new Error(error.error ? error.error.class : String(response.status));
  }
  return response.json();
}

function showSignedOut() {
  $("signed-out").hidden = false;
  $("login").hidden = false;
  $("register").hidden = true;
  $("console").hidden = true;
  $("nav").hidden = true;
  $("logout").hidden = true;
  $("admin-link").hidden = true;
}

function showConsole() {
  $("signed-out").hidden = true;
  $("console").hidden = false;
  $("nav").hidden = false;
  $("logout").hidden = false;
}

/* --- navigation -------------------------------------------------------------- */

function activateView(name) {
  document.querySelectorAll(".view").forEach((section) => {
    section.hidden = section.dataset.view !== name;
  });
  document.querySelectorAll("#nav .tab").forEach((tab) => {
    tab.classList.toggle("active", tab.dataset.view === name);
  });
}

document.querySelectorAll("#nav .tab").forEach((tab) => {
  tab.addEventListener("click", () => activateView(tab.dataset.view));
});

/* --- account & quota --------------------------------------------------------- */

let quotaLimit = -1;

async function loadConsole() {
  try {
    const me = await api("/me");
    $("overview-email").textContent = me.email;
    $("overview-role").textContent = me.role;
    $("overview-tier").textContent = me.subscription.tier;
    $("overview-status").textContent = me.subscription.status === "active" ? "active" : "paused";
    quotaLimit = me.subscription.dailyQuota;
    $("quota-used").textContent = me.subscription.usedToday;
    $("quota-limit").textContent = quotaLimit < 0 ? "∞" : quotaLimit;
    $("quota-bar").style.width = quotaLimit < 0 || quotaLimit === 0
      ? "0%"
      : Math.min(100, Math.round((me.subscription.usedToday / quotaLimit) * 100)) + "%";
    $("admin-link").hidden = me.role !== "admin";
    $("logout").textContent = "Sign out (" + me.email + ")";
    showConsole();
    activateView("overview");
    refreshDevices();
    refreshPersonas();
    refreshModel();
    refreshUsage();
    refreshEpisodes();
  } catch (error) {
    // A 401 on the initial /me probe is the normal signed-out state, not a login error.
    if (error.message !== "auth" && !$("signed-out").hidden) $("login-error").textContent = error.message;
  }
}

/* --- devices ----------------------------------------------------------------- */

async function refreshDevices() {
  const data = await api("/devices");
  const list = $("device-list");
  list.replaceChildren();
  $("devices-empty").hidden = data.devices.length !== 0;
  data.devices.forEach((device) => {
    const item = document.createElement("li");
    const main = document.createElement("div");
    const name = document.createElement("span");
    name.className = "row-title";
    name.textContent = device.name;
    const meta = document.createElement("span");
    meta.className = "quiet mono";
    meta.textContent = [device.platform, "device " + device.id, device.status,
      device.lastSeenAt ? "seen " + device.lastSeenAt : "never seen"].join(" · ");
    main.append(name, document.createElement("br"), meta);
    const actions = document.createElement("div");
    if (device.status === "active") {
      const revoke = document.createElement("button");
      revoke.className = "danger small";
      revoke.textContent = "Revoke";
      revoke.addEventListener("click", async () => {
        revoke.disabled = true;
        try {
          await api("/revoke-device", { method: "POST", body: { deviceId: device.id } });
          toast("device " + device.id + " revoked.");
          await refreshDevices();
        } catch (error) {
          toast("could not revoke device " + device.id + ": " + error.message, true);
        } finally {
          revoke.disabled = false;
        }
      });
      actions.append(revoke);
    }
    item.append(main, actions);
    list.append(item);
  });
}

$("pair-code").addEventListener("click", async () => {
  const button = $("pair-code");
  button.disabled = true;
  try {
    const data = await api("/pair-code", { method: "POST" });
    $("pair-result").textContent = "code " + data.code + " — single use, expires in " + data.expiresMinutes + " min";
    toast("pairing code created — use it within " + data.expiresMinutes + " minutes.");
  } catch (error) {
    toast("could not create a pairing code: " + error.message, true);
  } finally {
    button.disabled = false;
  }
});

/* --- personas ------------------------------------------------------------------- */

let personaEditingId = null;   // null = the form creates; a number = editing that row

function setPersonaStatus(text, isError) {
  $("persona-status").textContent = text;
  $("persona-status").className = "notice " + (isError ? "error" : "ok");
}

async function refreshPersonas() {
  const data = await api("/personas");
  const list = $("persona-list");
  list.replaceChildren();
  $("personas-empty").hidden = data.personas.length !== 0;
  data.personas.forEach((persona) => {
    const item = document.createElement("li");
    const main = document.createElement("div");
    const name = document.createElement("span");
    name.className = "row-title";
    name.textContent = persona.name;
    const meta = document.createElement("span");
    meta.className = "quiet mono";
    meta.textContent = "#" + persona.id + " · updated " + (persona.updatedAt || "?");
    main.append(name, document.createElement("br"), meta);
    const actions = document.createElement("div");
    const edit = document.createElement("button");
    edit.className = "small";
    edit.textContent = "Edit";
    edit.addEventListener("click", () => {
      personaEditingId = persona.id;
      $("persona-name").value = persona.name;
      $("persona-prompt").value = persona.prompt;
      $("persona-form").querySelector('[type="submit"]').textContent = "Save changes";
      setPersonaStatus("editing #" + persona.id, false);
      $("persona-name").focus();
    });
    const del = document.createElement("button");
    del.className = "danger small";
    del.textContent = "Delete";
    del.addEventListener("click", async () => {
      del.disabled = true;
      try {
        await api("/personas/delete", { method: "POST", body: { id: persona.id } });
        toast("persona " + persona.name + " deleted.");
        await refreshPersonas();
      } catch (error) {
        toast("could not delete: " + error.message, true);
      } finally {
        del.disabled = false;
      }
    });
    actions.append(edit, del);
    item.append(main, actions);
    list.append(item);
  });
}

$("persona-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  setPersonaStatus("", false);
  try {
    const body = { name: $("persona-name").value, prompt: $("persona-prompt").value };
    if (personaEditingId !== null) body.id = personaEditingId;
    await api("/personas/save", { method: "POST", body });
    setPersonaStatus(personaEditingId !== null ? "saved." : "created.", false);
    personaEditingId = null;
    $("persona-form").querySelector('[type="submit"]').textContent = "Save persona";
    $("persona-name").value = "";
    $("persona-prompt").value = "";
    refreshPersonas();
  } catch (error) {
    setPersonaStatus("save failed: " + error.message, true);
  }
});

$("persona-reset").addEventListener("click", () => {
  personaEditingId = null;
  $("persona-name").value = "";
  $("persona-prompt").value = "";
  $("persona-form").querySelector('[type="submit"]').textContent = "Save persona";
  setPersonaStatus("", false);
});

/* --- language model ----------------------------------------------------------- */

async function refreshModel() {
  const data = await api("/model");
  $("model-source").textContent = data.source === "personal" ? "personal credentials" : "server default";
  $("model-baseurl").value = data.baseUrl || "";
  $("model-name").value = data.model || "";
  $("model-apikey").value = "";
  $("model-apikey").placeholder = data.hasApiKey ? "a key is stored — leave empty to keep it" : "unchanged when left empty";
}

function setModelStatus(text, isError) {
  $("model-status").textContent = text;
  $("model-status").className = "notice " + (isError ? "error" : "ok");
}

$("model-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  setModelStatus("");
  try {
    await api("/model/save", {
      method: "POST",
      body: { baseUrl: $("model-baseurl").value, model: $("model-name").value, apiKey: $("model-apikey").value },
    });
    setModelStatus("saved.", false);
    refreshModel();
  } catch (error) {
    setModelStatus("save failed: " + error.message, true);
  }
});

$("model-test").addEventListener("click", async () => {
  setModelStatus("testing…", false);
  try {
    const data = await api("/model/test", {
      method: "POST",
      body: { baseUrl: $("model-baseurl").value, model: $("model-name").value, apiKey: $("model-apikey").value },
    });
    setModelStatus("provider answered in " + data.latencyMs + " ms", false);
  } catch (error) {
    setModelStatus("test failed: " + error.message, true);
  }
});

$("model-delete").addEventListener("click", async () => {
  await api("/model/delete", { method: "POST" });
  setModelStatus("reverted to the server's default model.", false);
  refreshModel();
});

/* --- usage -------------------------------------------------------------------- */

async function refreshUsage() {
  const data = await api("/usage?days=14");
  const body = $("usage-rows");
  body.replaceChildren();
  $("usage-empty").hidden = data.days.length !== 0;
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
}

/* --- episodes ----------------------------------------------------------------- */

async function refreshEpisodes() {
  const data = await api("/episodes");
  const list = $("episode-list");
  list.replaceChildren();
  $("episodes-empty").hidden = data.episodes.length !== 0;
  data.episodes.forEach((episode) => {
    const item = document.createElement("li");
    const main = document.createElement("div");
    const id = document.createElement("span");
    id.className = "row-title mono";
    id.textContent = episode.episodeId;
    const meta = document.createElement("span");
    meta.className = "quiet mono";
    meta.textContent = episode.steps + " steps · " + episode.outcome + " · last " + episode.lastSeen;
    main.append(id, document.createElement("br"), meta);
    const actions = document.createElement("div");
    const download = document.createElement("a");
    download.className = "button small";
    download.href = "/v1/dashboard/episodes/export?episodeId=" + encodeURIComponent(episode.episodeId);
    download.textContent = "Download";
    const purge = document.createElement("button");
    purge.className = "danger small";
    purge.textContent = "Purge";
    purge.addEventListener("click", async () => {
      if (!confirm("Delete this episode's server-side artifacts?")) return;
      purge.disabled = true;
      try {
        await api("/episodes/purge", { method: "POST", body: { episodeId: episode.episodeId } });
        toast("episode " + episode.episodeId + " purged.");
        await refreshEpisodes();
      } catch (error) {
        toast("could not purge episode " + episode.episodeId + ": " + error.message, true);
      } finally {
        purge.disabled = false;
      }
    });
    actions.append(download, purge);
    item.append(main, actions);
    list.append(item);
  });
}

/* --- auth --------------------------------------------------------------------- */

$("show-register").addEventListener("click", (e) => {
  e.preventDefault();
  $("login").hidden = true;
  $("register").hidden = false;
  fetch("/v1/dashboard/signup-info").then((r) => r.json()).then((info) => {
    $("register-tier-note").textContent = "New accounts start on the " + info.defaultTier + " tier.";
    if (!info.open) $("register-error").textContent = "Sign-up is closed on this server.";
  });
});
$("back-to-login").addEventListener("click", (e) => {
  e.preventDefault();
  showSignedOut();
});

$("login-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  $("login-error").textContent = "";
  $("login-error").className = "notice error";
  $("resend-confirmation").hidden = true;
  try {
    await api("/login", {
      method: "POST",
      body: { email: $("login-email").value, password: $("login-password").value },
      quiet: true,
    });
    loadConsole();
  } catch (error) {
    if (error.message === "auth") {
      $("login-error").textContent = "wrong email or password";
    } else if (error.message === "emailUnverified") {
      $("login-error").textContent = "Confirm your email address first. Check your inbox for the link.";
      $("resend-confirmation").hidden = false;
    } else {
      $("login-error").textContent = "error: " + error.message;
    }
  }
});

$("resend-confirmation").addEventListener("click", async () => {
  const email = $("login-email").value.trim();
  if (!email) {
    $("login-error").textContent = "Enter the account email first.";
    return;
  }
  try {
    await api("/resend-confirmation", { method: "POST", body: { email }, quiet: true });
    toast("If that address has an unverified account, a new link is on its way.");
  } catch (error) {
    toast("could not request a new link: " + error.message, true);
  }
});

$("register-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  $("register-error").textContent = "";
  try {
    const result = await api("/signup", {
      method: "POST",
      body: { email: $("register-email").value, password: $("register-password").value },
      quiet: true,
    });
    if (result.verificationRequired) {
      // The account exists but has no session until the emailed link is opened.
      $("login-email").value = result.email;
      showSignedOut();
      $("login-error").className = "notice ok";
      $("login-error").textContent = "Check your email to confirm the account, then sign in.";
      $("resend-confirmation").hidden = false;
      return;
    }
    loadConsole();
  } catch (error) {
    const messages = {
      emailTaken: "that email is already registered",
      signupClosed: "sign-up is closed on this server",
      emailFailed: "the account could not be created because the confirmation email failed; try again",
    };
    $("register-error").textContent = messages[error.message] || "error: " + error.message;
  }
});

$("change-email-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const status = $("change-email-status");
  const button = event.submitter;
  if (button) button.disabled = true;
  try {
    const result = await api("/change-email", {
      method: "POST",
      body: { newEmail: $("change-email-new").value, password: $("change-email-password").value },
    });
    status.className = "notice ok";
    status.textContent = "Confirmation sent to " + result.email + ". The current address stays active until you open the link.";
    $("change-email-form").reset();
  } catch (error) {
    const messages = {
      auth: "the current password is wrong",
      emailTaken: "that address is already registered",
      emailFailed: "the confirmation email could not be sent; try again",
      rateLimited: "too many attempts; wait a few minutes",
      emailDisabled: "this deployment has no email sender configured",
    };
    status.className = "notice error";
    status.textContent = messages[error.message] || "error: " + error.message;
  } finally {
    if (button) button.disabled = false;
  }
});

$("logout").addEventListener("click", async () => {
  await api("/logout", { method: "POST" });
  showSignedOut();
});

loadConsole();
