/* The administration console against the role-gated /v1/dashboard/admin/* API.
 * The gate below is convenience; every admin endpoint re-checks the role server-side. */
"use strict";

const $ = (id) => document.getElementById(id);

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

function setStatus(text) {
  $("admin-status").textContent = text;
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

async function refreshAdmin() {
  const data = await api("/admin/users");
  $("signup-switch").checked = data.signupOpen;
  $("count-users").textContent = data.users.length;
  $("count-steps").textContent = data.users.reduce((sum, u) => sum + u.stepsToday, 0);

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
    tierSelect.addEventListener("change", async () => {
      await api("/admin/set-tier", { method: "POST", body: { email: u.email, tier: tierSelect.value } });
      setStatus("tier for " + u.email + " → " + tierSelect.value);
    });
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
    roleSelect.addEventListener("change", async () => {
      await api("/admin/set-role", { method: "POST", body: { email: u.email, role: roleSelect.value } });
      setStatus(u.email + " is now " + roleSelect.value);
    });
    role.append(roleSelect);

    const steps = document.createElement("td");
    steps.className = "mono";
    steps.textContent = u.stepsToday;

    const actions = document.createElement("td");
    const toggle = document.createElement("button");
    toggle.className = "small " + (u.status === "active" ? "danger" : "ghost");
    toggle.textContent = u.status === "active" ? "Pause" : "Activate";
    toggle.addEventListener("click", async () => {
      await api("/admin/set-status", {
        method: "POST",
        body: { email: u.email, status: u.status === "active" ? "paused" : "active" },
      });
      await refreshAdmin();
    });
    actions.append(toggle);

    row.append(email, tierCell, status, role, steps, actions);
    body.append(row);
  });
}

$("signup-switch").addEventListener("change", async (event) => {
  await api("/admin/signup-switch", { method: "POST", body: { open: event.target.checked } });
  setStatus("sign-up " + (event.target.checked ? "open" : "closed"));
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
