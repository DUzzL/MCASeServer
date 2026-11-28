package de.mcaseserver.web.http;

import java.util.HashMap;
import java.util.Map;

/**
 * Exact-match routing table. Every route declares its access level explicitly; there is no implicit public route.
 * Anything not registered is answered with 404 by the dispatcher.
 */
public final class Router {
	/** Who may call a route. */
	public enum Access {
		/** No session needed (login, setup, static assets). */
		PUBLIC,
		/** Valid, unrestricted session needed. */
		SESSION,
		/** Valid session, also allowed while the session is restricted (mandatory TOTP enrollment). */
		SESSION_ALLOW_RESTRICTED
	}

	/** Handles a request that already passed all policy checks. */
	@FunctionalInterface
	public interface Handler {
		Response handle(Request request) throws Exception;
	}

	/**
	 * A route. Passive routes (background polling) do not extend the session's idle timer, so an open browser tab
	 * that only polls still logs out after the idle timeout.
	 */
	record Route(String method, String path, Access access, boolean passive, Handler handler) {
	}

	private final Map<String, Route> routes = new HashMap<>();

	public Router add(String method, String path, Access access, Handler handler) {
		return add(method, path, access, false, handler);
	}

	/** GET route used for background polling; see {@link Route}. */
	public Router getPassive(String path, Access access, Handler handler) {
		return add("GET", path, access, true, handler);
	}

	private Router add(String method, String path, Access access, boolean passive, Handler handler) {
		if (!method.equals("GET") && !method.equals("POST")) {
			throw new IllegalArgumentException("unsupported method " + method);
		}
		String key = method + " " + path;
		if (routes.putIfAbsent(key, new Route(method, path, access, passive, handler)) != null) {
			throw new IllegalStateException("duplicate route " + key);
		}
		return this;
	}

	public Router get(String path, Access access, Handler handler) {
		return add("GET", path, access, handler);
	}

	public Router post(String path, Access access, Handler handler) {
		return add("POST", path, access, handler);
	}

	/** HEAD is served by the GET route. */
	Route find(String method, String path) {
		return routes.get(("HEAD".equals(method) ? "GET" : method) + " " + path);
	}

	boolean hasPath(String path) {
		return routes.containsKey("GET " + path) || routes.containsKey("POST " + path);
	}
}
