package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import de.mcaseserver.web.config.Cidr;
import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.PanelHttpServer;
import de.mcaseserver.web.http.Response;
import de.mcaseserver.web.http.Router.Access;
import de.mcaseserver.web.http.StaticAssets;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Admission policy for large request bodies on the real Netty server: a slot is only granted if a cookie names a live
 * session (otherwise 401 right after the head, without reading the body), a non-loopback peer that is not a trusted
 * proxy holds at most one slot, and two slots exist globally (503 beyond that).
 */
@Timeout(60)
class LargeBodySlotPolicyTest {
	private static final String HOST = "panel.test";
	private static final String UPLOAD = "/test/upload";
	private static final int SMALL = 256 * 1024;
	private static final int LARGE = 4 * 1024 * 1024 + 64 * 1024;
	private static final int BODY_BYTES = 1_000_000;

	@TempDir
	Path dir;
	SecurityHarness h;
	/** Number of times the upload route handler ran. */
	final AtomicInteger handled = new AtomicInteger();
	final List<PanelHttpServer> servers = new ArrayList<>();
	final List<Socket> sockets = new ArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		h.router.post(UPLOAD, Access.SESSION, request -> {
			handled.incrementAndGet();
			return Response.text(200, Integer.toString(request.body().length));
		});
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
		for (PanelHttpServer server : servers) {
			server.close();
		}
	}

	// ------------------------------------------------------------------ server and client helpers

	private InetSocketAddress start(String bindAddress, List<Cidr> trustedProxies) throws Exception {
		HttpSettings settings = new HttpSettings(bindAddress, 0, "", List.of(HOST), trustedProxies, List.of(), false,
				false, true, 64, 16, SMALL, 2, 8, Set.of(UPLOAD), LARGE);
		Dispatcher dispatcher = new Dispatcher(settings, h.router, StaticAssets.empty(), h.auth);
		PanelHttpServer server = new PanelHttpServer(settings, dispatcher, null);
		servers.add(server);
		return server.start();
	}

	private Socket connect(InetSocketAddress address) throws IOException {
		Socket socket = new Socket();
		socket.connect(address, 3000);
		socket.setSoTimeout(8000);
		sockets.add(socket);
		return socket;
	}

	private static String cookieOf(Sess session) {
		return session.cookieName() + "=" + session.rawId();
	}

	/** Request head of a large upload; {@code cookie} may be null for no Cookie header, {@code csrf} likewise. */
	private static String head(long bodyBytes, String cookie, String csrf) {
		return "POST " + UPLOAD + " HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ (cookie == null ? "" : "Cookie: " + cookie + "\r\n")
				+ (csrf == null ? "" : "X-CSRF-Token: " + csrf + "\r\n")
				+ "Content-Type: application/json\r\nContent-Length: " + bodyBytes + "\r\n\r\n";
	}

	private static void send(Socket socket, byte[] bytes) throws IOException {
		OutputStream out = socket.getOutputStream();
		out.write(bytes);
		out.flush();
	}

	private static void send(Socket socket, String text) throws IOException {
		send(socket, text.getBytes(StandardCharsets.ISO_8859_1));
	}

	private record Resp(int status, Map<String, String> headers, String text) {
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
		int length = headers.containsKey("content-length") ? Integer.parseInt(headers.get("content-length")) : 0;
		return new Resp(status, headers, new String(in.readNBytes(length), StandardCharsets.UTF_8));
	}

	private static String readLine(InputStream in) throws IOException {
		StringBuilder line = new StringBuilder();
		int previous = -1;
		try {
			while (true) {
				int b = in.read();
				if (b < 0) {
					return line.length() == 0 ? null : line.toString();
				}
				if (b == '\n' && previous == '\r') {
					return line.substring(0, line.length() - 1);
				}
				line.append((char) b);
				previous = b;
			}
		} catch (SocketException e) {
			return null;
		} catch (SocketTimeoutException e) {
			throw new AssertionError("timed out waiting for the server (it should have answered from the head alone)", e);
		}
	}

	/**
	 * True if the server says nothing for a while, i.e. it admitted the request and now waits for the announced body.
	 * False if it answered or closed the connection.
	 */
	private static boolean waitsForBody(Socket socket) throws IOException {
		int old = socket.getSoTimeout();
		socket.setSoTimeout(400);
		try {
			socket.getInputStream().read();
			return false;
		} catch (SocketTimeoutException e) {
			return true;
		} catch (SocketException e) {
			return false;
		} finally {
			socket.setSoTimeout(old);
		}
	}

	/** Opens a connection, announces a large body with this cookie and reports whether the slot was granted. */
	private boolean takesSlot(InetSocketAddress address, String cookie, List<Socket> keep) throws IOException {
		Socket socket = connect(address);
		send(socket, head(BODY_BYTES, cookie, null));
		boolean waits = waitsForBody(socket);
		if (waits) {
			keep.add(socket);
		}
		return waits;
	}

	// ------------------------------------------------------------------ no live session: 401 from the head

	private void assertRefusedFromTheHead(InetSocketAddress address, String cookie, String what) throws Exception {
		Socket socket = connect(address);
		// Only the head is sent; the announced 1 MB body never follows. A 401 can only arrive if the server did not wait.
		send(socket, head(BODY_BYTES, cookie, null));
		Resp r = read(socket);
		assertNotNull(r, what + ": connection closed without a response");
		assertEquals(401, r.status(), what + ": " + r);
		assertEquals("close", r.headers().get("connection"), what);
		assertNotNull(r.headers().get("content-security-policy"), what + ": transport errors carry the base security headers");
	}

	/** After refusals the two global slots must still be free: two stall, the third gets 503. */
	private void assertBothSlotsStillFree(InetSocketAddress address, Sess valid) throws Exception {
		List<Socket> held = new ArrayList<>();
		assertTrue(takesSlot(address, cookieOf(valid), held), "first slot");
		assertTrue(takesSlot(address, cookieOf(valid), held), "second slot (loopback is exempt from the per-address rule)");
		Socket third = connect(address);
		send(third, head(BODY_BYTES, cookieOf(valid), null));
		Resp busy = read(third);
		assertNotNull(busy);
		assertEquals(503, busy.status(), busy.toString());
	}

	@Test
	void withoutAnyLiveSessionCookieTheRequestIsRefusedWith401WithoutReadingTheBody() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess valid = h.tokenSession(ALICE);
		String id = valid.rawId();

		Map<String, String> cookies = new LinkedHashMap<>();
		cookies.put("no Cookie header", null);
		cookies.put("empty Cookie header", "");
		cookies.put("garbage value, secure name", Dispatcher.COOKIE_SECURE + "=garbage");
		cookies.put("unknown well-formed id, secure name", Dispatcher.COOKIE_SECURE + "=" + "A".repeat(43));
		cookies.put("unknown well-formed id, insecure name", Dispatcher.COOKIE_INSECURE + "=" + "B".repeat(43));
		cookies.put("empty value", Dispatcher.COOKIE_SECURE + "=");
		cookies.put("live id with a suffix", Dispatcher.COOKIE_SECURE + "=" + id + "x");
		cookies.put("live id without its first character", Dispatcher.COOKIE_SECURE + "=" + id.substring(1));
		cookies.put("live id under an unrelated cookie name", "other_session=" + id);
		cookies.put("live id under a name with a prefix", "x" + Dispatcher.COOKIE_SECURE + "=" + id);
		cookies.put("live id as a cookie name", id + "=1");
		cookies.put("unknown id first, no live one", Dispatcher.COOKIE_SECURE + "=" + "C".repeat(43) + "; theme=dark");
		for (Map.Entry<String, String> entry : cookies.entrySet()) {
			assertRefusedFromTheHead(address, entry.getValue(), entry.getKey());
		}
		assertEquals(0, handled.get(), "no refused request may reach the handler");

		// The refusals did not leak a slot, and the valid session is untouched.
		assertBothSlotsStillFree(address, valid);
	}

	@Test
	void anExpiredSessionIsRefusedFromTheHead() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess expired = h.tokenSession(ALICE);
		h.clock.advance(Duration.ofMinutes(31)); // idle timeout is 30 minutes
		Sess fresh = h.tokenSession(ALICE);

		assertRefusedFromTheHead(address, cookieOf(expired), "expired session");
		assertEquals(0, handled.get());
		assertBothSlotsStillFree(address, fresh);
	}

	@Test
	void aSessionPastItsMaximumLifetimeIsRefusedFromTheHead() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess old = h.tokenSession(ALICE);
		// Stay active so the idle timeout never fires; only the 8 hour lifetime can end the session.
		for (int i = 0; i < 10; i++) {
			h.clock.advance(Duration.ofMinutes(50));
			if (h.get(old, "/api/me").status() == 401) {
				break;
			}
		}
		assertEquals(401, h.get(old, "/api/me").status(), "precondition: the session is gone by lifetime");
		assertRefusedFromTheHead(address, cookieOf(old), "session past its lifetime");
		assertEquals(0, handled.get());
	}

	@Test
	void aLoggedOutSessionIsRefusedFromTheHead() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess session = h.tokenSession(ALICE);
		assertEquals(204, h.post(session, "/api/auth/logout", "{}").status());

		assertRefusedFromTheHead(address, cookieOf(session), "logged-out session");
		assertEquals(0, handled.get());
	}

	@Test
	void aSessionRevokedByAPasswordChangeIsRefusedFromTheHead() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess session = h.aliceSession();
		Sess other = h.tokenSession(ALICE);
		// Changing the password ends the other sessions of the account.
		var changed = h.post(session, "/api/me/password",
				SecurityHarness.json("currentPassword", SecurityHarness.ALICE_PASSWORD, "newPassword",
						"a-new-and-long-password-1"));
		assertEquals(200, changed.status(), changed.toString());

		assertRefusedFromTheHead(address, cookieOf(other), "session ended by a password change");
		assertEquals(0, handled.get());
	}

	// ------------------------------------------------------------------ live session: accepted

	@Test
	void aLiveSessionIsAdmittedAndTheLargeBodyReachesTheHandler() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess session = h.tokenSession(ALICE);
		byte[] body = new byte[1024 * 1024];
		java.util.Arrays.fill(body, (byte) ' ');

		Socket socket = connect(address);
		send(socket, head(body.length, cookieOf(session), session.csrf()));
		send(socket, body);
		Resp r = read(socket);

		assertNotNull(r);
		assertEquals(200, r.status(), r.toString());
		assertEquals(Integer.toString(body.length), r.text());
		assertEquals(1, handled.get());
	}

	@Test
	void theCheapPreCheckAcceptsEitherCookieNameForALiveSession() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess session = h.tokenSession(ALICE);
		List<Socket> held = new ArrayList<>();

		assertTrue(takesSlot(address, Dispatcher.COOKIE_SECURE + "=" + session.rawId(), held), "secure cookie name");
		assertTrue(takesSlot(address, Dispatcher.COOKIE_INSECURE + "=" + session.rawId(), held), "insecure cookie name");
		assertFalse(takesSlot(address, "a=b; " + Dispatcher.COOKIE_SECURE + "=" + session.rawId() + "; c=d", held),
				"both slots are taken now, so a third request is refused with 503");
		assertEquals(0, handled.get());
	}

	@Test
	void aLiveCookieAmongSeveralCookiesAndHeadersCounts() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess session = h.tokenSession(ALICE);

		Socket first = connect(address);
		send(first, head(BODY_BYTES, "theme=dark; " + Dispatcher.COOKIE_SECURE + "=" + "D".repeat(43) + "; "
				+ Dispatcher.COOKIE_INSECURE + "=" + session.rawId(), null));
		assertTrue(waitsForBody(first), "a live cookie after an unknown one is enough");

		// Two Cookie headers: the live one is in the second.
		Socket second = connect(address);
		send(second, "POST " + UPLOAD + " HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: http://127.0.0.1:0\r\n"
				+ "Cookie: theme=dark\r\nCookie: " + cookieOf(session) + "\r\n"
				+ "Content-Type: application/json\r\nContent-Length: " + BODY_BYTES + "\r\n\r\n");
		assertTrue(waitsForBody(second), "a live cookie in a second Cookie header is enough");
	}

	@Test
	void theSlotsAreFreedWhenALiveUploadIsAbandoned() throws Exception {
		InetSocketAddress address = start("127.0.0.1", List.of());
		Sess session = h.tokenSession(ALICE);
		List<Socket> held = new ArrayList<>();
		assertTrue(takesSlot(address, cookieOf(session), held));
		assertTrue(takesSlot(address, cookieOf(session), held));
		for (Socket socket : held) {
			socket.close();
		}
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		boolean again = false;
		while (!again && System.nanoTime() < deadline) {
			again = takesSlot(address, cookieOf(session), new ArrayList<>());
		}
		assertTrue(again, "closing stalled uploads frees their slots");
	}

	// ------------------------------------------------------------------ per client address

	/** A non-loopback IPv4 address of this machine, or null. Connecting to it makes the peer a non-loopback address. */
	private static InetAddress localNonLoopback() throws SocketException {
		for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
			if (!nif.isUp() || nif.isLoopback()) {
				continue;
			}
			for (InetAddress address : Collections.list(nif.getInetAddresses())) {
				if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()
						&& !address.isAnyLocalAddress()) {
					return address;
				}
			}
		}
		return null;
	}

	@Test
	void aNonLoopbackPeerHoldsAtMostOneSlot() throws Exception {
		InetAddress local = localNonLoopback();
		assumeTrue(local != null, "no non-loopback IPv4 address on this machine; the per-address rule cannot be exercised");
		InetSocketAddress address = start(local.getHostAddress(), List.of());
		Sess session = h.tokenSession(ALICE);
		List<Socket> held = new ArrayList<>();

		assertTrue(takesSlot(address, cookieOf(session), held), "the first upload from the address gets a slot");

		Socket second = connect(address);
		send(second, head(BODY_BYTES, cookieOf(session), null));
		Resp refused = read(second);
		assertNotNull(refused);
		assertEquals(503, refused.status(), "a second concurrent upload from the same address: " + refused);

		// Closing the first upload frees the address again.
		held.get(0).close();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		boolean again = false;
		while (!again && System.nanoTime() < deadline) {
			again = takesSlot(address, cookieOf(session), held);
		}
		assertTrue(again, "after the first upload ended the address may hold a slot again");
		assertEquals(0, handled.get());
	}

	@Test
	void aRefusalForTheSecondUploadOfAnAddressDoesNotConsumeTheGlobalSlot() throws Exception {
		InetAddress local = localNonLoopback();
		assumeTrue(local != null, "no non-loopback IPv4 address on this machine; the per-address rule cannot be exercised");
		InetSocketAddress address = start(local.getHostAddress(), List.of());
		Sess session = h.tokenSession(ALICE);
		List<Socket> held = new ArrayList<>();
		assertTrue(takesSlot(address, cookieOf(session), held));
		for (int i = 0; i < 5; i++) {
			Socket refused = connect(address);
			send(refused, head(BODY_BYTES, cookieOf(session), null));
			assertEquals(503, read(refused).status(), "attempt " + i);
		}
		// The refusals must not have registered the address or taken a global slot: once the holder is gone, the
		// address is admitted again.
		held.get(0).close();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		boolean again = false;
		while (!again && System.nanoTime() < deadline) {
			again = takesSlot(address, cookieOf(session), new ArrayList<>());
		}
		assertTrue(again);
	}

	@Test
	void aTrustedProxyPeerIsNotLimitedPerAddressButStillByTheGlobalLimit() throws Exception {
		InetAddress local = localNonLoopback();
		assumeTrue(local != null, "no non-loopback IPv4 address on this machine; the proxy case cannot be exercised");
		InetSocketAddress address = start(local.getHostAddress(), List.of(Cidr.parse(local.getHostAddress() + "/32")));
		Sess session = h.tokenSession(ALICE);
		List<Socket> held = new ArrayList<>();

		assertTrue(takesSlot(address, cookieOf(session), held), "first upload via the proxy");
		assertTrue(takesSlot(address, cookieOf(session), held), "second upload via the same trusted proxy address");

		Socket third = connect(address);
		send(third, head(BODY_BYTES, cookieOf(session), null));
		Resp busy = read(third);
		assertNotNull(busy);
		assertEquals(503, busy.status(), "the global limit of two still applies: " + busy);
	}

	@Test
	void aNonLoopbackPeerWithoutASessionIsRefusedFromTheHeadAndKeepsItsAddressFree() throws Exception {
		InetAddress local = localNonLoopback();
		assumeTrue(local != null, "no non-loopback IPv4 address on this machine");
		InetSocketAddress address = start(local.getHostAddress(), List.of());
		Sess session = h.tokenSession(ALICE);

		for (int i = 0; i < 3; i++) {
			assertRefusedFromTheHead(address, null, "anonymous attempt " + i);
		}
		// Anonymous attempts did not register the address as a slot holder.
		List<Socket> held = new ArrayList<>();
		assertTrue(takesSlot(address, cookieOf(session), held), "the address is still free for a live session");
		assertEquals(0, handled.get());
	}
}
