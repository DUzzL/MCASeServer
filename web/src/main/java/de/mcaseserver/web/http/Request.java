package de.mcaseserver.web.http;

import de.mcaseserver.web.auth.ClientInfo;
import de.mcaseserver.web.auth.Session;
import java.net.InetAddress;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An incoming request after transport-level parsing. Header names are lower case. The body is a copy owned by this
 * object.
 */
public final class Request {
	private final String method;
	private final String path;
	private final String rawQuery;
	private final Map<String, List<String>> headers;
	private final byte[] body;
	private final InetAddress peer;
	private final boolean tls;
	private ClientInfo client;
	private boolean secure;
	private boolean forwarded;
	private Session session;

	public Request(String method, String path, Map<String, List<String>> headers, byte[] body, InetAddress peer,
			boolean tls) {
		this(method, path, "", headers, body, peer, tls);
	}

	public Request(String method, String path, String rawQuery, Map<String, List<String>> headers, byte[] body,
			InetAddress peer, boolean tls) {
		this.method = method;
		this.path = path;
		this.rawQuery = rawQuery == null ? "" : rawQuery;
		this.headers = headers;
		this.body = body;
		this.peer = peer;
		this.tls = tls;
		// Until proxy resolution, the transport is as secure as the direct connection (HSTS on early errors).
		this.secure = tls;
	}

	public String method() {
		return method;
	}

	public String path() {
		return path;
	}

	private static final java.util.regex.Pattern CANONICAL_INT = java.util.regex.Pattern.compile("^-?(0|[1-9][0-9]{0,9})$");

	/**
	 * Decoded value of a query parameter, or {@code null} if absent.
	 *
	 * @throws BadRequestException if the parameter is duplicated or malformed, or the query exceeds 1024 characters
	 */
	public String query(String name) throws BadRequestException {
		if (rawQuery.isEmpty()) {
			return null;
		}
		if (rawQuery.length() > 1024) {
			throw new BadRequestException("query too long");
		}
		String found = null;
		for (String pair : rawQuery.split("&", -1)) {
			int eq = pair.indexOf('=');
			String key = eq < 0 ? pair : pair.substring(0, eq);
			if (!key.equals(name)) {
				continue;
			}
			if (found != null) {
				throw new BadRequestException("duplicated query parameter");
			}
			try {
				found = java.net.URLDecoder.decode(eq < 0 ? "" : pair.substring(eq + 1),
						java.nio.charset.StandardCharsets.UTF_8);
			} catch (IllegalArgumentException e) {
				throw new BadRequestException("malformed query parameter");
			}
		}
		return found;
	}

	/**
	 * Integer query parameter in canonical decimal form (no sign, leading zeros or "-0") within bounds; {@code null} if
	 * absent.
	 *
	 * @throws BadRequestException if present but not a canonical integer within bounds
	 */
	public Integer queryInt(String name, int min, int max) throws BadRequestException {
		String value = query(name);
		if (value == null) {
			return null;
		}
		if (!CANONICAL_INT.matcher(value).matches() || value.equals("-0")) {
			throw new BadRequestException("not a canonical integer");
		}
		try {
			int parsed = Integer.parseInt(value);
			if (parsed < min || parsed > max) {
				throw new BadRequestException("integer out of range");
			}
			return parsed;
		} catch (NumberFormatException e) {
			throw new BadRequestException("integer out of range");
		}
	}

	/** First value of a header or {@code null}. */
	public String header(String name) {
		List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
		return values == null || values.isEmpty() ? null : values.get(0);
	}

	/** All values of a header (empty list if absent). */
	public List<String> headers(String name) {
		List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
		return values == null ? List.of() : values;
	}

	public boolean hasHeader(String name) {
		return headers.containsKey(name.toLowerCase(Locale.ROOT));
	}

	public byte[] body() {
		return body;
	}

	public InetAddress peer() {
		return peer;
	}

	/** True if the connection to this server is TLS. */
	public boolean tls() {
		return tls;
	}

	public ClientInfo client() {
		return client;
	}

	/** True if the client-to-panel transport is encrypted (direct TLS or HTTPS at a trusted proxy). */
	public boolean secure() {
		return secure;
	}

	/** True if any forwarding header was present (trusted or not). */
	public boolean forwarded() {
		return forwarded;
	}

	public Session session() {
		return session;
	}

	void resolved(ClientInfo client, boolean secure, boolean forwarded) {
		this.client = client;
		this.secure = secure;
		this.forwarded = forwarded;
	}

	void session(Session session) {
		this.session = session;
	}
}
