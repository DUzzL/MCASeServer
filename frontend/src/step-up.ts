// Password prompt for scripts: scripts run arbitrary code on the server, so the server only accepts them when the
// session confirmed its password (and TOTP code) recently. This view shows the warning and calls the existing endpoint
// POST /api/auth/step-up; it contains no authentication logic. The secrets are cleared from the inputs as soon as the
// request is sent and are never stored.

import { post } from "./api";
import { button, el, field, input } from "./dom";
import { fill } from "./format";
import { errorText, t } from "./i18n";

export interface StepUpOptions {
  /** Whether the user has a second factor (the code field is only shown then). */
  totpEnabled: boolean;
  /** The confirmation worked; the caller retries what was refused. */
  onDone: () => void;
  /** Label of the confirm button (defaults to the plain confirm text). */
  confirmLabel?: string;
}

export interface StepUpPrompt {
  element: HTMLElement;
  /** Moves the focus to the password field. */
  focus: () => void;
}

/** The strong warning about scripts, shown wherever a script can be entered. */
export function scriptWarning(): HTMLElement {
  return el("div", { className: "flow-backup flow-strong", attrs: { role: "note" } }, el("strong", { text: t("scriptWarnTitle") }), el("p", { text: t("scriptWarnText") }));
}

/** Warning plus a password (and TOTP) form that confirms the session for scripts. */
export function createStepUpPrompt(options: StepUpOptions): StepUpPrompt {
  const password = input("password", "stepup-password", "current-password", { required: "", maxlength: "1024" });
  const totp = options.totpEnabled ? input("text", "stepup-totp", "one-time-code", { inputmode: "numeric", pattern: "[0-9]{6}", maxlength: "6", required: "" }) : null;
  const errorLine = el("p", { className: "error", attrs: { role: "alert" } });
  const confirm = button(options.confirmLabel ?? t("stepUpConfirm"), () => undefined, { type: "submit" });
  let submitting = false;

  const refresh = (): void => {
    const complete = password.value !== "" && (totp === null || /^[0-9]{6}$/.test(totp.value.trim()));
    confirm.disabled = submitting || !complete;
    password.disabled = submitting;
    if (totp !== null) totp.disabled = submitting;
  };
  for (const control of totp === null ? [password] : [password, totp]) control.addEventListener("input", refresh);

  const form = el(
    "form",
    { className: "flow-form step-up-form", attrs: { autocomplete: "off" } },
    el("h4", { className: "flow-subtitle", text: t("stepUpTitle") }),
    el("p", { className: "hint", text: t("stepUpText") }),
    field(t("password"), password),
    ...(totp === null ? [] : [field(t("flowTotp"), totp)]),
    errorLine,
    el("div", { className: "button-row" }, confirm),
  );
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    if (confirm.disabled) return;
    const pw = password.value;
    const code = totp === null ? "" : totp.value.trim();
    // The secrets are cleared right away; they are not kept longer than the request needs.
    password.value = "";
    if (totp !== null) totp.value = "";
    submitting = true;
    errorLine.textContent = "";
    refresh();
    void post<unknown>("/api/auth/step-up", { password: pw, totp: code }).then((result) => {
      submitting = false;
      if (!form.isConnected) return;
      if (result.ok) {
        refresh();
        options.onDone();
        return;
      }
      const base = errorText(result.error.code);
      errorLine.textContent = result.error.code === "rate_limited" && result.error.retryAfterSeconds > 0 ? base + " " + fill(t("flowRetryIn"), { seconds: result.error.retryAfterSeconds }) : base;
      refresh();
      password.focus();
    });
  });
  refresh();
  return { element: el("div", { className: "step-up" }, scriptWarning(), form), focus: () => password.focus() };
}
