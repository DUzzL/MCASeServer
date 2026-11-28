package de.mcaseserver.web.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.PanelHttpServer;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router;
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
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Requests that arrive while an earlier one is still being handled wait in a queue per connection. The queue holds at
 * most 1 MiB of request bodies (and 8 requests); a connection that pipelines more is closed.
 */
@Timeout(60)
class PanelHttpServerPipelineBytesTest {
	private static final String HOST = "panel.test";
	private static final int BODY = 200 * 1024;

	@TempDir
	Path dir;
	SecurityHarness h;
	PanelHttpServer server;
	InetSocketAddress address;
	final CountDownLatch release = new CountDownLatch(1);
	private final List<Socket> sockets = new ArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.router.get("/api/test/slow", Router.Access.PUBLIC, request -> {
			release.await(30, TimeUnit.SECONDS);
			return Response.text(200, "slow done");
		});
		h.router.get("/api/test/fast", Router.Access.PUBLIC, request -> Response.text(200, "fast"));
		h.router.post("/api/test/echo", Router.Access.PUBLIC, request -> Response.text(200, "len=" + request.body().length));
		HttpSettings settings = new HttpSettings("127.0.0.1", 0, "", List.of(HOST), List.of(), List.of(), false, false, true,
				64, 8, 256 * 1024, 2, 8);
		server = new PanelHttpServer(settings, new Dispatcher(settings, h.router, StaticAssets.empty(), h.auth), null);
		address = server.start();
	}

	@AfterEach
	void tearDown() {
		release.countDown();
		for (Socket socket : sockets) {
			try {
				socket.close();
			} catch (IOException e) {
				// nothing to do
			}
		}
		server.close();
	}

	private static String slow() {
		return "GET /api/test/slow HTTP/1.1\r\nHost: " + HOST + "\r\n\r\n";
	}

	private static String fastClose() {
		return "GET /api/test/fast HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: close\r\n\r\n";
	}

	private static byte[] post(int bodyBytes) {
		String body = "{\"a\":\"" + "x".repeat(bodyBytes - 8) + "\"}";
		assertEquals(bodyBytes, body.length());
		String head = "POST /api/test/echo HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Content-Type: application/json\r\nContent-Length: " + bodyBytes + "\r\n\r\n";
		return (head + body).getBytes(StandardCharsets.ISO_8859_1);
	}

	private Socket connect() throws IOException {
		Socket socket = new Socket();
		socket.connect(address, 3000);
		socket.setSoTimeout(1000);
		sockets.add(socket);
		return socket;
	}

	/** Writes everything on a background thread (the server may stop reading when it closes the connection). */
	private Thread writeAll(Socket socket, byte[] bytes, AtomicReference<Throwable> failure) {
		Thread thread = new Thread(() -> {
			try {
				OutputStream out = socket.getOutputStream();
				out.write(bytes);
				out.flush();
			} catch (IOException e) {
				failure.set(e);
			}
		});
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	/** Reads response status codes until the server closes the connection or the time is over. */
	private List<Integer> readStatuses(Socket socket, int max, long millis) throws IOException {
		List<Integer> statuses = new ArrayList<>();
		InputStream in = socket.getInputStream();
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
		while (statuses.size() < max && System.nanoTime() < deadline) {
			try {
				String line = readLine(in);
				if (line == null) {
					break;
				}
				statuses.add(Integer.parseInt(line.split(" ", 3)[1]));
				int length = 0;
				String header;
				while ((header = readLine(in)) != null && !header.isEmpty()) {
					if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) {
						length = Integer.parseInt(header.substring(header.indexOf(':') + 1).trim());
					}
				}
				in.readNBytes(length);
			} catch (SocketTimeoutException e) {
				// keep waiting until the deadline
			} catch (SocketException e) {
				break;
			}
		}
		return statuses;
	}

	private static String readLine(InputStream in) throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		int previous = -1;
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
	}

	private static byte[] concat(byte[]... parts) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		for (byte[] part : parts) {
			out.writeBytes(part);
		}
		return out.toByteArray();
	}

	@Test
	void queuedBodiesWithinOneMiBAreAnsweredInOrder() throws Exception {
		Socket socket = connect();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		// One request in flight and five queued: 5 x 200 KiB = 1 000 KiB, below the limit.
		byte[] burst = concat(slow().getBytes(StandardCharsets.ISO_8859_1), post(BODY), post(BODY), post(BODY), post(BODY),
				post(BODY), fastClose().getBytes(StandardCharsets.ISO_8859_1));
		Thread writer = writeAll(socket, burst, failure);
		Thread.sleep(1500);
		release.countDown();
		List<Integer> statuses = readStatuses(socket, 7, 20_000);
		writer.join(5000);
		assertEquals(List.of(200, 200, 200, 200, 200, 200, 200), statuses);
		assertEquals(null, failure.get());
	}

	@Test
	void aConnectionThatQueuesMoreThanOneMiBIsClosedWithoutAnswers() throws Exception {
		Socket socket = connect();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		// Six queued bodies of 200 KiB are 1 200 KiB; fewer than eight requests, so only the byte limit can apply.
		byte[] burst = concat(slow().getBytes(StandardCharsets.ISO_8859_1), post(BODY), post(BODY), post(BODY), post(BODY),
				post(BODY), post(BODY), post(BODY), fastClose().getBytes(StandardCharsets.ISO_8859_1));
		Thread writer = writeAll(socket, burst, failure);
		Thread.sleep(1500);
		release.countDown();
		List<Integer> statuses = readStatuses(socket, 9, 10_000);
		writer.join(5000);
		assertTrue(statuses.size() < 9, "the connection was closed before everything was answered: " + statuses);
		assertTrue(!statuses.contains(200) || statuses.size() < 3,
				"the queued requests were dropped with the connection: " + statuses);
		// The server stays healthy for other connections.
		Socket other = connect();
		other.getOutputStream().write(fastClose().getBytes(StandardCharsets.ISO_8859_1));
		other.getOutputStream().flush();
		assertEquals(List.of(200), readStatuses(other, 1, 5000));
	}

	@Test
	void manySmallPipelinedRequestsStayWithinTheLimitsAndAreAnswered() throws Exception {
		Socket socket = connect();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		byte[] burst = concat(slow().getBytes(StandardCharsets.ISO_8859_1), post(1000), post(1000), post(1000),
				fastClose().getBytes(StandardCharsets.ISO_8859_1));
		Thread writer = writeAll(socket, burst, failure);
		Thread.sleep(500);
		release.countDown();
		assertEquals(List.of(200, 200, 200, 200, 200), readStatuses(socket, 5, 10_000));
		writer.join(5000);
	}
}
