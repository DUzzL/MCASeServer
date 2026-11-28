package de.mcaseserver.web.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.mcaseserver.web.config.ConfigLoader.LoadResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {
	private static final PanelConfig DEFAULTS = PanelConfig.defaults();

	private static String obj(String section, String body) {
		return "{\"" + section + "\":{" + body + "}}";
	}

	private static void assertValid(String json) {
		LoadResult r = ConfigLoader.parse(json);
		assertTrue(r.ok(), "expected valid but got " + r.errors() + " for " + json);
	}

	private static void assertInvalid(String json, String expectedPath) {
		LoadResult r = ConfigLoader.parse(json);
		assertFalse(r.ok(), "expected an error for " + json);
		assertTrue(r.errors().stream().anyMatch(e -> e.startsWith(expectedPath)),
			"expected an error at " + expectedPath + " but got " + r.errors() + " for " + json);
		assertEquals(DEFAULTS.withEnabled(false), r.config(), "invalid configs must come back disabled");
	}

	// ---- defaults, round trip, file creation ----

	@Test
	void defaultsMatchArchitectureDocument() {
		PanelConfig c = PanelConfig.defaults();
		assertTrue(c.enabled());
		assertEquals("127.0.0.1", c.network().bindAddress());
		assertEquals(8124, c.network().port());
		assertEquals("", c.network().publicBaseUrl());
		assertTrue(c.network().allowedHosts().isEmpty());
		assertTrue(c.network().trustedProxies().isEmpty());
		assertTrue(c.network().ipAllowlist().isEmpty());
		assertFalse(c.network().allowInsecureHttp());
		assertEquals(new TlsConfig(false, "", "", "", "", true), c.tls());
		assertEquals(4, c.auth().minPermissionLevel());
		assertFalse(c.auth().requireTotp());
		assertTrue(c.auth().allowIngameTokenLogin());
		assertFalse(c.auth().trustProxyForwardedIdentity());
		assertEquals(0, c.auth().stepUpGraceMinutes());
		assertEquals(new Argon2Config(65536, 3, 1), c.auth().argon2());
		assertEquals(new SessionConfig(30, 480, 3), c.sessions());
		assertEquals(new RateLimitConfig(5, 128, 16), c.rateLimits());
		assertEquals(new LimitsConfig(0, 2, 128, 1024, 0.25, 45, 1073741824L, 33554432, 16777216, 8L << 30), c.limits());
		assertEquals(new WriteConfig(60, ""), c.write());
		assertFalse(c.features().unsafeScripts());
		assertEquals(new JobsConfig(14, 24), c.jobs());
		assertEquals(List.of("mcaseserver/import"), c.paths().importRoots());
		assertEquals(new AuditConfig(90), c.audit());
	}

	@Test
	void defaultsRoundTrip() {
		String json = ConfigLoader.toJsonString(DEFAULTS);
		LoadResult r = ConfigLoader.parse(json);
		assertTrue(r.ok(), r.errors().toString());
		assertTrue(r.warnings().isEmpty(), r.warnings().toString());
		assertEquals(DEFAULTS, r.config());
	}

	@Test
	void nonDefaultConfigRoundTrips() {
		PanelConfig custom = new PanelConfig(false,
			new NetworkConfig("::", 9443, "https://panel.example.com", List.of("panel.example.com", "[::1]:8124"),
				List.of(Cidr.parse("127.0.0.1/32"), Cidr.parse("fd00::/8")), List.of(Cidr.parse("203.0.113.0/24")),
				true),
			new TlsConfig(true, "tls/cert.pem", "tls/key.pem", "", "", false),
			new AuthConfig(2, true, false, true, 5, new Argon2Config(32768, 4, 2)),
			new SessionConfig(15, 60, 5),
			new RateLimitConfig(10, 256, 32),
			new LimitsConfig(8, 4, 512, 0, 0.5, 100, 2L << 30, 1 << 20, 64 << 10, 8L << 30),
			new WriteConfig(30, "Maintenance"),
			new FeaturesConfig(true),
			new JobsConfig(7, 48),
			new PathsConfig(List.of("a/b", "c")),
			new AuditConfig(30));
		LoadResult r = ConfigLoader.parse(ConfigLoader.toJsonString(custom));
		assertTrue(r.ok(), r.errors().toString());
		assertEquals(custom, r.config());
	}

	@Test
	void missingFileIsCreatedAtomicallyWithDefaults(@TempDir Path dir) throws IOException {
		Path file = dir.resolve("config").resolve("mcaseserver.json");
		LoadResult r = ConfigLoader.load(file);
		assertTrue(r.ok());
		assertTrue(r.warnings().isEmpty(), r.warnings().toString());
		assertEquals(DEFAULTS, r.config());
		assertTrue(Files.isRegularFile(file));
		try (Stream<Path> files = Files.list(file.getParent())) {
			assertEquals(List.of(file.getFileName().toString()),
				files.map(p -> p.getFileName().toString()).toList(), "no temp files may remain");
		}
		String text = Files.readString(file, StandardCharsets.UTF_8);
		assertTrue(text.contains("\"_doc\""));
		assertTrue(text.contains("docs/security.md"));
		assertTrue(text.contains("\n  \"network\": {"), "pretty printed");
		assertTrue(text.endsWith("}\n"));

		JsonObject written = JsonParser.parseString(text).getAsJsonObject();
		assertEquals(8124, written.getAsJsonObject("network").get("port").getAsInt());
		assertEquals(16777216, written.getAsJsonObject("limits").get("maxSelectionCsvBytes").getAsInt());
		assertFalse(written.getAsJsonObject("features").get("unsafeScripts").getAsBoolean());
		assertFalse(written.getAsJsonObject("auth").get("trustProxyForwardedIdentity").getAsBoolean());
		assertTrue(written.getAsJsonObject("network").getAsJsonArray("allowedHosts").isEmpty());
		assertEquals(65536, written.getAsJsonObject("auth").getAsJsonObject("argon2").get("memoryKiB").getAsInt());
		assertEquals("_doc", written.keySet().iterator().next(), "_doc comes first");

		// Loading the generated file again reproduces the defaults without warnings and does not rewrite it.
		long modified = Files.getLastModifiedTime(file).toMillis();
		LoadResult again = ConfigLoader.load(file);
		assertTrue(again.ok() && again.warnings().isEmpty(), again.toString());
		assertEquals(DEFAULTS, again.config());
		assertEquals(modified, Files.getLastModifiedTime(file).toMillis());
	}

	@Test
	void existingFileIsNeverOverwritten(@TempDir Path dir) throws IOException {
		Path file = dir.resolve("mcaseserver.json");
		Files.writeString(file, "{\"network\":{\"port\":9000}}", StandardCharsets.UTF_8);
		LoadResult r = ConfigLoader.load(file);
		assertTrue(r.ok());
		assertEquals(9000, r.config().network().port());
		assertEquals("{\"network\":{\"port\":9000}}", Files.readString(file));
	}

	@Test
	void failureToWriteDefaultsIsOnlyAWarning(@TempDir Path dir) throws IOException {
		Path blocker = dir.resolve("config");
		Files.writeString(blocker, "this is a file, not a directory");
		LoadResult r = ConfigLoader.load(blocker.resolve("mcaseserver.json"));
		assertTrue(r.ok());
		assertEquals(DEFAULTS, r.config());
		assertEquals(1, r.warnings().size());
	}

	@Test
	void unreadableFileIsAnErrorNotAnException(@TempDir Path dir) {
		LoadResult r = ConfigLoader.load(dir);
		assertFalse(r.ok());
		assertFalse(r.config().enabled());
	}

	@Test
	void oversizedFileIsAnError(@TempDir Path dir) throws IOException {
		Path file = dir.resolve("big.json");
		Files.write(file, new byte[(1 << 20) + 1]);
		LoadResult r = ConfigLoader.load(file);
		assertFalse(r.ok());
		assertFalse(r.config().enabled());
	}

	@Test
	void invalidUtf8IsAnError(@TempDir Path dir) throws IOException {
		Path file = dir.resolve("bad.json");
		Files.write(file, new byte[] {'{', (byte) 0xC3, (byte) 0x28, '}'});
		assertFalse(ConfigLoader.load(file).ok());
	}

	@Test
	void emptyObjectYieldsDefaults() {
		LoadResult r = ConfigLoader.parse("{}");
		assertTrue(r.ok());
		assertTrue(r.warnings().isEmpty());
		assertEquals(DEFAULTS, r.config());
	}

	@Test
	void partialConfigKeepsOtherDefaults() {
		LoadResult r = ConfigLoader.parse("{\"network\":{\"port\":9000},\"audit\":{\"retentionDays\":7}}");
		assertTrue(r.ok(), r.errors().toString());
		assertEquals(9000, r.config().network().port());
		assertEquals("127.0.0.1", r.config().network().bindAddress());
		assertEquals(7, r.config().audit().retentionDays());
		assertEquals(DEFAULTS.sessions(), r.config().sessions());
	}

	// ---- unknown keys and malformed input ----

	@Test
	void unknownKeysProduceWarningsWithPaths() {
		LoadResult r = ConfigLoader.parse("""
			{"_doc":"hello","foo":1,"network":{"bar":2,"port":8124},
			 "auth":{"argon2":{"memoryKiB":65536,"extra":true},"x":1},"limits":{"nope":1},"features":{"y":1}}""");
		assertTrue(r.ok(), r.errors().toString());
		assertEquals(DEFAULTS, r.config());
		assertEquals(List.of("foo: unknown key (ignored)", "network.bar: unknown key (ignored)",
			"auth.argon2.extra: unknown key (ignored)", "auth.x: unknown key (ignored)",
			"limits.nope: unknown key (ignored)", "features.y: unknown key (ignored)").stream().sorted().toList(),
			r.warnings().stream().sorted().toList());
	}

	@Test
	void manyWarningsAreCapped() {
		StringBuilder sb = new StringBuilder("{");
		for (int i = 0; i < 1000; i++) {
			sb.append("\"k").append(i).append("\":1,");
		}
		sb.append("\"enabled\":true}");
		LoadResult r = ConfigLoader.parse(sb.toString());
		assertTrue(r.ok());
		assertTrue(r.warnings().size() <= 201, "size " + r.warnings().size());
	}

	@Test
	void malformedJsonIsAnErrorNotAnException() {
		String[] bad = {"", "   ", "{", "}", "{\"a\":", "[1,2]", "null", "42", "\"text\"", "not json at all",
			"{} trailing", "{\"network\":{\"port\":}}", "{\"enabled\":tru}", "{'a':"};
		for (String text : bad) {
			LoadResult r = ConfigLoader.parse(text);
			assertFalse(r.ok(), "should fail: " + text);
			assertFalse(r.errors().isEmpty());
			assertEquals(DEFAULTS.withEnabled(false), r.config());
		}
		assertNotNull(ConfigLoader.parse(null));
		assertFalse(ConfigLoader.parse(null).ok());
	}

	@Test
	void deeplyNestedJsonDoesNotThrow() {
		String deep = "[".repeat(100_000);
		assertFalse(ConfigLoader.parse(deep).ok());
		assertFalse(ConfigLoader.parse("{\"a\":" + deep).ok());
	}

	@Test
	void wrongTypesAreErrors() {
		assertInvalid("{\"enabled\":\"yes\"}", "enabled");
		assertInvalid("{\"enabled\":1}", "enabled");
		assertInvalid("{\"network\":5}", "network");
		assertInvalid("{\"network\":[]}", "network");
		assertInvalid("{\"network\":null}", "network");
		assertInvalid(obj("network", "\"port\":\"8124\""), "network.port");
		assertInvalid(obj("network", "\"port\":true"), "network.port");
		assertInvalid(obj("network", "\"port\":80.5"), "network.port");
		assertInvalid(obj("network", "\"port\":null"), "network.port");
		assertInvalid(obj("network", "\"port\":NaN"), "network.port");
		assertInvalid(obj("network", "\"port\":1e999999999"), "network.port");
		assertInvalid(obj("network", "\"bindAddress\":127"), "network.bindAddress");
		assertInvalid(obj("network", "\"allowedHosts\":\"example.com\""), "network.allowedHosts");
		assertInvalid(obj("network", "\"allowedHosts\":[1]"), "network.allowedHosts[0]");
		assertInvalid(obj("network", "\"trustedProxies\":{}"), "network.trustedProxies");
		assertInvalid(obj("network", "\"ipAllowlist\":[null]"), "network.ipAllowlist[0]");
		assertInvalid(obj("network", "\"allowInsecureHttp\":\"false\""), "network.allowInsecureHttp");
		assertInvalid(obj("tls", "\"hsts\":0"), "tls.hsts");
		assertInvalid(obj("tls", "\"certFile\":5"), "tls.certFile");
		assertInvalid(obj("limits", "\"maxHeapFraction\":\"0.25\""), "limits.maxHeapFraction");
		assertInvalid(obj("auth", "\"argon2\":3"), "auth.argon2");
		assertInvalid(obj("paths", "\"importRoots\":\"x\""), "paths.importRoots");
		assertInvalid(obj("write", "\"kickMessage\":[]"), "write.kickMessage");
	}

	@Test
	void integralNumbersInOtherNotationsAreAccepted() {
		LoadResult r = ConfigLoader.parse(obj("network", "\"port\":9000.0"));
		assertTrue(r.ok(), r.errors().toString());
		assertEquals(9000, r.config().network().port());
		assertEquals(1000, ConfigLoader.parse(obj("limits", "\"pauseAboveMspt\":1e3")).config().limits().pauseAboveMspt());
	}

	@Test
	void multipleErrorsAreAllReported() {
		LoadResult r = ConfigLoader.parse(
			"{\"network\":{\"port\":0,\"bindAddress\":\"nope\"},\"auth\":{\"minPermissionLevel\":9},\"audit\":{\"retentionDays\":0}}");
		assertEquals(4, r.errors().size(), r.errors().toString());
	}

	@Test
	void resultListsAreImmutable() {
		LoadResult r = ConfigLoader.parse("{}");
		assertThrows(UnsupportedOperationException.class, () -> r.errors().add("x"));
		assertThrows(UnsupportedOperationException.class, () -> r.warnings().add("x"));
	}

	// ---- validation rules: each rule has invalid and valid cases ----

	@Test
	void networkValidation() {
		for (String bad : new String[] {"0", "-1", "65536", "100000"}) {
			assertInvalid(obj("network", "\"port\":" + bad), "network.port");
		}
		for (String good : new String[] {"1", "8124", "65535"}) {
			assertValid(obj("network", "\"port\":" + good));
		}

		for (String bad : new String[] {"localhost", "example.com", "", "256.0.0.1", "1.2.3", "::g", " 127.0.0.1",
			"127.0.0.1:8124", "[::1]", "01.2.3.4", "fe80::1%eth0", "127.0.0.1/8"}) {
			assertInvalid(obj("network", "\"bindAddress\":\"" + bad + "\""), "network.bindAddress");
		}
		for (String good : new String[] {"127.0.0.1", "0.0.0.0", "192.168.1.5", "::", "::1", "2001:db8::1",
			"::ffff:10.0.0.1"}) {
			assertValid(obj("network", "\"bindAddress\":\"" + good + "\""));
		}
	}

	@Test
	void publicBaseUrlValidation() {
		for (String bad : new String[] {"example.com", "//example.com", "ftp://example.com", "https://",
			"https://example.com/panel", "https://example.com/a/", "https://example.com?x=1", "https://example.com/?",
			"https://example.com#frag", "https://example.com/#", "https://user@example.com", "https://user:pw@example.com",
			"https://exa mple.com", "https://example.com:99999", "https://example.com:0", "https://example.com:abc",
			"javascript:alert(1)", "https://under_score.example", "https://example.com/%2f", "HTTPS:", "https://exämple.com"}) {
			assertInvalid(obj("network", "\"publicBaseUrl\":\"" + bad + "\""), "network.publicBaseUrl");
		}
		for (String good : new String[] {"", "https://panel.example.com", "https://panel.example.com/",
			"http://localhost:8124", "http://127.0.0.1:8124/", "https://[::1]:8124", "https://[2001:db8::1]",
			"HTTPS://Panel.Example.com:8443", "https://panel.example.com:65535"}) {
			assertValid(obj("network", "\"publicBaseUrl\":\"" + good + "\""));
		}
	}

	@Test
	void cidrListValidation() {
		for (String key : new String[] {"trustedProxies", "ipAllowlist"}) {
			for (String bad : new String[] {"example.com", "10.0.0.0/33", "1.2.3.4/", "::1/129", "10.0.0", "", "10.0.0.0/8 "}) {
				assertInvalid(obj("network", "\"" + key + "\":[\"127.0.0.1\",\"" + bad + "\"]"), "network." + key + "[1]");
			}
			LoadResult ok = ConfigLoader.parse(obj("network", "\"" + key + "\":[\"127.0.0.1\",\"10.0.0.0/8\",\"fd00::/8\",\"::1\"]"));
			assertTrue(ok.ok(), ok.errors().toString());
			List<Cidr> parsed = key.equals("trustedProxies") ? ok.config().network().trustedProxies()
				: ok.config().network().ipAllowlist();
			assertEquals(List.of(Cidr.parse("127.0.0.1/32"), Cidr.parse("10.0.0.0/8"), Cidr.parse("fd00::/8"),
				Cidr.parse("::1/128")), parsed);
			assertValid(obj("network", "\"" + key + "\":[]"));
		}
	}

	@Test
	void trustingEveryClientAsProxyWarns() {
		LoadResult r = ConfigLoader.parse(obj("network", "\"trustedProxies\":[\"0.0.0.0/0\"]"));
		assertTrue(r.ok());
		assertEquals(1, r.warnings().size());
		assertTrue(r.warnings().get(0).startsWith("network.trustedProxies"));
		assertTrue(ConfigLoader.parse(obj("network", "\"trustedProxies\":[\"::/0\"]")).warnings().size() == 1);
		assertTrue(ConfigLoader.parse(obj("network", "\"ipAllowlist\":[\"0.0.0.0/0\"]")).warnings().isEmpty());
	}

	@Test
	void allowedHostsValidation() {
		for (String bad : new String[] {"a/b", "a@b", "a b", "http://a", "a:0", "a:65536", "a:b", "a:", ":80", "",
			"-a.com", "a-.com", "a..com", ".a.com", "a.com.", "a_b.com", "m\\u00fcnchen.de", "*.example.com", "a:1:2",
			"[::1", "[::1]x", "[example]", "[1.2.3.4]", "a.com/", "a.com?x", "a\\tb", "a:+80"}) {
			assertInvalid(obj("network", "\"allowedHosts\":[\"" + bad + "\"]"), "network.allowedHosts[0]");
		}
		for (String good : new String[] {"localhost", "panel.example.com", "panel.example.com:8443", "127.0.0.1:8124",
			"[::1]", "[::1]:8124", "[2001:db8::1]:443", "a", "a-b.c-d.example", "a:1", "a:65535"}) {
			LoadResult r = ConfigLoader.parse(obj("network", "\"allowedHosts\":[\"" + good + "\"]"));
			assertTrue(r.ok(), good + " -> " + r.errors());
			assertEquals(List.of(good), r.config().network().allowedHosts());
		}
	}

	@Test
	void allowedHostsAreLowerCasedAndDeduplicated() {
		LoadResult r = ConfigLoader.parse(obj("network",
			"\"allowedHosts\":[\"Panel.Example.COM\",\"panel.example.com\",\"PANEL.example.com:8443\"]"));
		assertTrue(r.ok());
		assertEquals(List.of("panel.example.com", "panel.example.com:8443"), r.config().network().allowedHosts());
	}

	@Test
	void nonAsciiHostIsRejectedEvenIfItLowerCasesToAscii() {
		// U+212A KELVIN SIGN lower-cases to ASCII 'k'.
		String kelvin = String.valueOf((char) 0x212A);
		assertInvalid(obj("network", "\"allowedHosts\":[\"" + kelvin + "ube.example\"]"), "network.allowedHosts[0]");
	}

	@Test
	void tlsValidation() {
		assertValid(obj("tls", "\"enabled\":false"));
		assertValid(obj("tls", "\"enabled\":false,\"certFile\":\"only-cert.pem\""));
		assertValid(obj("tls", "\"enabled\":true,\"certFile\":\"c.pem\",\"keyFile\":\"k.pem\""));
		assertValid(obj("tls", "\"enabled\":true,\"keystoreFile\":\"ks.p12\",\"keystorePassword\":\"x\""));
		assertValid(obj("tls", "\"enabled\":true,\"certFile\":\"/etc/ssl/c.pem\",\"keyFile\":\"../k.pem\""));

		assertInvalid(obj("tls", "\"enabled\":true"), "tls:");
		assertInvalid(obj("tls", "\"enabled\":true,\"certFile\":\"c.pem\""), "tls:");
		assertInvalid(obj("tls", "\"enabled\":true,\"keyFile\":\"k.pem\""), "tls:");
		assertInvalid(obj("tls", "\"enabled\":true,\"certFile\":\"c.pem\",\"keyFile\":\"k.pem\",\"keystoreFile\":\"s.p12\""),
			"tls:");
		assertInvalid(obj("tls", "\"certFile\":\"a\\u0000b\""), "tls.certFile");
		assertInvalid(obj("tls", "\"certFile\":\"" + "x".repeat(1025) + "\""), "tls.certFile");

		LoadResult w = ConfigLoader.parse(obj("tls",
			"\"enabled\":true,\"certFile\":\"c.pem\",\"keyFile\":\"k.pem\",\"keystorePassword\":\"unused\""));
		assertTrue(w.ok());
		assertEquals(1, w.warnings().size());
	}

	@Test
	void secretsNeverAppearInMessagesOrToString() {
		String secret = "S3cr3t-Passw0rd!";
		String[] inputs = {
			obj("tls", "\"enabled\":true,\"keystorePassword\":\"" + secret + "\""),
			obj("tls", "\"enabled\":true,\"certFile\":\"c.pem\",\"keyFile\":\"k.pem\",\"keystorePassword\":\"" + secret + "\""),
			obj("tls", "\"keystorePassword\":\"" + secret + "\",\"unknownKey\":1,\"hsts\":\"x\""),
			obj("tls", "\"keystorePassword\":\"" + secret + "\"") .replace("}}", ",\"keystorePassword2\":1}}"),
			"{\"tls\":{\"keystorePassword\":\"" + secret + "\"",
			"{\"tls\":{\"keystorePassword\":\"" + secret + "\"} trailing",
			"{\"tls\":{\"keystorePassword\":\"" + secret + "\"},\"network\":{\"port\":\"" + secret + "\"}}",
			obj("tls", "\"keystorePassword\":\"" + secret + "x".repeat(1100) + "\""),
		};
		for (String input : inputs) {
			LoadResult r = ConfigLoader.parse(input);
			for (String message : r.errors()) {
				assertFalse(message.contains(secret), message);
			}
			for (String message : r.warnings()) {
				assertFalse(message.contains(secret), message);
			}
			assertFalse(r.config().toString().contains(secret));
		}
		// A valid keystore password must survive loading but not appear in toString().
		LoadResult ok = ConfigLoader.parse(obj("tls", "\"enabled\":true,\"keystoreFile\":\"k.p12\",\"keystorePassword\":\"" + secret + "\""));
		assertTrue(ok.ok());
		assertEquals(secret, ok.config().tls().keystorePassword());
		assertFalse(ok.config().tls().toString().contains(secret));
		assertFalse(ok.config().toString().contains(secret));
	}

	@Test
	void authValidation() {
		for (String bad : new String[] {"0", "5", "-1", "2.5", "\"4\""}) {
			assertInvalid(obj("auth", "\"minPermissionLevel\":" + bad), "auth.minPermissionLevel");
		}
		for (String good : new String[] {"1", "2", "3", "4"}) {
			assertValid(obj("auth", "\"minPermissionLevel\":" + good));
		}
		assertInvalid(obj("auth", "\"stepUpGraceMinutes\":-1"), "auth.stepUpGraceMinutes");
		assertInvalid(obj("auth", "\"stepUpGraceMinutes\":61"), "auth.stepUpGraceMinutes");
		assertValid(obj("auth", "\"stepUpGraceMinutes\":0"));
		assertValid(obj("auth", "\"stepUpGraceMinutes\":60"));
		assertValid(obj("auth", "\"requireTotp\":true,\"allowIngameTokenLogin\":false,\"trustProxyForwardedIdentity\":true"));
		assertInvalid(obj("auth", "\"requireTotp\":\"true\""), "auth.requireTotp");
	}

	@Test
	void argon2Validation() {
		String[][] invalid = {
			{"memoryKiB", "8191"}, {"memoryKiB", "1048577"}, {"memoryKiB", "0"},
			{"iterations", "0"}, {"iterations", "11"},
			{"parallelism", "0"}, {"parallelism", "5"},
		};
		for (String[] c : invalid) {
			assertInvalid(obj("auth", "\"argon2\":{\"" + c[0] + "\":" + c[1] + "}"), "auth.argon2." + c[0]);
		}
		String[][] valid = {
			{"memoryKiB", "8192"}, {"memoryKiB", "1048576"}, {"iterations", "1"}, {"iterations", "10"},
			{"parallelism", "1"}, {"parallelism", "4"},
		};
		for (String[] c : valid) {
			assertValid(obj("auth", "\"argon2\":{\"" + c[0] + "\":" + c[1] + "}"));
		}
		LoadResult r = ConfigLoader.parse(obj("auth", "\"argon2\":{\"memoryKiB\":8192}"));
		assertEquals(new Argon2Config(8192, 3, 1), r.config().auth().argon2());
	}

	@Test
	void sessionValidation() {
		assertInvalid(obj("sessions", "\"idleTimeoutMinutes\":0"), "sessions.idleTimeoutMinutes");
		assertInvalid(obj("sessions", "\"idleTimeoutMinutes\":1441,\"maxLifetimeMinutes\":5000"), "sessions.idleTimeoutMinutes");
		assertValid(obj("sessions", "\"idleTimeoutMinutes\":1"));
		assertValid(obj("sessions", "\"idleTimeoutMinutes\":1440,\"maxLifetimeMinutes\":1440"));
		assertInvalid(obj("sessions", "\"maxLifetimeMinutes\":10081"), "sessions.maxLifetimeMinutes");
		assertValid(obj("sessions", "\"maxLifetimeMinutes\":10080"));
		assertInvalid(obj("sessions", "\"idleTimeoutMinutes\":60,\"maxLifetimeMinutes\":59"), "sessions.maxLifetimeMinutes");
		assertValid(obj("sessions", "\"idleTimeoutMinutes\":60,\"maxLifetimeMinutes\":60"));
		// Lifetime below the default idle timeout (30) while idle is left at its default.
		assertInvalid(obj("sessions", "\"maxLifetimeMinutes\":10"), "sessions.maxLifetimeMinutes");
		assertInvalid(obj("sessions", "\"maxPerAccount\":0"), "sessions.maxPerAccount");
		assertInvalid(obj("sessions", "\"maxPerAccount\":21"), "sessions.maxPerAccount");
		assertValid(obj("sessions", "\"maxPerAccount\":1"));
		assertValid(obj("sessions", "\"maxPerAccount\":20"));
	}

	@Test
	void rateLimitValidation() {
		for (String key : new String[] {"loginPerIpPerMinute", "maxConnections", "maxConnectionsPerIp"}) {
			assertInvalid(obj("rateLimits", "\"" + key + "\":0"), "rateLimits." + key);
			assertInvalid(obj("rateLimits", "\"" + key + "\":-5"), "rateLimits." + key);
			assertInvalid(obj("rateLimits", "\"" + key + "\":1000001"), "rateLimits." + key);
			assertValid(obj("rateLimits", "\"" + key + "\":1"));
			assertValid(obj("rateLimits", "\"" + key + "\":1000000"));
		}
		LoadResult warn = ConfigLoader.parse(obj("rateLimits", "\"maxConnections\":10,\"maxConnectionsPerIp\":20"));
		assertTrue(warn.ok());
		assertEquals(1, warn.warnings().size());
	}

	@Test
	void limitsValidation() {
		long mib = 1L << 20;
		Object[][] cases = {
			{"tileThreads", -1L, 0L, 64L, 65L},
			{"maxConcurrentJobs", 0L, 1L, 16L, 17L},
			{"tileCacheMemoryMb", 15L, 16L, 8192L, 8193L},
			{"tileCacheDiskMb", -1L, 0L, 1048576L, 1048577L},
			{"pauseAboveMspt", 9L, 10L, 1000L, 1001L},
			{"maxUploadBytes", mib - 1, mib, 16L << 30, (16L << 30) + 1},
			{"maxChunkBytes", mib - 1, mib, 256 * mib, 256 * mib + 1},
			{"maxSelectionCsvBytes", (64L << 10) - 1, 64L << 10, 256 * mib, 256 * mib + 1},
		};
		for (Object[] c : cases) {
			String key = (String) c[0];
			assertInvalid(obj("limits", "\"" + key + "\":" + c[1]), "limits." + key);
			assertValid(obj("limits", "\"" + key + "\":" + c[2]));
			assertValid(obj("limits", "\"" + key + "\":" + c[3]));
			assertInvalid(obj("limits", "\"" + key + "\":" + c[4]), "limits." + key);
		}
		LoadResult big = ConfigLoader.parse(obj("limits", "\"maxUploadBytes\":" + (16L << 30)));
		assertEquals(16L << 30, big.config().limits().maxUploadBytes());
	}

	@Test
	void heapFractionValidation() {
		for (String bad : new String[] {"0", "0.04", "0.049999", "0.81", "1", "-0.25", "1e1"}) {
			assertInvalid(obj("limits", "\"maxHeapFraction\":" + bad), "limits.maxHeapFraction");
		}
		for (String good : new String[] {"0.05", "0.25", "0.5", "0.8", "5e-2"}) {
			assertValid(obj("limits", "\"maxHeapFraction\":" + good));
		}
		assertEquals(0.8, ConfigLoader.parse(obj("limits", "\"maxHeapFraction\":0.8")).config().limits().maxHeapFraction());
	}

	@Test
	void writeValidation() {
		assertInvalid(obj("write", "\"unloadTimeoutSeconds\":4"), "write.unloadTimeoutSeconds");
		assertInvalid(obj("write", "\"unloadTimeoutSeconds\":601"), "write.unloadTimeoutSeconds");
		assertValid(obj("write", "\"unloadTimeoutSeconds\":5"));
		assertValid(obj("write", "\"unloadTimeoutSeconds\":600"));
		assertInvalid(obj("write", "\"kickMessage\":\"" + "m".repeat(257) + "\""), "write.kickMessage");
		assertInvalid(obj("write", "\"kickMessage\":\"line1\\nline2\""), "write.kickMessage");
		assertValid(obj("write", "\"kickMessage\":\"" + "m".repeat(256) + "\""));
		assertValid(obj("write", "\"kickMessage\":\"Maintenance, back soon\""));
	}

	@Test
	void featuresValidation() {
		assertValid(obj("features", "\"unsafeScripts\":true"));
		assertTrue(ConfigLoader.parse(obj("features", "\"unsafeScripts\":true")).config().features().unsafeScripts());
		assertInvalid(obj("features", "\"unsafeScripts\":\"true\""), "features.unsafeScripts");
		assertInvalid(obj("features", "\"unsafeScripts\":1"), "features.unsafeScripts");
	}

	@Test
	void jobsValidation() {
		assertInvalid(obj("jobs", "\"retentionDays\":0"), "jobs.retentionDays");
		assertInvalid(obj("jobs", "\"retentionDays\":3651"), "jobs.retentionDays");
		assertValid(obj("jobs", "\"retentionDays\":1"));
		assertValid(obj("jobs", "\"retentionDays\":3650"));
		assertInvalid(obj("jobs", "\"exportRetentionHours\":0"), "jobs.exportRetentionHours");
		assertInvalid(obj("jobs", "\"exportRetentionHours\":87601"), "jobs.exportRetentionHours");
		assertValid(obj("jobs", "\"exportRetentionHours\":1"));
		assertValid(obj("jobs", "\"exportRetentionHours\":87600"));
	}

	@Test
	void importRootValidation() {
		for (String bad : new String[] {"..", "../x", "a/../b", "a/..", "/abs", "\\\\abs", "C:/x", "C:\\\\x", "a\\\\..\\\\b",
			"a//b", "", "/", "...", "a/.../b", "x:y"}) {
			assertInvalid(obj("paths", "\"importRoots\":[\"ok\",\"" + bad + "\"]"), "paths.importRoots[1]");
		}
		LoadResult r = ConfigLoader.parse(obj("paths",
			"\"importRoots\":[\"mcaseserver/import\",\"imports/\",\"a b/c\",\"x.y/z\",\"./here\",\"..hidden\",\"a\\\\b\"]"));
		assertTrue(r.ok(), r.errors().toString());
		assertEquals(7, r.config().paths().importRoots().size());
		assertValid(obj("paths", "\"importRoots\":[]"));
		assertInvalid(obj("paths", "\"importRoots\":[\"" + "a/".repeat(600) + "\"]"), "paths.importRoots[0]");
	}

	@Test
	void auditValidation() {
		assertInvalid(obj("audit", "\"retentionDays\":0"), "audit.retentionDays");
		assertInvalid(obj("audit", "\"retentionDays\":3651"), "audit.retentionDays");
		assertValid(obj("audit", "\"retentionDays\":1"));
		assertValid(obj("audit", "\"retentionDays\":3650"));
	}

	@Test
	void errorMessagesAreSingleLine() {
		LoadResult r = ConfigLoader.parse(obj("network", "\"bindAddress\":\"a\\nb\",\"allowedHosts\":[\"x\\ny\"],\"unknown\\nkey\":1"));
		for (String m : Stream.concat(r.errors().stream(), r.warnings().stream()).toList()) {
			assertFalse(m.contains("\n") || m.contains("\r"), m);
		}
	}
}
