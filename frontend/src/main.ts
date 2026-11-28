import { onUnauthenticated } from "./api";
import { mountApp } from "./app";
import { loadMe, runTokenLogin, showLogin, showSetup, showTotpEnrollment, takeFragmentToken } from "./auth";
import { setLanguage, getLanguage, t } from "./i18n";

let unmountApp: (() => void) | null = null;

function root(): HTMLElement {
  const app = document.getElementById("app");
  if (app === null) throw new Error("#app missing");
  return app;
}

function goHome(): void {
  history.replaceState(null, "", new URL(".", document.baseURI).pathname);
  void start();
}

async function start(): Promise<void> {
  unmountApp?.();
  unmountApp = null;
  const container = root();
  container.replaceChildren(document.createTextNode(t("loading")));
  const me = await loadMe();
  if (me === null) {
    showLogin(container, () => void start());
    return;
  }
  if (me.restricted) {
    showTotpEnrollment(container, me, () => void start());
    return;
  }
  unmountApp = mountApp(container, me, {
    // The app disposes itself before calling this; cancelling mounts it again.
    enrollTotp: () => showTotpEnrollment(container, me, () => void start(), () => void start()),
    signedOut: () => void start(),
  });
}

function route(): void {
  const path = window.location.pathname;
  if (path.endsWith("/setup")) {
    const token = takeFragmentToken("t");
    showSetup(root(), token, goHome);
    return;
  }
  if (path.endsWith("/login") && window.location.hash.length > 1) {
    const token = takeFragmentToken("token");
    runTokenLogin(root(), token, goHome, goHome);
    return;
  }
  void start();
}

document.addEventListener("DOMContentLoaded", () => {
  setLanguage(getLanguage());
  onUnauthenticated(() => {
    // Session ended (timeout, logout elsewhere, OP status revoked): back to the login form once.
    if (unmountApp !== null) {
      unmountApp();
      unmountApp = null;
      showLogin(root(), () => void start());
    }
  });
  route();
});
