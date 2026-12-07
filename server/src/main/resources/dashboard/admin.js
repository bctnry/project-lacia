/* The administration console against the role-gated /v1/dashboard/admin/* API.
 * The gate below is convenience; every admin endpoint re-checks the role server-side.
 *
 * Every control writes immediately, which is why every control also reports back:
 * a toast confirms or names the failure, and a failed write re-reads the store so
 * the table never keeps a value the server refused. "Reload from server" re-reads
 * on demand, for changes made elsewhere. */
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

function setStatus(text) {
  $("admin-status").textContent = text;
}

async function api(path, options = {}) {
  const response = await fetch("/v1/dashboard" + path, {
    method: options.method || "GET",
    headers: options.body ? { "Content-Type": "application/json" } : undefined,
    body: options.body ? JSON.stringify(options.body) : undefined,
    credentials: "same-origin",
  });
  if (response.status === 401 && !options.quiet) showGate("Sign in to continue.");
  if (response.status === 403 && !options.quiet) showGate("This account is not an administrator.", false);
  if (!response.ok) {
    const error = await response.json().catch(() => ({ error: { class: "unknown" } }));
    if (error.error && error.error.detail) throw new Error(error.error.detail);
    throw new Error(error.error ? error.error.class : String(response.status));
  }
  return response.json();
}

function showGate(message, withForm = true) {
  $("gate").hidden = false;
  $("admin").hidden = true;
  $("nav").hidden = true;
  $("logout").hidden = true;
  $("gate-text").textContent = message;
  $("gate-text").hidden = !message;
  $("gate-form").hidden = !withForm;
}

function showAdmin() {
  $("gate").hidden = true;
  $("admin").hidden = false;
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
  if (name === "server") {
    refreshServer().catch((error) => toast("could not read server settings: " + error.message, true));
  }
}

document.querySelectorAll("#nav .tab").forEach((tab) => {
  tab.addEventListener("click", () => activateView(tab.dataset.view));
});

async function loadAdmin() {
  try {
    const me = await api("/me");
    if (me.role !== "admin") {
      showGate("Signed in as " + me.email + " — this account is not an administrator.", false);
      return;
    }
    $("logout").textContent = "Sign out (" + me.email + ")";
    showAdmin();
    activateView("overview");
    await refreshAdmin();
  } catch (error) {
    if (error.message !== "auth") showGate("error: " + error.message, false);
  }
}

/* Reads the store and repaints. Returns false when the session or role is gone. */
async function refreshAdmin() {
  let data;
  try {
    data = await api("/admin/users");
  } catch (error) {
    if (error.message === "auth" || error.message === "forbidden") return false;
    toast("could not read the accounts: " + error.message, true);
    return false;
  }
  $("signup-switch").checked = data.signupOpen;
  $("signup-note").textContent = data.signupOpen
    ? "Open: anyone can create an account, starting on the " + data.defaultTier + " tier."
    : "Closed: new accounts can only be minted from the admin CLI.";
  $("count-users").textContent = data.users.length;
  $("count-steps").textContent = data.users.reduce((sum, u) => sum + u.stepsToday, 0);
  $("loaded-at").textContent = "as of " + new Date().toLocaleTimeString();
  setStatus("changes save as you make them");
  paintRows(data);
  return true;
}

function paintRows(data) {
  const body = $("admin-rows");
  body.replaceChildren();
  data.users.forEach((u) => {
    const row = document.createElement("tr");

    const email = document.createElement("td");
    email.className = "mono";
    email.textContent = u.email;

    const verified = document.createElement("td");
    const verifiedBadge = document.createElement("span");
    verifiedBadge.className = "badge " + (u.emailVerified ? "ok" : "paused");
    verifiedBadge.textContent = u.emailVerified ? "yes" : "no";
    verified.append(verifiedBadge);

    const tierCell = document.createElement("td");
    const tierSelect = document.createElement("select");
    data.tiers.forEach((t) => {
      const opt = document.createElement("option");
      opt.value = t;
      opt.textContent = t;
      if (t === u.tier) opt.selected = true;
      tierSelect.append(opt);
    });
    tierSelect.addEventListener("change", () => write({
      path: "/admin/set-tier",
      body: { email: u.email, tier: tierSelect.value },
      success: "tier for " + u.email + " → " + tierSelect.value,
      control: tierSelect,
    }));
    tierCell.append(tierSelect);

    const status = document.createElement("td");
    const statusBadge = document.createElement("span");
    statusBadge.className = "badge " + (u.status === "active" ? "ok" : "paused");
    statusBadge.textContent = u.status;
    status.append(statusBadge);

    const role = document.createElement("td");
    const roleSelect = document.createElement("select");
    ["user", "admin"].forEach((r) => {
      const opt = document.createElement("option");
      opt.value = r;
      opt.textContent = r;
      if (r === u.role) opt.selected = true;
      roleSelect.append(opt);
    });
    roleSelect.addEventListener("change", () => write({
      path: "/admin/set-role",
      body: { email: u.email, role: roleSelect.value },
      success: u.email + " is now " + roleSelect.value,
      control: roleSelect,
    }));
    role.append(roleSelect);

    const steps = document.createElement("td");
    steps.className = "mono";
    steps.textContent = u.stepsToday;

    const actions = document.createElement("td");
    const toggle = document.createElement("button");
    toggle.className = "small " + (u.status === "active" ? "danger" : "ghost");
    toggle.textContent = u.status === "active" ? "Pause" : "Activate";
    toggle.addEventListener("click", () => write({
      path: "/admin/set-status",
      body: { email: u.email, status: u.status === "active" ? "paused" : "active" },
      success: u.email + " is now " + (u.status === "active" ? "paused" : "active"),
      control: toggle,
      repaint: true,
    }));
    actions.append(toggle);

    row.append(email, verified, tierCell, status, role, steps, actions);
    body.append(row);
  });
}

/* One write with a visible outcome. On failure the control is repainted from the
 * store, so a refused change cannot leave the table showing a value that is not
 * actually stored. */
async function write({ path, body, success, control, repaint = false }) {
  control.disabled = true;
  try {
    const result = await api(path, { method: "POST", body });
    if (result && result.updated === false) {
      throw new Error("the server did not apply it (unknown account or invalid value)");
    }
    toast(success);
    if (repaint) {
      await refreshAdmin();
    } else {
      setStatus(success);
    }
  } catch (error) {
    toast("change failed: " + error.message + " — reloaded the stored state", true);
    await refreshAdmin();
  } finally {
    control.disabled = false;
  }
}

$("reload").addEventListener("click", async () => {
  const button = $("reload");
  button.disabled = true;
  button.textContent = "Reloading…";
  const ok = await refreshAdmin();
  button.disabled = false;
  button.textContent = "Reload from server";
  if (ok) toast("reloaded from the server.");
});

$("signup-switch").addEventListener("change", async (event) => {
  const wanted = event.target.checked;
  const control = event.target;
  control.disabled = true;
  try {
    const result = await api("/admin/signup-switch", { method: "POST", body: { open: wanted } });
    toast("sign-up is now " + (result.open ? "open" : "closed") + ".");
    event.target.checked = result.open;
  } catch (error) {
    toast("could not change sign-up: " + error.message + " — reloaded the stored state", true);
    await refreshAdmin();
  } finally {
    control.disabled = false;
  }
});

/* --- server settings ---------------------------------------------------------- */

let serverPayload = null;

function paintServer(payload) {
  serverPayload = payload;
  const model = payload.model;
  $("server-model-source").textContent = model ? model.source : "none";
  $("server-model-baseurl").value = model ? model.baseUrl : "";
  $("server-model-name").value = model ? model.model : "";
  $("server-model-apikey").value = "";
  $("server-model-apikey").placeholder = model && model.hasApiKey
    ? "a key is set — leave empty to keep it"
    : "unchanged when left empty";
  $("server-model-status").textContent = model
    ? ""
    : "No server default is stored; devices with no personal credential answer modelConfigMissing.";
  $("server-model-status").className = "notice";

  $("tiers-input").value = payload.tiers.map((tier) => tier.name + ":" + tier.dailyQuota).join(",");
  const select = $("default-tier");
  select.replaceChildren();
  payload.tiers.forEach((tier) => {
    const option = document.createElement("option");
    option.value = tier.name;
    option.textContent = tier.name;
    if (tier.name === payload.defaultTier) option.selected = true;
    select.append(option);
  });

  const facts = $("env-list");
  facts.replaceChildren();
  const labels = {
    port: "port",
    bind: "bind address",
    database: "database",
    episodesDir: "episodes dir",
    workers: "worker threads",
    trustProxy: "trust proxy",
    tokenSource: "device token",
    vaultKey: "vault key",
    signupSeed: "sign-up default",
  };
  Object.keys(labels).forEach((key) => {
    const term = document.createElement("dt");
    term.textContent = labels[key];
    const value = document.createElement("dd");
    value.className = "mono";
    value.textContent = payload.environment[key] === null ? "—" : String(payload.environment[key]);
    facts.append(term, value);
  });
}

async function refreshServer() {
  paintServer(await api("/admin/server"));
}

function setModelStatus(text, isError) {
  $("server-model-status").textContent = text;
  $("server-model-status").className = "notice " + (isError ? "error" : "ok");
}

$("server-model-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const button = event.submitter;
  if (button) button.disabled = true;
  try {
    const payload = await api("/admin/server/model", {
      method: "POST",
      body: {
        baseUrl: $("server-model-baseurl").value,
        model: $("server-model-name").value,
        apiKey: $("server-model-apikey").value,
      },
    });
    paintServer(payload);
    toast("server default model saved.");
  } catch (error) {
    setModelStatus("save failed: " + error.message, true);
  } finally {
    if (button) button.disabled = false;
  }
});

$("server-model-test").addEventListener("click", async () => {
  const button = $("server-model-test");
  button.disabled = true;
  setModelStatus("testing…", false);
  try {
    const result = await api("/admin/server/model/test", {
      method: "POST",
      body: {
        baseUrl: $("server-model-baseurl").value,
        model: $("server-model-name").value,
        apiKey: $("server-model-apikey").value,
      },
    });
    setModelStatus("provider answered in " + result.latencyMs + " ms", false);
  } catch (error) {
    setModelStatus("test failed: " + error.message, true);
  } finally {
    button.disabled = false;
  }
});

$("server-model-delete").addEventListener("click", async () => {
  const button = $("server-model-delete");
  button.disabled = true;
  try {
    paintServer(await api("/admin/server/model/delete", { method: "POST" }));
    toast("reverted to the environment default.");
  } catch (error) {
    setModelStatus("could not revert: " + error.message, true);
  } finally {
    button.disabled = false;
  }
});

function setTiersStatus(text, isError) {
  $("tiers-status").textContent = text;
  $("tiers-status").className = "notice " + (isError ? "error" : "ok");
}

$("tiers-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const button = event.submitter;
  const raw = $("tiers-input").value.trim();
  const tiers = raw.split(",").map((entry) => entry.trim()).filter(Boolean).map((entry) => {
    const split = entry.lastIndexOf(":");
    return split > 0
      ? { name: entry.slice(0, split).trim(), dailyQuota: Number(entry.slice(split + 1).trim()) }
      : { name: "", dailyQuota: NaN };
  });
  if (tiers.length === 0 || tiers.some((tier) => !tier.name || !Number.isInteger(tier.dailyQuota))) {
    setTiersStatus("use name:quota pairs, e.g. free:200,standard:2000", true);
    return;
  }
  if (button) button.disabled = true;
  setTiersStatus("saving…", false);
  try {
    paintServer(await api("/admin/tiers", {
      method: "POST",
      body: { tiers, defaultTier: $("default-tier").value },
    }));
    setTiersStatus("plan saved.", false);
    toast("tier plan saved — quotas apply from the next request.");
    await refreshAdmin();
  } catch (error) {
    setTiersStatus("save failed: " + error.message, true);
  } finally {
    if (button) button.disabled = false;
  }
});

$("gate-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  $("gate-error").textContent = "";
  try {
    await api("/login", {
      method: "POST",
      body: { email: $("gate-email").value, password: $("gate-password").value },
      quiet: true,
    });
    await loadAdmin();
  } catch (error) {
    $("gate-error").textContent = error.message === "auth" ? "wrong email or password" : "error: " + error.message;
  }
});

$("logout").addEventListener("click", async () => {
  await api("/logout", { method: "POST" });
  showGate("Signed out.");
});

loadAdmin();
