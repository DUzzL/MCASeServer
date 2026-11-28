package de.mcaseserver.web.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.PanelHttpServer;
import de.mcaseserver.web.http.StaticAssets;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Transport behaviour of the real Netty server on 127.0.0.1, spoken to with raw sockets. */
class PanelHttpServerSecurityTest {
	private static final int MAX_BODY = 4096;
	private static final int MAX_PER_IP = 4;
	private static final String HOST = "panel.test";

	@TempDir
	Path dir;
	SecurityHarness h;
	PanelHttpServer server;
	InetSocketAddress address;
	private final List<RawHttp> clients = new ArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		HttpSettings settings = new HttpSettings("127.0.0.1", 0, "", List.of(HOST), List.of(), List.of(), false, false, true,
				64, MAX_PER_IP, MAX_BODY, 2, 8);
		Dispatcher dispatcher = new Dispatcher(settings, h.router, StaticAssets.empty(), h.auth);
		server = new PanelHttpServer(settings, dispatcher, null);
		address = server.start();
	}

	@AfterEach
	void tearDown() {
		for (RawHttp client : clients) {
			client.close();
		}
		server.close();
	}

	// ------------------------------------------------------------------ raw HTTP client

	/** A parsed response (a class, not a record: the body is an array). */
	static final class Resp {
		final int status;
		final Map<String, String> headers;
		final byte[] body;

		Resp(int status, Map<String, String> headers, byte[] body) {
			this.status = status;
			this.headers = headers;
			this.body = body;
		}

		String text() {
			return new String(body, StandardCharsets.UTF_8);
		}

		String header(String name) {
			return headers.get(name.toLowerCase(Locale.ROOT));
		}

		@Override
		public String toString() {
			return status + " " + headers + " " + text();
		}
	}

	final class RawHttp implements AutoCloseable {
		final Socket socket;
		final InputStream in;
		final OutputStream out;

		RawHttp(int timeoutMillis) throws IOException {
			socket = new Socket();
			socket.connect(address, 3000);
			socket.setSoTimeout(timeoutMillis);
			in = socket.getInputStream();
			out = socket.getOutputStream();
			clients.add(this);
		}

		void send(String text) throws IOException {
			send(text.getBytes(StandardCharsets.ISO_8859_1));
		}

		void send(byte[] bytes) throws IOException {
			out.write(bytes);
			out.flush();
		}

		Resp read0(String request) throws IOException {
			send(request);
			return read();
		}

		/** Next response, or null if the server closed the connection (EOF or reset) before a status line. */
		Resp read() throws IOException {
			String statusLine = readLine();
			if (statusLine == null) {
				return null;
			}
			String[] parts = statusLine.split(" ", 3);
			assertTrue(parts.length >= 2 && parts[0].startsWith("HTTP/1."), "not an HTTP status line: " + statusLine);
			int status = Integer.parseInt(parts[1]);
			Map<String, String> headers = new LinkedHashMap<>();
			String line;
			while ((line = readLine()) != null && !line.isEmpty()) {
				int colon = line.indexOf(':');
				headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
			}
			int length = headers.containsKey("content-length") ? Integer.parseInt(headers.get("content-length")) : 0;
			byte[] body = in.readNBytes(length);
			return new Resp(status, headers, body);
		}

		private String readLine() throws IOException {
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
				return null; // connection reset counts as closed (common on Windows)
			}
		}

		/** True if the server closes the connection within the time (EOF or reset), consuming pending bytes. */
		boolean closedWithin(long millis) throws IOException {
			long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
			socket.setSoTimeout(500);
			while (System.nanoTime() < deadline) {
				try {
					if (in.read() < 0) {
						return true;
					}
				} catch (SocketTimeoutException e) {
					// keep waiting
				} catch (SocketException e) {
					return true;
				}
			}
			return false;
		}

		@Override
		public void close() {
			try {
				socket.close();
			} catch (IOException e) {
				// nothing to do
			}
		}
	}

	/** The next response; null if the server closed the connection or kept waiting for the rest of a bad request. */
	private static Resp readOrNull(RawHttp c) throws IOException {
		try {
			return c.read();
		} catch (SocketTimeoutException e) {
			return null;
		}
	}

	private static String get(String path) {
		return "GET " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n";
	}

	private static String getClose(String path) {
		return "GET " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: close\r\n\r\n";
	}

	private void awaitConnections(int expected) throws InterruptedException {
		for (int i = 0; i < 100 && server.openConnections() != expected; i++) {
			Thread.sleep(50);
		}
		assertEquals(expected, server.openConnections());
	}

	// ------------------------------------------------------------------ basic behaviour

	@Test
	@Timeout(20)
	void serverAnswersAndDoesNotAdvertiseItself() throws Exception {
		RawHttp c = new RawHttp(5000);
		c.send(get("/api/me"));
		Resp r = c.read();
		assertEquals(401, r.status, r.toString());
		assertEquals("{\"error\":\"unauthenticated\"}", r.text());
		assertNull(r.header("server"));
		assertNull(r.header("x-powered-by"));
		assertEquals("no-store", r.header("cache-control"));
		assertNotNull(r.header("content-security-policy"));
		// Keep-alive: the same connection serves a second request.
		c.send(get("/nothing"));
		assertEquals(404, c.read().status);
	}

	@Test
	@Timeout(20)
	void queryStringsDoNotInfluenceRoutingAndEncodedTraversalIsRefused() throws Exception {
		RawHttp c = new RawHttp(5000);
		c.send(get("/api/me?x=../../etc/passwd&y=%2e%2e"));
		assertEquals(401, c.read().status);
		RawHttp d = new RawHttp(5000);
		d.send(get("/%2e%2e/etc/passwd"));
		Resp r = d.read();
		assertEquals(400, r.status, r.toString());
		assertEquals("{\"error\":\"bad_path\"}", r.text());
		assertTrue(d.closedWithin(3000), "bad paths close the connection");
		RawHttp e = new RawHttp(5000);
		e.send("GET http://evil.example/api/me HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
		assertEquals(400, e.read().status);
	}

	@Test
	@Timeout(20)
	void unsupportedMethodsAreRefusedOnTheWire() throws Exception {
		for (String method : new String[] {"PUT", "DELETE", "OPTIONS", "TRACE", "PATCH"}) {
			RawHttp c = new RawHttp(5000);
			c.send(method + " /api/me HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: 0\r\n\r\n");
			Resp r = c.read();
			assertEquals(405, r.status, method + ": " + r);
			assertTrue(c.closedWithin(3000), method);
		}
	}

	// ------------------------------------------------------------------ pipelining

	@Test
	@Timeout(20)
	void twoPipelinedRequestsInOneWriteAreAnsweredInOrder() throws Exception {
		for (int round = 0; round < 5; round++) {
			RawHttp c = new RawHttp(5000);
			// One write; distinguishable answers: 503 (assets missing) first, then 401.
			c.send(get("/") + getClose("/api/me"));
			Resp first = c.read();
			Resp second = c.read();
			assertEquals(503, first.status, first.toString());
			assertEquals("panel assets missing", first.text());
			assertEquals(401, second.status, second.toString());
			assertEquals("{\"error\":\"unauthenticated\"}", second.text());
			assertEquals("close", second.header("connection"));
			assertNull(c.read(), "the connection is closed after the last response");
			c.close();
		}
	}

	@Test
	@Timeout(20)
	void anUnauthenticatedResponseDoesNotSwallowThePipelinedNextRequest() throws Exception {
		// Regression from the real-server run: 401 first, then a 404 that closes.
		RawHttp c = new RawHttp(5000);
		c.send(get("/api/me") + getClose("/nothing"));
		Resp first = c.read();
		Resp second = c.read();
		assertEquals(401, first.status, String.valueOf(first));
		assertEquals(404, second == null ? -1 : second.status, String.valueOf(second));
	}

	@Test
	@Timeout(20)
	void requestsSentOneAfterAnotherOnAKeepAliveConnectionStayInOrder() throws Exception {
		RawHttp c = new RawHttp(5000);
		String[] paths = {"/nothing", "/api/me", "/", "/nothing", "/api/me", "/"};
		int[] expected = {404, 401, 503, 404, 401, 503};
		for (int i = 0; i < paths.length; i++) {
			c.send(get(paths[i]));
			assertEquals(expected[i], c.read().status, "request " + i);
		}
	}

	// Regression (fixed in phase 3): PanelHttpServer.write() re-enables auto-read (which already triggers one read()) and then calls read() a
	// second time, so FlowControlHandler hands TWO queued pipelined requests to RequestHandler at once. From the third
	// request of a pipelined burst on, requests run concurrently on virtual threads: responses can overtake each
	// other, and the response to a slow request is lost when a faster later request carries "Connection: close".
	// The class javadoc ("one request at a time ... prevents response reordering") is not true for pipelined bursts.
	// Reproduction: one write with GET /nothing, GET /nothing, POST /api/auth/login (password hash, slow),
	// GET /nothing, GET /nothing + "Connection: close". Expected statuses 404, 404, 401, 404, 404.
	@Test
	@Timeout(30)
	void aSlowPipelinedRequestIsNotOvertakenByLaterOnes() throws Exception {
		for (int round = 0; round < 3; round++) {
			String loginBody = "{\"name\":\"Nobody" + round + "\",\"password\":\"wrong-password-12345\"}";
			String slowLogin = "POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
					+ "Content-Type: application/json\r\nContent-Length: " + loginBody.length() + "\r\n\r\n" + loginBody;
			RawHttp c = new RawHttp(8000);
			c.send(get("/nothing") + get("/nothing") + slowLogin + get("/nothing") + getClose("/nothing"));
			List<Integer> seen = new ArrayList<>();
			Resp r;
			while ((r = c.read()) != null) {
				seen.add(r.status);
			}
			assertEquals(List.of(404, 404, 401, 404, 404), seen,
					"round " + round + ": responses to pipelined requests out of order or lost");
			c.close();
		}
	}

	@Test
	@Timeout(20)
	void aPipelinedRequestSmuggledBehindABodyIsNotExecutedAsASeparateRequestEarly() throws Exception {
		// POST with a 2-byte body immediately followed by a GET: both are answered, in order.
		RawHttp c = new RawHttp(5000);
		String post = "POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}";
		c.send(post + getClose("/nothing"));
		Resp first = c.read();
		assertEquals(401, first.status, first.toString());
		assertEquals("{\"error\":\"login_failed\"}", first.text());
		assertEquals(404, c.read().status);
	}

	// ------------------------------------------------------------------ limits

	@Test
	@Timeout(20)
	void aBodyAboveTheLimitIsRefusedBeforeItReachesTheApplication() throws Exception {
		RawHttp c = new RawHttp(5000);
		c.send("POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nContent-Length: 1000000\r\n\r\n");
		Resp r = c.read();
		if (r != null) {
			assertEquals(413, r.status, r.toString());
		}
		assertEquals(0, h.events.all().size(), "the oversized request must not be processed");

		RawHttp chunked = new RawHttp(5000);
		chunked.send("POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n");
		for (int i = 0; i < 4; i++) {
			chunked.send(Integer.toHexString(2048) + "\r\n" + "a".repeat(2048) + "\r\n");
		}
		Resp cr = chunked.read();
		if (cr != null) {
			assertEquals(413, cr.status, cr.toString());
		}
		assertEquals(0, h.events.all().size());
	}

	@Test
	@Timeout(20)
	void aBodyAtTheLimitIsStillProcessed() throws Exception {
		RawHttp c = new RawHttp(5000);
		String padding = "p".repeat(MAX_BODY - 40);
		String body = "{\"name\":\"x\",\"password\":\"" + padding + "\"}";
		assertTrue(body.length() <= MAX_BODY);
		c.send("POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nConnection: close\r\nContent-Length: " + body.length() + "\r\n\r\n" + body);
		Resp r = c.read();
		assertEquals(401, r.status, r.toString());
		assertEquals("{\"error\":\"login_failed\"}", r.text());
	}

	@Test
	@Timeout(20)
	void moreThanOneHundredHeadersAreRefusedWith400() throws Exception {
		RawHttp c = new RawHttp(5000);
		StringBuilder request = new StringBuilder("GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\n");
		for (int i = 0; i < 100; i++) {
			request.append("X-H").append(i).append(": v\r\n");
		}
		request.append("\r\n");
		Resp r = c.read0(request.toString());
		assertEquals(400, r.status, r.toString());
		assertEquals("close", r.header("connection"));
		assertTrue(c.closedWithin(3000));
	}

	@Test
	@Timeout(20)
	void ninetyNineHeadersAreAccepted() throws Exception {
		RawHttp c = new RawHttp(5000);
		StringBuilder request = new StringBuilder("GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\n");
		for (int i = 0; i < 98; i++) {
			request.append("X-H").append(i).append(": v\r\n");
		}
		request.append("\r\n");
		Resp r = c.read0(request.toString());
		assertEquals(401, r.status, r.toString());
	}

	@Test
	@Timeout(20)
	void oneHundredHeadersIncludingContentLengthAreAccepted() throws Exception {
		RawHttp c = new RawHttp(5000);
		StringBuilder request = new StringBuilder("GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: 0\r\n");
		for (int i = 0; i < 98; i++) {
			request.append("X-H").append(i).append(": v\r\n");
		}
		request.append("\r\n");
		Resp r = c.read0(request.toString());
		assertEquals(401, r.status, r.toString());
	}

	// Regression (fixed in phase 3, was low and failed closed): the limit is documented as 100 headers, but a GET with exactly 100 headers
	// (Host + 99) is refused with 400 while the same request with an explicit Content-Length: 0 (Host + Content-Length +
	// 98) is accepted: HttpObjectAggregator adds Content-Length to bodyless requests before RequestHandler counts.
	@Test
	@Timeout(20)
	void exactlyOneHundredHeadersAreStillAccepted() throws Exception {
		RawHttp c = new RawHttp(5000);
		StringBuilder request = new StringBuilder("GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\n");
		for (int i = 0; i < 99; i++) {
			request.append("X-H").append(i).append(": v\r\n");
		}
		request.append("\r\n");
		Resp r = c.read0(request.toString());
		assertEquals(401, r.status, r.toString());
	}

	@Test
	@Timeout(20)
	void oversizedHeadersAndRequestLinesAreRefused() throws Exception {
		RawHttp bigHeader = new RawHttp(5000);
		bigHeader.send("GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\nX-Big: " + "a".repeat(20_000) + "\r\n\r\n");
		Resp r = bigHeader.read();
		assertTrue(r == null || r.status == 400 || r.status == 431, String.valueOf(r));

		RawHttp longLine = new RawHttp(5000);
		longLine.send("GET /" + "a".repeat(5000) + " HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n");
		Resp l = longLine.read();
		assertTrue(l == null || l.status == 400 || l.status == 414, String.valueOf(l));

		RawHttp manyCookies = new RawHttp(5000);
		manyCookies.send("GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\nCookie: " + "a=b; ".repeat(4000) + "\r\n\r\n");
		Resp m = manyCookies.read();
		assertTrue(m == null || m.status == 400 || m.status == 431, String.valueOf(m));
	}

	@Test
	@Timeout(20)
	void malformedRequestsNeverProduceServerErrors() throws Exception {
		String[] garbage = {"\r\n\r\n", "GARBAGE\r\n\r\n", "GET\r\n\r\n", "GET / \r\n\r\n", "GET / HTTP/9.9\r\nHost: x\r\n\r\n",
				"GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\nBad Header Line\r\n\r\n",
				"GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\n: empty-name\r\n\r\n",
				"GET /api/me HTTP/1.1\r\nHost : " + HOST + "\r\n\r\n",
				"GET /api/me HTTP/1.1\nHost: " + HOST + "\n\n",
				"GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\nX: a\u0000b\r\n\r\n",
				"POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: -1\r\n\r\n",
				"POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nContent-Length: abc\r\n\r\n",
				"POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nTransfer-Encoding: chunked\r\n\r\nZZZ\r\n"};
		for (String text : garbage) {
			RawHttp c = new RawHttp(800);
			c.send(text);
			Resp r = readOrNull(c);
			assertTrue(r == null || r.status < 500, "request " + text.replace("\r", "\\r").replace("\n", "\\n") + " -> " + r);
			c.close();
		}
		byte[] noise = new byte[2000];
		new java.util.Random(42).nextBytes(noise);
		RawHttp c = new RawHttp(1500);
		c.send(noise);
		Resp r = readOrNull(c);
		assertTrue(r == null || r.status < 500, String.valueOf(r));
		c.close();
		awaitConnections(0);
		// The server is still healthy afterwards.
		RawHttp ok = new RawHttp(4000);
		ok.send(get("/api/me"));
		assertEquals(401, ok.read().status);
	}

	@Test
	@Timeout(30)
	void theConnectionLimitPerIpIsEnforced() throws Exception {
		List<RawHttp> open = new ArrayList<>();
		for (int i = 0; i < MAX_PER_IP; i++) {
			open.add(new RawHttp(5000));
			awaitConnections(i + 1);
		}
		RawHttp extra = new RawHttp(5000);
		assertTrue(extra.closedWithin(5000), "connection number " + (MAX_PER_IP + 1) + " must be dropped");

		// The admitted ones are unaffected.
		for (RawHttp c : open) {
			c.send(get("/api/me"));
			assertEquals(401, c.read().status);
		}
		// Capacity returns when a client leaves.
		open.get(0).close();
		awaitConnections(MAX_PER_IP - 1);
		RawHttp again = new RawHttp(5000);
		again.send(get("/api/me"));
		assertEquals(401, again.read().status);
	}

	@Test
	@Timeout(30)
	void droppedAndClosedConnectionsAreAccountedFor() throws Exception {
		for (int round = 0; round < 3; round++) {
			List<RawHttp> batch = new ArrayList<>();
			for (int i = 0; i < MAX_PER_IP + 3; i++) {
				batch.add(new RawHttp(2000));
			}
			Thread.sleep(200);
			for (RawHttp c : batch) {
				c.close();
			}
			awaitConnections(0);
		}
		RawHttp c = new RawHttp(5000);
		c.send(get("/api/me"));
		assertEquals(401, c.read().status);
	}

	// ------------------------------------------------------------------ request framing

	@Test
	@Timeout(20)
	void contentLengthTogetherWithTransferEncodingIsRefusedWith400() throws Exception {
		String[] requests = {
				"POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
						+ "Content-Type: application/json\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
				"POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
						+ "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n",
				"POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
						+ "Content-Type: application/json\r\nContent-Length: 0\r\nTransfer-Encoding: chunked\r\n\r\n"
						+ "0\r\n\r\nGET /smuggled HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n",
		};
		for (String request : requests) {
			RawHttp c = new RawHttp(5000);
			c.send(request);
			Resp r = c.read();
			// Netty may drop Content-Length before the server check runs; the request must be refused either way.
			assertNotNull(r, "closed without an answer is acceptable only if no request was processed");
			assertEquals(400, r.status, "ambiguous framing must be rejected with 400, got: " + r);
			assertTrue(c.closedWithin(3000), "the connection must be closed after a framing error (RFC 9112 6.3)");
			assertEquals(0, h.events.all().size());
		}
	}

	@Test
	@Timeout(20)
	void conflictingContentLengthsAreRefused() throws Exception {
		RawHttp c = new RawHttp(5000);
		c.send("POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nContent-Length: 2\r\nContent-Length: 40\r\n\r\n{}");
		Resp r = c.read();
		assertTrue(r == null || r.status == 400, String.valueOf(r));
		RawHttp spaced = new RawHttp(5000);
		spaced.send("POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nContent-Length : 2\r\n\r\n{}");
		Resp s = spaced.read();
		assertTrue(s == null || s.status == 400, String.valueOf(s));
	}

	// Regression (fixed in phase 3, was low): transport-level error responses bypass the dispatcher and therefore carry none of the security headers
	// that docs/security.md section 7 requires on every response. Observed for the 400 from writeAndClose (more than
	// 100 headers); the 413 and 503 "busy" responses are built the same way (by code inspection, not observed).
	@Test
	@Timeout(20)
	void transportLevelErrorResponsesCarrySecurityHeaders() throws Exception {
		StringBuilder request = new StringBuilder("GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\n");
		for (int i = 0; i < 100; i++) {
			request.append("X-H").append(i).append(": v\r\n");
		}
		request.append("\r\n");
		RawHttp c = new RawHttp(5000);
		Resp r = c.read0(request.toString());
		assertEquals(400, r.status);
		assertEquals("nosniff", r.header("x-content-type-options"), "400 from the transport layer: " + r.headers);
		assertEquals(SecurityHarness.CSP, r.header("content-security-policy"), "400 from the transport layer: " + r.headers);
		assertEquals("no-store", r.header("cache-control"));
	}

	// ------------------------------------------------------------------ slowloris

	/** Sends one byte per interval; returns the time until the server closed the connection (or -1). */
	private long dripUntilClosed(RawHttp c, String prefix, String filler, long maxMillis) throws Exception {
		AtomicLong closedAt = new AtomicLong(-1);
		long start = System.nanoTime();
		c.socket.setSoTimeout(0);
		Thread reader = new Thread(() -> {
			try {
				while (c.in.read() >= 0) {
					// discard anything the server sends
				}
			} catch (IOException e) {
				// reset: closed
			}
			closedAt.compareAndSet(-1, System.nanoTime());
		}, "slowloris-reader");
		reader.setDaemon(true);
		reader.start();
		c.send(prefix);
		int i = 0;
		while (closedAt.get() < 0 && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < maxMillis) {
			Thread.sleep(500);
			try {
				c.send(filler.substring(i % filler.length(), i % filler.length() + 1));
			} catch (IOException e) {
				closedAt.compareAndSet(-1, System.nanoTime());
			}
			i++;
		}
		reader.join(2000);
		return closedAt.get() < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(closedAt.get() - start);
	}

	@Test
	@Tag("slow")
	@Timeout(45)
	void headersTrickledInBeyondTenSecondsAreCutOff() throws Exception {
		RawHttp headers = new RawHttp(5000);
		RawHttp body = new RawHttp(5000);
		long[] results = new long[2];
		Thread slowBody = new Thread(() -> {
			try {
				results[1] = dripUntilClosed(body, "POST /api/auth/login HTTP/1.1\r\nHost: " + HOST
						+ "\r\nOrigin: http://127.0.0.1:0\r\nContent-Type: application/json\r\nContent-Length: 100\r\n\r\n",
						"{\"name\":\"a\"}", 16_000);
			} catch (Exception e) {
				results[1] = -2;
			}
		}, "slow-body");
		slowBody.start();
		results[0] = dripUntilClosed(headers, "GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\n", "X-Slow: aaaaaaaaaaaaaaaaa\r\n",
				16_000);
		slowBody.join(20_000);

		assertTrue(results[0] >= 8_500 && results[0] <= 13_000,
				"header trickle must be closed after about 10 s, was " + results[0] + " ms");
		assertTrue(results[1] >= 8_500 && results[1] <= 13_000,
				"body trickle must be closed after about 10 s, was " + results[1] + " ms");
		awaitConnections(0);
		assertFalse(h.events.all().stream().anyMatch(e -> e.type().startsWith("login")), "no request was processed");
	}
}
