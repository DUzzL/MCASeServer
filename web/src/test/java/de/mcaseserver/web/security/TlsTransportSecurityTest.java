package de.mcaseserver.web.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.config.TlsConfig;
import de.mcaseserver.web.http.Dispatcher;
import de.mcaseserver.web.http.HttpSettings;
import de.mcaseserver.web.http.PanelHttpServer;
import de.mcaseserver.web.http.StaticAssets;
import de.mcaseserver.web.http.TlsContexts;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Native TLS: real handshake with a throwaway self-signed PKCS#12 keystore created by the JDK's keytool. */
@Timeout(60)
class TlsTransportSecurityTest {
	private static final String PASSWORD = "test-keystore-pass";
	private static final String HOST = "panel.test";

	@TempDir
	Path dir;
	PanelHttpServer server;
	InetSocketAddress address;
	KeyStore keyStore;
	String fingerprint;

	@BeforeEach
	void setUp() throws Exception {
		Path keystore = dir.resolve("panel.p12");
		Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
		Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "panel", "-keyalg", "EC",
				"-groupname", "secp256r1", "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST + ",ip:127.0.0.1",
				"-validity", "2", "-storetype", "PKCS12", "-keystore", keystore.toString(), "-storepass", PASSWORD)
				.redirectErrorStream(true).start();
		process.getInputStream().readAllBytes();
		assertTrue(process.waitFor(30, TimeUnit.SECONDS));
		assertEquals(0, process.exitValue(), "keytool failed");

		TlsContexts.Loaded tls = TlsContexts.load(new TlsConfig(true, "", "", "panel.p12", PASSWORD, true), dir);
		fingerprint = tls.fingerprint();
		keyStore = KeyStore.getInstance("PKCS12");
		try (InputStream in = java.nio.file.Files.newInputStream(keystore)) {
			keyStore.load(in, PASSWORD.toCharArray());
		}

		SecurityHarness h = new SecurityHarness(dir);
		h.seedStandardAccounts();
		HttpSettings settings = new HttpSettings("127.0.0.1", 0, "", List.of(HOST), List.of(), List.of(), false, true,
				true, 64, 8, 4096, 2, 8);
		Dispatcher dispatcher = new Dispatcher(settings, h.router, StaticAssets.empty(), h.auth);
		server = new PanelHttpServer(settings, dispatcher, tls::context);
		address = server.start();
	}

	@AfterEach
	void tearDown() {
		server.close();
	}

	private SSLSocket connect(String... protocols) throws Exception {
		TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
		tmf.init(keyStore);
		SSLContext context = SSLContext.getInstance("TLS");
		context.init(null, tmf.getTrustManagers(), null);
		SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", address.getPort());
		socket.setSoTimeout(10_000);
		if (protocols.length > 0) {
			socket.setEnabledProtocols(protocols);
		}
		socket.startHandshake();
		return socket;
	}

	private static String exchange(SSLSocket socket, String request) throws Exception {
		OutputStream out = socket.getOutputStream();
		out.write(request.getBytes(StandardCharsets.US_ASCII));
		out.flush();
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		InputStream in = socket.getInputStream();
		byte[] chunk = new byte[4096];
		int read;
		while ((read = in.read(chunk)) >= 0) {
			buffer.write(chunk, 0, read);
		}
		return buffer.toString(StandardCharsets.US_ASCII);
	}

	@Test
	void handshakeSucceedsAndResponsesCarryHsts() throws Exception {
		try (SSLSocket socket = connect()) {
			assertTrue(List.of("TLSv1.3", "TLSv1.2").contains(socket.getSession().getProtocol()));
			String response = exchange(socket, "GET /api/me HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: close\r\n\r\n");
			String lower = response.toLowerCase(Locale.ROOT);
			assertTrue(response.startsWith("HTTP/1.1 401"), response);
			assertTrue(lower.contains("strict-transport-security: max-age=31536000"), response);
			assertTrue(lower.contains("content-security-policy:"), response);
		}
	}

	@Test
	void loginOverTlsIsAllowedFromRemoteStyleHost() throws Exception {
		String body = SecurityHarness.json("name", "Alice", "password", SecurityHarness.ALICE_PASSWORD);
		try (SSLSocket socket = connect()) {
			String response = exchange(socket, "POST /api/auth/login HTTP/1.1\r\nHost: " + HOST + "\r\nOrigin: https://"
					+ HOST + "\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: " + body.length()
					+ "\r\n\r\n" + body);
			assertTrue(response.startsWith("HTTP/1.1 200"), response);
			assertTrue(response.contains("Set-Cookie: __Host-mcase_session="), response);
			assertTrue(response.contains("; Secure; HttpOnly; SameSite=Strict"), response);
		}
	}

	@Test
	void legacyProtocolsAreRefused() {
		assertThrows(SSLHandshakeException.class, () -> {
			try (SSLSocket socket = connect("TLSv1.1")) {
				socket.getSession();
			}
		});
	}

	@Test
	void fingerprintIsSha256OfTheLeafCertificate() {
		assertEquals(32 * 3 - 1, fingerprint.length());
		assertTrue(fingerprint.matches("([0-9A-F]{2}:){31}[0-9A-F]{2}"), fingerprint);
	}
}
