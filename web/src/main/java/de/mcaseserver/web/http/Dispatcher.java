package de.mcaseserver.web.http;

import de.mcaseserver.web.auth.AuthService;
import de.mcaseserver.web.auth.SecureTokens;
import de.mcaseserver.web.auth.Session;
import de.mcaseserver.web.auth.SessionManager;
import de.mcaseserver.web.config.Cidr;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The single policy gate in front of every route. Order of checks:
 * <ol>
 *   <li>request line sanity (method, path characters, length)</li>
 *   <li>client resolution (trusted proxies) and IP allowlist</li>
 *   <li>Host allowlist (DNS rebinding)</li>
 *   <li>route lookup (unknown path: 404, wrong method: 405)</li>
 *   <li>transport policy (HTTPS required except loopback, unless explicitly allowed)</li>
 *   <li>Origin check for every POST, JSON content type for API POSTs</li>
 *   <li>session, operator status and CSRF token for every non-public route (default deny)</li>
 * </ol>
 * Security headers are added to every response, including errors.
 */
public final class Dispatcher {
	private static final Logger LOGGER = LoggerFactory.getLogger("MCASeServer");

	public static final String COOKIE_SECURE = "__Host-mcase_session";
	public static final String COOKIE_INSECURE = "mcase_session";
	static final String CSRF_HEADER = "x-csrf-token";

	private static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; "
			+ "font-src 'self'; connect-src 'self'; worker-src 'self'; frame-ancestors 'none'; base-uri 'none'; "
			+ "form-action 'self'";
	private static final int MAX_PATH = 256;

	private final HttpSettings settings;
	private final Router router;
	private final StaticAssets assets;
	private final AuthService auth;
	private final SessionManager sessions;
	private final ProxyResolver proxies;
	private final Set<String> configuredHosts;
	private final Set<String> loopbackHosts;
	private final AtomicBoolean untrustedProxyWarned = new AtomicBoolean();

	public Dispatcher(HttpSettings settings, Router router, StaticAssets assets, AuthService auth) {
		this.settings = settings;
		this.router = router;
		this.assets = assets;
		this.auth = auth;
		this.sessions = auth.sessions();
		this.proxies = new ProxyResolver(settings.trustedProxies());
		this.configuredHosts = configuredHosts(settings);
		this.loopbackHosts = Set.of("localhost:" + settings.port(), "127.0.0.1:" + settings.port(),
				"[::1]:" + settings.port());
	}

	/** Host values accepted from non-loopback clients: public base URL host plus configured extra hosts. */
	private static Set<String> configuredHosts(HttpSettings settings) {
		Set<String> hosts = new HashSet<>();
		if (!settings.publicBaseUrl().isEmpty()) {
			try {
				URI uri = new URI(settings.publicBaseUrl());
				hosts.add(hostKey(uri.getHost(), uri.getPort(), uri.getScheme()));
			} catch (URISyntaxException | RuntimeException e) {
				LOGGER.warn("Ignoring invalid publicBaseUrl for host checks");
			}
		}
		for (String host : settings.allowedHosts()) {
			hosts.add(host.toLowerCase(Locale.ROOT));
		}
		return Set.copyOf(hosts);
	}

	/** Normalized host key: {@code host} for default ports, else {@code host:port}. */
	private static String hostKey(String host, int port, String scheme) {
		String h = host.toLowerCase(Locale.ROOT);
		boolean defaultPort = port == -1 || ("https".equalsIgnoreCase(scheme) && port == 443)
				|| ("http".equalsIgnoreCase(scheme) && port == 80);
		return defaultPort ? h : h + ":" + port;
	}

	public Response dispatch(Request request) {
		Response response;
		try {
			response = handle(request);
		} catch (BadRequestException e) {
			response = Response.error(400, "bad_request");
		} catch (Exception e) {
			// Never leak details; log the type only (request content may be sensitive).
			LOGGER.error("Panel request handler failed: {} {}", request.method(), request.path(), e);
			response = Response.error(500, "internal_error");
		}
		return withSecurityHeaders(request, response);
	}

	private Response handle(Request request) throws Exception {
		String method = request.method();
		if (!method.equals("GET") && !method.equals("HEAD") && !method.equals("POST")) {
			return Response.error(405, "method_not_allowed").closeConnection();
		}
		if (!isSanePath(request.path())) {
			return Response.error(400, "bad_path").closeConnection();
		}

		proxies.resolve(request);
		InetAddress clientAddress = IpLiterals.parse(request.client().ip());
		if (!settings.ipAllowlist().isEmpty() && !matchesAny(settings.ipAllowlist(), clientAddress)) {
			return Response.error(403, "forbidden").closeConnection();
		}
		boolean peerLoopback = IpLiterals.isLoopback(request.peer());
		if (request.forwarded() && peerLoopback && !proxies.isTrusted(request.peer())
				&& untrustedProxyWarned.compareAndSet(false, true)) {
			LOGGER.warn("MCASeServer: received X-Forwarded-* headers from {} which is not in network.trustedProxies. "
					+ "If a reverse proxy runs on this host, add it to trustedProxies; until then all such requests "
					+ "are treated as plain HTTP from a remote client.", request.peer().getHostAddress());
		}

		String host = request.header("host");
		if (!isAllowedHost(host, peerLoopback && !request.forwarded())) {
			return Response.error(421, "misdirected_request").closeConnection();
		}

		Router.Route route = router.find(method, request.path());
		if (route == null) {
			if (router.hasPath(request.path())) {
				return Response.error(405, "method_not_allowed");
			}
			StaticAssets.Asset asset = method.equals("POST") ? null : assets.get(request.path());
			if (asset == null) {
				return Response.error(404, "not_found");
			}
			return serveAsset(request, asset);
		}

		boolean api = request.path().startsWith("/api/");
		boolean loopbackExempt = peerLoopback && !request.forwarded()
				&& (method.equals("GET") || method.equals("HEAD") || isLoopbackOrigin(originOf(request)));
		boolean transportOk = request.secure() || loopbackExempt || settings.allowInsecureHttp();
		if (!transportOk) {
			if (api) {
				return Response.error(403, "https_required");
			}
			return insecureNotice();
		}

		// Browsers mark requests from other sites (also sibling subdomains): API reads never come from there.
		String fetchSite = request.header("sec-fetch-site");
		if (api && fetchSite != null && (fetchSite.equals("cross-site") || fetchSite.equals("same-site"))) {
			return Response.error(403, "cross_site_request");
		}

		if (method.equals("POST")) {
			if (!isAllowedOrigin(originOf(request), request.secure(), peerLoopback && !request.forwarded())) {
				return Response.error(403, "origin_rejected");
			}
			String contentType = request.header("content-type");
			if (api && (contentType == null
					|| !contentType.toLowerCase(Locale.ROOT).startsWith("application/json"))) {
				return Response.error(415, "json_required");
			}
		}

		if (route.access() != Router.Access.PUBLIC) {
			Session session = sessions.lookup(sessionCookie(request), !route.passive());
			if (session == null || !auth.authorize(session, request.client())) {
				return Response.error(401, "unauthenticated").header("Set-Cookie", clearCookie(request));
			}
			if (session.restricted() && route.access() != Router.Access.SESSION_ALLOW_RESTRICTED) {
				return Response.error(403, "totp_enrollment_required");
			}
			if (method.equals("POST")
					&& !SecureTokens.constantTimeEquals(session.csrfToken(), request.header(CSRF_HEADER))) {
				return Response.error(403, "csrf_rejected");
			}
			request.session(session);
		}
		return route.handler().handle(request);
	}

	private Response serveAsset(Request request, StaticAssets.Asset asset) {
		String ifNoneMatch = request.header("if-none-match");
		if (asset.etag().equals(ifNoneMatch)) {
			return new Response(304, null, new byte[0]).header("ETag", asset.etag());
		}
		String acceptEncoding = request.header("accept-encoding");
		boolean gzip = asset.gzipBody() != null && acceptEncoding != null
				&& acceptEncoding.toLowerCase(Locale.ROOT).contains("gzip");
		Response response = new Response(200, asset.contentType(), gzip ? asset.gzipBody() : asset.body())
				.header("ETag", asset.etag())
				.header("Cache-Control", asset.immutable() ? "public, max-age=31536000, immutable" : "no-cache");
		if (asset.gzipBody() != null) {
			response.header("Vary", "Accept-Encoding");
		}
		if (gzip) {
			response.header("Content-Encoding", "gzip");
		}
		return response;
	}

	private static Response insecureNotice() {
		String html = "<!doctype html><html lang=\"de\"><head><meta charset=\"utf-8\"><title>MCASeServer</title></head>"
				+ "<body><h1>HTTPS erforderlich</h1><p>Das MCASeServer-Panel ist aus Sicherheitsgr&uuml;nden nur &uuml;ber "
				+ "HTTPS erreichbar. Bitte TLS in <code>config/mcaseserver.json</code> aktivieren oder einen Reverse-Proxy "
				+ "mit HTTPS verwenden (siehe docs/security.md).</p><p>HTTPS is required for this panel.</p></body></html>";
		return new Response(403, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
	}

	private boolean isAllowedHost(String host, boolean directLoopback) {
		if (host == null || host.length() > 255) {
			return false;
		}
		String normalized = host.toLowerCase(Locale.ROOT);
		if (configuredHosts.contains(normalized)) {
			return true;
		}
		return directLoopback && loopbackHosts.contains(normalized);
	}

	private static String originOf(Request request) {
		String origin = request.header("origin");
		if (origin != null && !origin.equals("null")) {
			return origin;
		}
		String referer = request.header("referer");
		if (referer == null) {
			return null;
		}
		try {
			URI uri = new URI(referer);
			if (uri.getScheme() == null || uri.getHost() == null) {
				return null;
			}
			return uri.getScheme() + "://" + uri.getRawAuthority();
		} catch (URISyntaxException e) {
			return null;
		}
	}

	private boolean isAllowedOrigin(String origin, boolean secure, boolean directLoopback) {
		if (origin == null || origin.length() > 300) {
			return false;
		}
		try {
			URI uri = new URI(origin);
			String scheme = uri.getScheme();
			if (uri.getHost() == null || scheme == null || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
				return false;
			}
			String key = hostKey(uri.getHost(), uri.getPort(), scheme);
			if (configuredHosts.contains(key)) {
				// The scheme must match the transport the browser actually used.
				return secure ? scheme.equals("https") : scheme.equals("http");
			}
			return directLoopback && scheme.equals("http") && loopbackHosts.contains(key);
		} catch (URISyntaxException e) {
			return false;
		}
	}

	private boolean isLoopbackOrigin(String origin) {
		if (origin == null) {
			return false;
		}
		try {
			URI uri = new URI(origin);
			return "http".equals(uri.getScheme()) && uri.getHost() != null
					&& loopbackHosts.contains(hostKey(uri.getHost(), uri.getPort(), "http"));
		} catch (URISyntaxException e) {
			return false;
		}
	}

	private static boolean matchesAny(Iterable<Cidr> cidrs, InetAddress address) {
		if (address == null) {
			return false;
		}
		for (Cidr cidr : cidrs) {
			if (cidr.contains(address)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isSanePath(String path) {
		if (path == null || path.isEmpty() || path.length() > MAX_PATH || path.charAt(0) != '/') {
			return false;
		}
		if (path.contains("..") || path.contains("//")) {
			return false;
		}
		for (int i = 0; i < path.length(); i++) {
			char c = path.charAt(i);
			boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '/'
					|| c == '.' || c == '-' || c == '_';
			if (!ok) {
				return false;
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ cookies

	/** Whether this request uses the {@code __Host-} cookie (encrypted transport or direct loopback). */
	private boolean usesSecureCookie(Request request) {
		return request.secure() || (IpLiterals.isLoopback(request.peer()) && !request.forwarded());
	}

	/**
	 * Cheap pre-check before a large request body is accepted: true if a cookie names a live session. Does not extend
	 * the session; the full authorization happens when the request is dispatched.
	 */
	public boolean hasLiveSessionCookie(Iterable<String> cookieHeaders) {
		// Only the first value per cookie name is checked, so a header full of cookies costs at most two lookups.
		boolean secureSeen = false;
		boolean insecureSeen = false;
		for (String header : cookieHeaders) {
			for (String part : header.split(";", -1)) {
				int eq = part.indexOf('=');
				if (eq <= 0) {
					continue;
				}
				String name = part.substring(0, eq).trim();
				boolean secure = name.equals(COOKIE_SECURE) && !secureSeen;
				boolean insecure = name.equals(COOKIE_INSECURE) && !insecureSeen;
				if (!secure && !insecure) {
					continue;
				}
				secureSeen |= secure;
				insecureSeen |= insecure;
				if (sessions.lookup(part.substring(eq + 1).trim(), false) != null) {
					return true;
				}
			}
		}
		return false;
	}

	String sessionCookie(Request request) {
		String wanted = usesSecureCookie(request) ? COOKIE_SECURE : COOKIE_INSECURE;
		for (String header : request.headers("cookie")) {
			for (String part : header.split(";", -1)) {
				int eq = part.indexOf('=');
				if (eq > 0 && part.substring(0, eq).trim().equals(wanted)) {
					return part.substring(eq + 1).trim();
				}
			}
		}
		return null;
	}

	/** Set-Cookie value for a new session id. */
	public String sessionCookieHeader(Request request, String rawId) {
		if (usesSecureCookie(request)) {
			return COOKIE_SECURE + "=" + rawId + "; Path=/; Secure; HttpOnly; SameSite=Strict";
		}
		return COOKIE_INSECURE + "=" + rawId + "; Path=/; HttpOnly; SameSite=Strict";
	}

	public String clearCookie(Request request) {
		if (usesSecureCookie(request)) {
			return COOKIE_SECURE + "=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0";
		}
		return COOKIE_INSECURE + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0";
	}

	/** Headers every response carries, including transport-level errors; existing values are kept. */
	static void addBaseSecurityHeaders(Response response) {
		response.headers().putIfAbsent("Content-Security-Policy", CSP);
		response.headers().putIfAbsent("X-Content-Type-Options", "nosniff");
		response.headers().putIfAbsent("Referrer-Policy", "no-referrer");
		response.headers().putIfAbsent("X-Frame-Options", "DENY");
		response.headers().putIfAbsent("Cache-Control", "no-store");
	}

	private Response withSecurityHeaders(Request request, Response response) {
		response.header("Content-Security-Policy", CSP)
				.header("X-Content-Type-Options", "nosniff")
				.header("Referrer-Policy", "no-referrer")
				.header("X-Frame-Options", "DENY")
				.header("Cross-Origin-Opener-Policy", "same-origin")
				.header("Cross-Origin-Resource-Policy", "same-origin")
				.header("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()");
		if (!response.headers().containsKey("Cache-Control")) {
			response.header("Cache-Control", "no-store");
		}
		if (request.secure() && settings.hsts()) {
			response.header("Strict-Transport-Security", "max-age=31536000");
		}
		return response;
	}
}
