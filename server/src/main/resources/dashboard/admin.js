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
    throw new Error(error.error ? error.error.class : String(response.status));
  }
  return response.json();
}

function showGate(message, withForm = true) {
  $("gate").hidden = false;
  $("admin").hidden = true;
  $("logout").hidden = true;
  $("gate-text").textContent = message;
  $("gate-text").hidden = !message;
  $("gate-form").hidden = !withForm;
}

function showAdmin() {
  $("gate").hidden = true;
  $("admin").hidden = false;
  $("logout").hidden = false;
}

async function loadAdmin() {
  try {
    const me = await api("/me");
    if (me.role !== "admin") {
      showGate("Signed in as " + me.email + " — this account is not an administrator.", false);
      return;
    }
    $("logout").textContent = "Sign out (" + me.email + ")";
    showAdmin();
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

    row.append(email, tierCell, status, role, steps, actions);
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
