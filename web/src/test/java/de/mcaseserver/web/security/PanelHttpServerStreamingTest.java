package de.mcaseserver.web.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.PanelHttpServer;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router.Access;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Streaming and upload-slot behaviour of the real Netty server: {@link Response#file} downloads (full body, length,
 * keep-alive, missing file, headers) and the release of the large-body slot when a keep-alive connection finishes an
 * upload.
 */
@Timeout(60)
class PanelHttpServerStreamingTest {
	private static final String HOST = "panel.test";
	private static final String UPLOAD = "/test/upload";
	private static final int FILE_BYTES = 5 * 1024 * 1024;
	private static final int UPLOAD_BYTES = 1024 * 1024;
	private static final int SMALL = 256 * 1024;
	private static final int LARGE = 4 * 1024 * 1024 + 64 * 1024;

	@TempDir
	Path dir;
	SecurityHarness h;
	PanelHttpServer server;
	InetSocketAddress address;
	Path bigFile;
	byte[] bigBytes;
	/** Cookie header value of a live session: large-body paths only admit requests that name one. */
	String sessionCookie;
	private final List<Socket> sockets = new ArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir.resolve("panel"));
		h.seedStandardAccounts();
		SecurityHarness.Sess session = h.tokenSession(SecurityHarness.ALICE);
		sessionCookie = session.cookieName() + "=" + session.rawId();
		bigBytes = new byte[FILE_BYTES];
		new Random(20261026L).nextBytes(bigBytes);
		bigFile = Files.write(dir.resolve("big.bin"), bigBytes);
		Path emptyFile = Files.write(dir.resolve("empty.bin"), new byte[0]);
		Path missing = dir.resolve("does-not-exist.bin");
		h.router.get("/test/file", Access.PUBLIC, request -> Response.file("application/zip", bigFile)
				.header("Content-Disposition", "attachment; filename=\"big.zip\""));
		h.router.get("/test/empty", Access.PUBLIC, request -> Response.file("application/octet-stream", emptyFile));
		h.router.get("/test/missing", Access.PUBLIC, request -> Response.file("application/zip", missing));
		h.router.get("/test/ping", Access.PUBLIC, request -> Response.text(200, "pong"));
		h.router.post(UPLOAD, Access.PUBLIC, request -> Response.text(200, Integer.toString(request.body().length)));
		HttpSettings settings = new HttpSettings("127.0.0.1", 0, "", List.of(HOST), List.of(), List.of(), false, false,
				true, 64, 16, SMALL, 2, 8, Set.of(UPLOAD), LARGE);
		Dispatcher dispatcher = new Dispatcher(settings, h.router, StaticAssets.empty(), h.auth);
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
	}

	// ------------------------------------------------------------------ raw client

	private static final class Resp {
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
			return status + " " + headers + " " + (body.length > 300 ? body.length + " bytes" : text());
		}
	}

	private Socket connect() throws IOException {
		Socket socket = new Socket();
		socket.connect(address, 3000);
		socket.setSoTimeout(15000);
		sockets.add(socket);
		return socket;
	}

	private static void send(Socket socket, byte[] bytes) throws IOException {
		OutputStream out = socket.getOutputStream();
		out.write(bytes);
		out.flush();
	}

	private static void send(Socket socket, String text) throws IOException {
		send(socket, text.getBytes(StandardCharsets.ISO_8859_1));
	}

	private static String get(String path) {
		return "GET " + path + " HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n";
	}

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
		assertTrue(!headers.containsKey("transfer-encoding"), "file bodies are sent with Content-Length: " + headers);
		int length = headers.containsKey("content-length") ? Integer.parseInt(headers.get("content-length")) : 0;
		byte[] body = in.readNBytes(length);
		assertEquals(length, body.length, "short body");
		return new Resp(status, headers, body);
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

	private static void assertBaseSecurityHeaders(Resp r) {
		assertNotNull(r.header("content-security-policy"), r.toString());
		assertEquals("nosniff", r.header("x-content-type-options"), r.toString());
		assertEquals("no-referrer", r.header("referrer-policy"), r.toString());
		assertEquals("DENY", r.header("x-frame-options"), r.toString());
		assertEquals("no-store", r.header("cache-control"), r.toString());
		assertNull(r.header("server"));
	}

	// ------------------------------------------------------------------ file responses

	@Test
	void aFileIsStreamedCompletelyWithItsLength() throws Exception {
		Socket socket = connect();
		send(socket, get("/test/file"));

		Resp r = read(socket);

		assertNotNull(r);
		assertEquals(200, r.status, r.toString());
		assertEquals(Integer.toString(FILE_BYTES), r.header("content-length"));
		assertEquals("application/zip", r.header("content-type"));
		assertEquals("attachment; filename=\"big.zip\"", r.header("content-disposition"));
		assertEquals("keep-alive", r.header("connection"));
		assertBaseSecurityHeaders(r);
		assertEquals(FILE_BYTES, r.body.length);
		assertArrayEquals(bigBytes, r.body);
	}

	@Test
	void aKeepAliveConnectionServesTheNextRequestAfterAFileDownload() throws Exception {
		Socket socket = connect();
		for (int round = 0; round < 2; round++) {
			send(socket, get("/test/file"));
			Resp file = read(socket);
			assertNotNull(file, "round " + round);
			assertEquals(200, file.status);
			assertArrayEquals(bigBytes, file.body, "round " + round);

			send(socket, get("/test/ping"));
			Resp ping = read(socket);
			assertNotNull(ping, "the connection must stay usable after the file, round " + round);
			assertEquals(200, ping.status);
			assertEquals("pong", ping.text());
		}
	}

	@Test
	void aPipelinedRequestAfterAFileIsAnsweredAfterTheCompleteFile() throws Exception {
		Socket socket = connect();
		send(socket, get("/test/file") + get("/test/ping"));
		Resp file = read(socket);
		Resp ping = read(socket);
		assertNotNull(file);
		assertNotNull(ping);
		assertEquals(200, file.status);
		assertArrayEquals(bigBytes, file.body);
		assertEquals("pong", ping.text());
	}

	@Test
	void connectionCloseIsHonouredAfterAFile() throws Exception {
		Socket socket = connect();
		send(socket, "GET /test/file HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: close\r\n\r\n");
		Resp r = read(socket);
		assertNotNull(r);
		assertEquals("close", r.header("connection"));
		assertArrayEquals(bigBytes, r.body);
		assertEquals(-1, socket.getInputStream().read(), "the server closes after the body");
	}

	@Test
	void anEmptyFileIsAnEmptyOkResponseAndTheConnectionStaysUsable() throws Exception {
		Socket socket = connect();
		send(socket, get("/test/empty"));
		Resp r = read(socket);
		assertNotNull(r);
		assertEquals(200, r.status, r.toString());
		assertEquals("0", r.header("content-length"));
		assertEquals(0, r.body.length);
		send(socket, get("/test/ping"));
		assertEquals("pong", read(socket).text());
	}

	@Test
	void aMissingFileIsA404WithBaseSecurityHeaders() throws Exception {
		Socket socket = connect();
		send(socket, get("/test/missing"));

		Resp r = read(socket);

		assertNotNull(r);
		assertEquals(404, r.status, r.toString());
		assertEquals("{\"error\":\"not_found\"}", r.text());
		assertEquals("application/json; charset=utf-8", r.header("content-type"));
		assertBaseSecurityHeaders(r);
		// The keep-alive connection is still usable.
		send(socket, get("/test/ping"));
		Resp ping = read(socket);
		assertNotNull(ping);
		assertEquals("pong", ping.text());
	}

	@Test
	void aFileDownloadDoesNotBlockOtherConnections() throws Exception {
		Socket slow = connect();
		send(slow, get("/test/file"));
		// Do not read the body yet; other clients must be served meanwhile.
		Socket other = connect();
		send(other, get("/test/ping"));
		Resp ping = read(other);
		assertNotNull(ping);
		assertEquals("pong", ping.text());
		Resp file = read(slow);
		assertArrayEquals(bigBytes, file.body);
	}

	// ------------------------------------------------------------------ large-body slot

	private String uploadHead(long bodyBytes, boolean close) {
		return "POST " + UPLOAD + " HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Cookie: " + sessionCookie + "\r\n"
				+ "Content-Type: application/json\r\nContent-Length: " + bodyBytes + "\r\n"
				+ (close ? "Connection: close\r\n" : "") + "\r\n";
	}

	private byte[] uploadRequest(int bodyBytes) {
		String prefix = "{\"pad\":\"";
		String suffix = "\"}";
		byte[] body = (prefix + "p".repeat(bodyBytes - prefix.length() - suffix.length()) + suffix)
				.getBytes(StandardCharsets.US_ASCII);
		byte[] headBytes = uploadHead(body.length, false).getBytes(StandardCharsets.ISO_8859_1);
		byte[] all = new byte[headBytes.length + body.length];
		System.arraycopy(headBytes, 0, all, 0, headBytes.length);
		System.arraycopy(body, 0, all, headBytes.length, body.length);
		return all;
	}

	/** Uploads one large body and expects it to be accepted (the handler echoes the body length). */
	private void uploadAccepted(Socket socket, String what) throws Exception {
		send(socket, uploadRequest(UPLOAD_BYTES));
		Resp r = read(socket);
		assertNotNull(r, what + ": connection closed without a response");
		assertEquals(200, r.status, what + ": " + r);
		assertEquals(Integer.toString(UPLOAD_BYTES), r.text(), what);
		// The slot is released on the connection's event loop right after the response is written; give it a moment so
		// that an upload on another connection does not race with that release.
		Thread.sleep(100);
	}

	@Test
	void aLargeUploadReleasesItsSlotWhenTheKeepAliveConnectionStaysOpen() throws Exception {
		Socket first = connect();
		uploadAccepted(first, "first upload on connection 1");
		// Before the fix the slot was only released when the connection closed, so the second one was refused.
		uploadAccepted(first, "second upload on connection 1");

		// More uploads on other connections while the first one stays open.
		Socket second = connect();
		Socket third = connect();
		uploadAccepted(second, "first upload on connection 2");
		uploadAccepted(third, "first upload on connection 3");
		uploadAccepted(second, "second upload on connection 2");
		uploadAccepted(third, "second upload on connection 3");
		uploadAccepted(first, "third upload on connection 1");

		// And a normal request still works on each of the open connections.
		for (Socket socket : List.of(first, second, third)) {
			send(socket, get("/test/ping"));
			assertEquals("pong", read(socket).text());
		}
	}

	@Test
	void manySequentialLargeUploadsOnOneConnectionAreAllAccepted() throws Exception {
		Socket socket = connect();
		for (int i = 0; i < 6; i++) {
			uploadAccepted(socket, "upload " + i);
		}
	}

	@Test
	void aLargeUploadFollowedByASmallRequestAndAnotherLargeUploadOnTheSameConnection() throws Exception {
		Socket socket = connect();
		uploadAccepted(socket, "upload 1");
		send(socket, get("/test/ping"));
		assertEquals("pong", read(socket).text());
		uploadAccepted(socket, "upload 2");
	}

	@Test
	void theSlotLimitStillAppliesToStalledUploads() throws Exception {
		// Two stalled large uploads hold both slots; a third is refused with 503 even though the first connections
		// have completed uploads before (released slots are reusable, held ones are not).
		Socket done = connect();
		uploadAccepted(done, "warm-up upload");

		String head = uploadHead(UPLOAD_BYTES, false);
		Socket stalledOne = connect();
		Socket stalledTwo = connect();
		send(stalledOne, head);
		send(stalledTwo, head);
		Thread.sleep(300);

		Socket refused = connect();
		send(refused, uploadHead(UPLOAD_BYTES, true));
		Resp r = read(refused);
		assertNotNull(r);
		assertEquals(503, r.status, r.toString());
	}
}
