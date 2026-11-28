// Authentication views: password login, setup link, one-time in-game link and TOTP enrollment.
// Tokens from links travel in the URL fragment (never sent to servers or proxies); they are read once and removed
// from the address bar immediately.

import { get, post, setCsrfToken, type Me, type SessionGrant } from "./api";
import { button, clear, el, field, input } from "./dom";
import { errorText, t } from "./i18n";

const TOKEN_PATTERN = /^[A-Za-z0-9_-]{43}$/;

/** Reads a token from the fragment (#t=... or #token=...) and strips the fragment from the address bar. */
export function takeFragmentToken(name: string): string | null {
  const fragment = window.location.hash.startsWith("#") ? window.location.hash.slice(1) : "";
  history.replaceState(null, "", window.location.pathname + window.location.search);
  const params = new URLSearchParams(fragment);
  const value = params.get(name);
  return value !== null && TOKEN_PATTERN.test(value) ? value : null;
}

function errorBox(): HTMLParagraphElement {
  return el("p", { className: "error", attrs: { role: "alert", "aria-live": "assertive" } });
}

function card(title: string, ...children: Node[]): HTMLElement {
  return el("section", { className: "card" }, el("h1", { text: title }), ...children);
}

/** Shows the login form; calls onSuccess after a session was created. */
export function showLogin(root: HTMLElement, onSuccess: () => void): void {
  clear(root);
  const name = input("text", "name", "username", { maxlength: "16", required: "", autocapitalize: "off", spellcheck: "false" });
  const password = input("password", "password", "current-password", { maxlength: "128", required: "" });
  const totp = input("text", "totp", "one-time-code", { inputmode: "numeric", pattern: "[0-9]{6}", maxlength: "6" });
  const error = errorBox();
  const submit = el("button", { text: t("loginButton"), attrs: { type: "submit" } });
  const form = el("form", { className: "auth-form" }, field(t("playerName"), name), field(t("password"), password),
    field(t("totpCode"), totp), error, submit);
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    submit.disabled = true;
    error.textContent = "";
    void post<SessionGrant>("/api/auth/login", {
      name: name.value.trim(),
      password: password.value,
      totp: totp.value.trim(),
    }).then((result) => {
      submit.disabled = false;
      password.value = "";
      totp.value = "";
      if (result.ok) {
        setCsrfToken(result.data.csrf);
        onSuccess();
      } else {
        error.textContent = errorText(result.error.code);
      }
    });
  });
  root.append(card(t("loginTitle"), form));
  name.focus();
}

/** Shows the setup form for a token from /mcaseserver setup. */
export function showSetup(root: HTMLElement, token: string | null, onSuccess: () => void): void {
  clear(root);
  if (token === null) {
    root.append(card(t("setupTitle"), el("p", { className: "error", text: t("setupNoToken") })));
    return;
  }
  const password = input("password", "new-password", "new-password", { minlength: "12", maxlength: "128", required: "" });
  const repeat = input("password", "repeat-password", "new-password", { minlength: "12", maxlength: "128", required: "" });
  const error = errorBox();
  const submit = el("button", { text: t("setupButton"), attrs: { type: "submit" } });
  const form = el("form", { className: "auth-form" }, el("p", { text: t("setupIntro") }),
    field(t("password"), password), field(t("passwordRepeat"), repeat), error, submit);
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    error.textContent = "";
    if (password.value !== repeat.value) {
      error.textContent = t("err_password_mismatch");
      return;
    }
    submit.disabled = true;
    void post<SessionGrant>("/api/auth/setup", { token, password: password.value }).then((result) => {
      submit.disabled = false;
      if (result.ok) {
        password.value = "";
        repeat.value = "";
        setCsrfToken(result.data.csrf);
        onSuccess();
      } else {
        error.textContent = errorText(result.error.code);
      }
    });
  });
  root.append(card(t("setupTitle"), form));
  password.focus();
}

/** Redeems a one-time login token from /mcaseserver login. */
export function runTokenLogin(root: HTMLElement, token: string | null, onSuccess: () => void, onFailure: () => void): void {
  clear(root);
  const status = el("p", { text: t("tokenLoginRunning"), attrs: { role: "status" } });
  root.append(card(t("tokenLoginTitle"), status));
  if (token === null) {
    status.textContent = errorText("token_invalid");
    window.setTimeout(onFailure, 2500);
    return;
  }
  void post<SessionGrant>("/api/auth/token-login", { token }).then((result) => {
    if (result.ok) {
      setCsrfToken(result.data.csrf);
      onSuccess();
    } else {
      status.textContent = errorText(result.error.code);
      window.setTimeout(onFailure, 2500);
    }
  });
}

interface TotpBegin {
  secret: string;
  uri: string;
  qrSvg: string;
}

/**
 * TOTP enrollment. The QR code SVG is shown via an <img> data URL, so it can never execute script.
 *
 * @param onCancel back to the map; omitted when two-factor sign-in is mandatory (nothing else is allowed then)
 */
export function showTotpEnrollment(root: HTMLElement, me: Me, onDone: () => void, onCancel?: () => void): void {
  clear(root);
  const error = errorBox();
  const body = el("div");
  const section = card(t("totpTitle"), body, error);
  root.append(section);
  if (me.totpRequired) body.append(el("p", { className: "hint", text: t("totpRequiredHint") }));
  const cancel = onCancel === undefined ? null : button(t("cancel"), onCancel);
  if (cancel !== null) section.append(el("div", { className: "auth-actions" }, cancel));
  void post<TotpBegin>("/api/me/totp/begin").then((result) => {
    if (!result.ok) {
      error.textContent = errorText(result.error.code);
      return;
    }
    const svg = result.data.qrSvg;
    const img = el("img", {
      className: "qr",
      attrs: { alt: "QR", width: "220", height: "220", src: "data:image/svg+xml;base64," + btoa(svg) },
    });
    const secret = el("code", { className: "secret", text: result.data.secret });
    const code = input("text", "totp", "one-time-code", { inputmode: "numeric", pattern: "[0-9]{6}", maxlength: "6", required: "" });
    const submit = el("button", { text: t("totpConfirm"), attrs: { type: "submit" } });
    // The cancel button moves next to the submit button once the form exists.
    const actions = el("div", { className: "auth-actions" }, submit);
    if (cancel !== null) {
      cancel.parentElement?.remove();
      actions.append(cancel);
    }
    const form = el("form", { className: "auth-form" }, field(t("totpEnrollCode"), code), actions);
    form.addEventListener("submit", (event) => {
      event.preventDefault();
      submit.disabled = true;
      error.textContent = "";
      void post<SessionGrant>("/api/me/totp/confirm", { code: code.value.trim() }).then((confirm) => {
        submit.disabled = false;
        if (confirm.ok) {
          setCsrfToken(confirm.data.csrf);
          onDone();
        } else {
          error.textContent = errorText(confirm.error.code);
        }
      });
    });
    body.append(el("p", { text: t("totpIntro") }), img, el("p", {}, el("span", { text: t("totpSecret") + ": " }), secret), form);
    code.focus();
  });
}

/** Loads the current account; null if not signed in. */
export async function loadMe(): Promise<Me | null> {
  const result = await get<Me>("/api/me");
  if (!result.ok) return null;
  setCsrfToken(result.data.csrf);
  return result.data;
}

export async function logout(): Promise<void> {
  await post("/api/auth/logout");
  setCsrfToken("");
}
