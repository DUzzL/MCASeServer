package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.web.api.OpsApi;
import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.PanelHttpServer;
import de.mcaseserver.web.http.StaticAssets;
import de.mcaseserver.web.ops.PlanStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Body limits of the real Netty server: 256 KiB for every POST path, a larger limit only for the plan upload (the same
 * values as {@code PanelWeb}). Oversized bodies are refused from the request head, before the application sees them.
 */
@Timeout(60)
class BodyLimitTest {
	private static final String HOST = "panel.test";
	private static final int SMALL = 256 * 1024;
	private static final int LARGE = 4 * 1024 * 1024 + 64 * 1024;
	private static final String PLAN = "/api/ops/plan";

	@TempDir
	Path dir;
	WorldApiHarness w;
	PanelHttpServer server;
	InetSocketAddress address;
	/** Cookie header line of a live session: large-body paths only admit requests that name one. */
	String sessionCookieLine;
	/** Audit events recorded by the session login in setUp; the oversized requests must add none. */
	int baselineEvents;
	private final List<Socket> sockets = new ArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		w = new WorldApiHarness(dir);
		SecurityHarness.Sess session = w.h.tokenSession(ALICE);
		sessionCookieLine = "Cookie: " + session.cookieName() + "=" + session.rawId() + "\r\n";
		baselineEvents = w.h.events.all().size();
		new OpsApi(w.h.bridge, w.h.auth, w.paths, w.jobs, new PlanStore(w.h.clock, Duration.ofMinutes(10)), w.h.events,
				32 << 20, 50.0).register(w.h.router);
		HttpSettings settings = new HttpSettings("127.0.0.1", 0, "", List.of(HOST), List.of(), List.of(), false, false,
				true, 64, 16, SMALL, 2, 8, Set.of(PLAN), LARGE);
		Dispatcher dispatcher = new Dispatcher(settings, w.h.router, StaticAssets.empty(), w.h.auth);
		server = new PanelHttpServer(settings, dispatcher, null);
		address = server.start();
	}

	@AfterEach
	void tearDown() {
		for (Socket socket : sockets) {
			try {
				socket.close();
			} catch (IOException e) {
				// nothing to do
			}
		}
		server.close();
		w.close();
	}

	// ------------------------------------------------------------------ raw client

	private static final class Resp {
		private final int status;
		private final Map<String, String> headers;
		private final byte[] body;

		Resp(int status, Map<String, String> headers, byte[] body) {
			this.status = status;
			this.headers = headers;
			this.body = body;
		}

		int status() {
			return status;
		}

		Map<String, String> headers() {
			return headers;
		}

		String text() {
			return new String(body, StandardCharsets.UTF_8);
		}

		JsonObject json() {
			return JsonParser.parseString(text()).getAsJsonObject();
		}

		@Override
		public String toString() {
			return status + " " + headers + " " + text();
		}
	}

	private Socket connect() throws IOException {
		Socket socket = new Socket();
		socket.connect(address, 3000);
		socket.setSoTimeout(8000);
		sockets.add(socket);
		return socket;
	}

	private static void send(Socket socket, byte[] bytes) throws IOException {
		OutputStream out = socket.getOutputStream();
		out.write(bytes);
		out.flush();
	}

	private static String head(String path, long contentLength, String extraHeaders) {
		return "POST " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nContent-Length: " + contentLength + "\r\n" + extraHeaders + "\r\n";
	}

	/** The next response on a socket, or null if the connection ended without one. */
	private static Resp read(Socket socket) throws IOException {
		InputStream in = socket.getInputStream();
		String statusLine = readLine(in);
		if (statusLine == null) {
			return null;
		}
		int status = Integer.parseInt(statusLine.split(" ", 3)[1]);
		Map<String, String> headers = new LinkedHashMap<>();
		String line;
		while ((line = readLine(in)) != null && !line.isEmpty()) {
			int colon = line.indexOf(':');
			headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
		}
		int length = headers.containsKey("content-length") ? Integer.parseInt(headers.get("content-length")) : 0;
		return new Resp(status, headers, in.readNBytes(length));
	}

	private static String readLine(InputStream in) throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		int previous = -1;
		try {
			while (true) {
				int b = in.read();
				if (b < 0) {
					return line.size() == 0 ? null : line.toString(StandardCharsets.ISO_8859_1);
				}
				if (b == '\n' && previous == '\r') {
					byte[] bytes = line.toByteArray();
					return new String(bytes, 0, bytes.length - 1, StandardCharsets.ISO_8859_1);
				}
				line.write(b);
				previous = b;
			}
		} catch (SocketException e) {
			return null;
		} catch (SocketTimeoutException e) {
			throw new AssertionError("timed out waiting for the server", e);
		}
	}

	/** A POST whose body is {@code {"pad":"ppp..."}} of exactly this many bytes. */
	private static byte[] jsonBody(int totalBytes) {
		String prefix = "{\"pad\":\"";
		String suffix = "\"}";
		int padding = totalBytes - prefix.length() - suffix.length();
		return (prefix + "p".repeat(padding) + suffix).getBytes(StandardCharsets.US_ASCII);
	}

	private Resp post(String path, byte[] body, String extraHeaders) throws IOException {
		Socket socket = connect();
		send(socket, head(path, body.length, extraHeaders + "Connection: close\r\n").getBytes(StandardCharsets.ISO_8859_1));
		send(socket, body);
		return read(socket);
	}

	private void assertNotProcessed() {
		assertEquals(baselineEvents, w.h.events.all().size(), "the oversized request must not be processed");
		assertEquals(0, w.jobs.list().size());
	}

	// ------------------------------------------------------------------ normal paths

	@Test
	void aBodyAbove256KiBToANormalPathIsRefusedFromTheHead() throws Exception {
		for (String path : new String[] {"/api/jobs", "/api/ops/execute", "/api/auth/login"}) {
			Socket socket = connect();
			send(socket, head(path, 300 * 1024, "").getBytes(StandardCharsets.ISO_8859_1));
			Resp r = read(socket);
			assertNotNull(r, path);
			assertEquals(413, r.status(), path + ": " + r);
			assertEquals("close", r.headers().get("connection"));
			assertNotNull(r.headers().get("content-security-policy"), "transport errors carry the base security headers");
		}
		assertNotProcessed();
	}

	@Test
	void aThreeHundredKiBBodyIsRefusedEvenWhenTheClientSendsIt() throws Exception {
		Socket socket = connect();
		byte[] body = jsonBody(300 * 1024);
		send(socket, head("/api/jobs", body.length, "").getBytes(StandardCharsets.ISO_8859_1));
		try {
			send(socket, body);
		} catch (IOException e) {
			// The server may already have closed the connection (reset on Windows).
		}
		Resp r = read(socket);
		// A reset can swallow the response; a response, if any, must be the refusal.
		if (r != null) {
			assertEquals(413, r.status(), r.toString());
		}
		assertNotProcessed();
	}

	@Test
	void aChunkedBodyAbove256KiBToANormalPathIsRefused() throws Exception {
		Socket socket = connect();
		send(socket, ("POST /api/jobs HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
		String chunk = Integer.toHexString(64 * 1024) + "\r\n" + "a".repeat(64 * 1024) + "\r\n";
		Resp r = null;
		try {
			for (int i = 0; i < 6; i++) {
				send(socket, chunk.getBytes(StandardCharsets.ISO_8859_1));
			}
			r = read(socket);
		} catch (IOException e) {
			// closed by the server while we were still sending
		}
		if (r != null) {
			assertEquals(413, r.status(), r.toString());
		}
		assertNotProcessed();
	}

	@Test
	void aBodyBelowTheLimitReachesTheApplicationOnANormalPath() throws Exception {
		Resp r = post("/api/jobs", jsonBody(200 * 1024), "");
		assertNotNull(r);
		assertEquals(401, r.status(), r.toString());
		assertEquals("unauthenticated", r.json().get("error").getAsString());
	}

	// ------------------------------------------------------------------ the plan upload

	@Test
	void aOneMiBBodyToThePlanPathIsNotRefusedByTheTransport() throws Exception {
		// A live session gets a slot; without the CSRF header the dispatcher then refuses the (fully received) request.
		Resp r = post(PLAN, jsonBody(1024 * 1024), sessionCookieLine);
		assertNotNull(r);
		assertNotEquals(413, r.status(), r.toString());
		assertEquals(403, r.status(), "it reaches the dispatcher, which asks for the CSRF token: " + r);
		assertEquals("csrf_rejected", r.json().get("error").getAsString());
		assertEquals(0, w.jobs.list().size());
	}

	@Test
	void aLargeSelectionReachesThePlanHandlerOfAnAuthenticatedSession() throws Exception {
		// Log in over the wire to get a session cookie and a CSRF token.
		String token = w.h.auth.issueLoginToken(ALICE);
		byte[] login = ("{\"token\":\"" + token + "\"}").getBytes(StandardCharsets.UTF_8);
		Socket loginSocket = connect();
		send(loginSocket, head("/api/auth/token-login", login.length, "").getBytes(StandardCharsets.ISO_8859_1));
		send(loginSocket, login);
		Resp loggedIn = read(loginSocket);
		assertNotNull(loggedIn);
		assertEquals(200, loggedIn.status(), loggedIn.toString());
		String cookie = loggedIn.headers().get("set-cookie").split(";", 2)[0];
		String csrf = loggedIn.json().get("csrf").getAsString();

		// 1 MiB of base64 'A' decodes to zero bytes: a valid base64 string that is not a valid selection.
		String body = "{\"type\":\"delete\",\"dimension\":\"" + WorldApiHarness.OVERWORLD + "\",\"selection\":\""
				+ "A".repeat(1024 * 1024) + "\"}";
		Resp r = post(PLAN, body.getBytes(StandardCharsets.US_ASCII), "Cookie: " + cookie + "\r\nX-CSRF-Token: " + csrf + "\r\n");
		assertNotNull(r);
		assertEquals(400, r.status(), r.toString());
		assertEquals("bad_selection", r.json().get("error").getAsString());
	}

	@Test
	void aBodyAboveTheLargeLimitIsRefusedEvenOnThePlanPath() throws Exception {
		Socket socket = connect();
		send(socket, head(PLAN, LARGE + 1L, sessionCookieLine).getBytes(StandardCharsets.ISO_8859_1));
		Resp r = read(socket);
		assertNotNull(r);
		assertEquals(413, r.status(), r.toString());
		assertNotProcessed();

		// Far above the limit as well.
		Socket huge = connect();
		send(huge, head(PLAN, 2_000_000_000L, sessionCookieLine).getBytes(StandardCharsets.ISO_8859_1));
		Resp h = read(huge);
		assertNotNull(h);
		assertEquals(413, h.status());
	}

	@Test
	void theLargeLimitAppliesToPostOnly() throws Exception {
		Socket socket = connect();
		send(socket, ("GET " + PLAN + " HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: " + (1024 * 1024)
				+ "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
		Resp r = read(socket);
		assertNotNull(r);
		assertEquals(413, r.status(), "a GET gets only the small limit: " + r);
	}

	@Test
	void atMostTwoLargeUploadsAreHeldAtTheSameTime() throws Exception {
		// Two connections announce a large body and then stall; the slots stay taken. All peers here are loopback, which
		// is exempt from the one-slot-per-client-address rule, so only the global limit of two applies.
		Socket first = connect();
		Socket second = connect();
		send(first, head(PLAN, 1_000_000, sessionCookieLine).getBytes(StandardCharsets.ISO_8859_1));
		send(second, head(PLAN, 1_000_000, sessionCookieLine).getBytes(StandardCharsets.ISO_8859_1));
		Thread.sleep(300);

		Socket third = connect();
		send(third, head(PLAN, 1_000_000, sessionCookieLine).getBytes(StandardCharsets.ISO_8859_1));
		Resp busy = read(third);
		assertNotNull(busy);
		assertEquals(503, busy.status(), busy.toString());

		// Normal requests are unaffected while the slots are taken.
		Resp normal = post("/api/jobs", jsonBody(1024), "");
		assertEquals(401, normal.status());

		// Closing a stalled upload frees its slot again.
		first.close();
		long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
		int status = 0;
		while (System.nanoTime() < deadline) {
			Socket retry = connect();
			send(retry, head(PLAN, 1_000_000, sessionCookieLine).getBytes(StandardCharsets.ISO_8859_1));
			retry.setSoTimeout(300);
			try {
				Resp r = read(retry);
				status = r == null ? 0 : r.status();
				if (status != 503) {
					break;
				}
			} catch (AssertionError timeout) {
				// no answer: the slot was granted and the server waits for the body
				status = -1;
				break;
			}
			retry.close();
			Thread.sleep(50);
		}
		assertTrue(status == -1 || (status != 503 && status != 0), "a freed slot can be taken again, last status " + status);
	}
}
