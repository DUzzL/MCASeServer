// API client. All requests are same-origin with relative URLs; state-changing requests carry the CSRF token in a
// header. The token is kept in memory only (never in storage) and replaced whenever the server issues a new session.

export interface ApiError {
  status: number;
  code: string;
  retryAfterSeconds: number;
}

export type ApiResult<T> = { ok: true; status: number; data: T } | { ok: false; error: ApiError };

let csrfToken = "";
const unauthenticatedListeners: Array<() => void> = [];

export function setCsrfToken(token: string): void {
  csrfToken = token;
}

/** Called when any request is answered with 401 (session gone: logout, timeout, OP status lost). */
export function onUnauthenticated(listener: () => void): void {
  unauthenticatedListeners.push(listener);
}

/** Resolves API paths against the panel's base, so it also works behind a reverse proxy under a sub-path. */
function apiUrl(path: string): string {
  return new URL(path.replace(/^\//, ""), new URL(".", document.baseURI)).toString();
}

async function parse<T>(response: Response): Promise<ApiResult<T>> {
  if (response.status === 401) {
    for (const listener of unauthenticatedListeners) listener();
  }
  let body: unknown = null;
  const type = response.headers.get("content-type") ?? "";
  if (type.startsWith("application/json")) {
    try {
      body = await response.json();
    } catch {
      body = null;
    }
  }
  if (response.ok) {
    return { ok: true, status: response.status, data: body as T };
  }
  const code =
    body !== null && typeof body === "object" && "error" in body && typeof body.error === "string"
      ? body.error
      : "http_" + String(response.status);
  const retry = Number.parseInt(response.headers.get("retry-after") ?? "0", 10);
  return { ok: false, error: { status: response.status, code, retryAfterSeconds: Number.isNaN(retry) ? 0 : retry } };
}

export async function get<T>(path: string, signal?: AbortSignal): Promise<ApiResult<T>> {
  try {
    const response = await fetch(apiUrl(path), {
      method: "GET",
      credentials: "same-origin",
      cache: "no-store",
      headers: { Accept: "application/json" },
      ...(signal === undefined ? {} : { signal }),
    });
    return await parse<T>(response);
  } catch {
    return { ok: false, error: { status: 0, code: "network_error", retryAfterSeconds: 0 } };
  }
}

export async function post<T>(path: string, body: object = {}): Promise<ApiResult<T>> {
  try {
    const response = await fetch(apiUrl(path), {
      method: "POST",
      credentials: "same-origin",
      cache: "no-store",
      headers: {
        Accept: "application/json",
        "Content-Type": "application/json",
        "X-CSRF-Token": csrfToken,
      },
      body: JSON.stringify(body),
    });
    return await parse<T>(response);
  } catch {
    return { ok: false, error: { status: 0, code: "network_error", retryAfterSeconds: 0 } };
  }
}

/** URL for binary GET resources such as tiles (session cookie is sent automatically). */
export function resourceUrl(path: string, params: Record<string, string | number>): string {
  const url = new URL(apiUrl(path));
  for (const [key, value] of Object.entries(params)) {
    url.searchParams.set(key, String(value));
  }
  return url.toString();
}

export interface Me {
  uuid: string;
  name: string;
  permissionLevel: number;
  hasPassword: boolean;
  totpEnabled: boolean;
  totpRequired: boolean;
  restricted: boolean;
  loginMethod: string;
  csrf: string;
  warnings: string[];
}

export interface SessionGrant {
  ok: boolean;
  csrf: string;
  totpEnrollmentRequired: boolean;
}
