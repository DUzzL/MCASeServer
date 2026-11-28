package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.SecurityHarness.ALICE_PASSWORD;
import static de.mcaseserver.web.security.SecurityHarness.json;
import static de.mcaseserver.web.security.SecurityHarness.remote;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.security.SecurityHarness.Result;
import de.mcaseserver.web.security.SecurityHarness.Rq;
import de.mcaseserver.web.security.SecurityHarness.Sess;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Malformed requests, oversized fields, path tricks and unsupported methods: refused, never a server error. */
class InputHardeningSecurityTest {
	@TempDir
	Path dir;
	SecurityHarness h;

	@BeforeEach
	void setUp() throws Exception {
		h = new SecurityHarness(dir);
		h.seedStandardAccounts();
	}

	/** Bodies that are not a single, strictly valid JSON object. */
	private static Map<String, byte[]> malformedBodies() {
		Map<String, byte[]> bodies = new LinkedHashMap<>();
		String[] texts = {"", " ", "{", "}", "not json", "[]", "[{}]", "null", "\"str\"", "123", "true", "{} x", "{}{}",
				"{} {}", "{}\u0000", "{\"a\":1,}", "{,}", "{\"a\"}", "{\"a\":}", "{name:\"x\"}", "{'name':'x'}",
				"{\"name\":Alice}", "{\"name\":\"Alice\"", "{\"a\":/*c*/1}", "/* c */{}", "// c\n{}", "# c\n{}",
				"{\"a\":1} // c", "{\"a\":NaN}", "{\"a\":Infinity}", "{\"a\":-Infinity}", "{\"a\":01}", "{\"a\":.5}",
				"{\"a\":+1}", "{\"a\":0x10}", "{\"a\":\"\\x41\"}", "{\"a\":\"\\u12\"}", "{\"a\":\"line\nbreak\"}",
				"{\"a\":\"tab\there\"}", "{\"a\":1;\"b\":2}", "{\"a\"=1}", "{\"a\"=>1}", "[1,2]", "{\"a\":[}",
				"{\"a\":{\"b\":}}", ")]}',\n{}",
				// deeper than 8 levels
				"{\"a\":[[[[[[[[[[1]]]]]]]]]]}",
				"{\"a\":{\"a\":{\"a\":{\"a\":{\"a\":{\"a\":{\"a\":{\"a\":{\"a\":{\"a\":1}}}}}}}}}}",
				"[".repeat(100_000), "{\"a\":" + "[".repeat(100_000), "{\"a\":" + "{\"a\":".repeat(50_000)};
		for (String text : texts) {
			bodies.put(abbreviate(text), text.getBytes(StandardCharsets.UTF_8));
		}
		return bodies;
	}

	private static String abbreviate(String s) {
		String escaped = s.replace("\n", "\\n").replace("\t", "\\t").replace("\u0000", "\\0");
		return escaped.length() > 40 ? escaped.substring(0, 40) + "..(" + s.length() + ")" : escaped;
	}

	@Test
	void malformedJsonBodiesAreRejectedWith400OnEveryBodyEndpointPublic() {
		for (String path : new String[] {"/api/auth/login", "/api/auth/setup", "/api/auth/token-login"}) {
			for (Map.Entry<String, byte[]> body : malformedBodies().entrySet()) {
				Result r = h.send(remote("POST", path).body(body.getValue()));
				assertEquals(400, r.status(), path + " with body '" + body.getKey() + "': " + r);
				assertEquals("bad_request", r.error(), path + " with body '" + body.getKey() + "'");
			}
		}
		assertEquals(0, h.sessions.count());
	}

	@Test
	void malformedJsonBodiesAreRejectedWith400OnEveryBodyEndpointAuthenticated() {
		for (String path : new String[] {"/api/auth/step-up", "/api/me/password", "/api/me/totp/confirm"}) {
			Sess s = h.aliceSession();
			for (Map.Entry<String, byte[]> body : malformedBodies().entrySet()) {
				Result r = h.send(h.authed(s, "POST", path).body(body.getValue()));
				assertEquals(400, r.status(), path + " with body '" + body.getKey() + "': " + r);
				assertEquals("bad_request", r.error(), path + " with body '" + body.getKey() + "'");
			}
			assertEquals(200, h.get(s, "/api/me").status(), "malformed input never ends the session");
		}
	}

	@Test
	void wellFormedButUnusableValuesAreRefusedWithoutServerErrors() {
		List<String> bodies = new ArrayList<>(List.of(
				"{}", "{\"name\":null}", "{\"name\":1,\"password\":2}", "{\"name\":true,\"password\":false}",
				"{\"name\":[],\"password\":{}}", "{\"name\":{\"a\":{\"b\":1}},\"password\":[[1]]}",
				"{\"name\":\"Alice\",\"password\":\"\"}", "{\"name\":\"\",\"password\":\"x\"}",
				"{\"name\":1e999,\"password\":-0}", "{\"name\":\"A\",\"password\":\"B\",\"totp\":{\"x\":1}}",
				// extra and duplicate keys
				"{\"name\":\"Nobody\",\"name\":\"Alice\",\"password\":\"x\",\"__proto__\":{\"a\":1}}",
				// shallow nesting inside the limit
				"{\"a\":[[[1]]],\"name\":\"Alice\",\"password\":\"x\"}",
				// valid but oversized / odd text
				json("name", "A".repeat(17), "password", ALICE_PASSWORD),
				json("name", "A".repeat(1_000_000), "password", ALICE_PASSWORD),
				json("name", "Alice", "password", "p".repeat(257)),
				json("name", "Alice", "password", "p".repeat(2_000_000)),
				json("name", "Alice", "password", "x", "totp", "1".repeat(100_000)),
				json("name", "\ud83d\ude00".repeat(16), "password", "x"),
				json("name", "Alice", "password", "\ud800"),
				"{\"name\":\"Alice\",\"password\":\"\\ud800\"}"));
		int i = 0;
		for (String body : bodies) {
			i++;
			Result r = h.send(remote("POST", "/api/auth/login").peer(java.net.InetAddress.ofLiteral("198.18.0." + i))
					.body(body));
			assertEquals(401, r.status(), abbreviate(body) + ": " + abbreviate(r.toString()));
			assertEquals("login_failed", r.error(), abbreviate(body));
		}
	}

	@Test
	void invalidUtf8BodiesNeverCauseServerErrors() {
		byte[][] bodies = {
				{'{', '"', 'n', 'a', 'm', 'e', '"', ':', '"', (byte) 0xff, (byte) 0xfe, '"', '}'},
				{'{', '"', 'n', '"', ':', '"', (byte) 0xc3, '"', '}'},
				{(byte) 0xef, (byte) 0xbb, (byte) 0xbf, '{', '}'},
				{(byte) 0xff, (byte) 0xff},
		};
		for (byte[] body : bodies) {
			Result r = h.send(remote("POST", "/api/auth/login").body(body));
			assertTrue(r.status() == 400 || r.status() == 401, r.toString());
		}
	}

	@Test
	void everyApiErrorBodyIsAJsonObjectWithOnlyAnErrorCode() {
		Result r = h.send(remote("POST", "/api/auth/login").body("{"));
		assertEquals("{\"error\":\"bad_request\"}", r.bodyText());
		assertTrue(r.response.contentType().startsWith("application/json"));
	}

	// ------------------------------------------------------------------ paths

	@Test
	void pathTraversalAndOddPathsAreRejectedAsBadPath() {
		String[] paths = {"/../etc/passwd", "/..", "/api/../api/me", "/%2e%2e/etc/passwd", "/%2e/", "/%2E%2E/", "/a%2fb",
				"/a%2Fb", "/a%252e", "/a%00b", "//", "//api/me", "///etc/passwd", "/api//me", "/\\", "/api\\me",
				"/..\\..\\windows", "/assets/..%2f..%2fsecret", "/\u00e4", "/caf\u00e9", "/\u202e", "/\u0000", "/a\nb",
				"/a\rb", "/a b", "/a\tb", "/a;b", "/a:b", "/a?b", "/a#b", "/*", "/a,b", "/a'b", "/a\"b", "/<script>",
				"/${jndi:ldap://x}", "/a@b", "/a=b", "/a&b", "/a+b", "/a|b", "/~root", "/a..b",
				"/....//", "api/me", "", "*", "http://evil.example/", "http://evil.example/api/me", "/" + "a".repeat(256),
				"/" + "a/".repeat(200), "/\u3042"};
		for (String path : paths) {
			Result r = h.send(remote("GET", path));
			assertEquals(400, r.status(), "path '" + abbreviate(path) + "': " + r);
			assertEquals("bad_path", r.error());
			assertTrue(r.response.close(), "bad paths close the connection");
			assertEquals("{\"error\":\"bad_path\"}", r.bodyText(), "the path must not be echoed");
		}
	}

	@Test
	void badPathIsRefusedForPostAndHeadAsWell() {
		for (String method : new String[] {"POST", "HEAD"}) {
			assertEquals(400, h.send(remote(method, "/../etc/passwd")).status(), method);
			assertEquals(400, h.send(remote(method, "/%2e%2e/")).status(), method);
		}
	}

	@Test
	void pathCheckComesBeforeAuthenticationAndHostChecks() {
		Result r = h.send(remote("GET", "/../x").set("host", "evil.example"));
		assertEquals(400, r.status());
	}

	@Test
	void pathsThatLookSuspiciousButAreNotTraversalAreSimplyNotFound() {
		for (String path : new String[] {"/.", "/a/./b", "/a.b", "/index.html", "/api/me/", "/API/ME", "/api/./me",
				"/.well-known/x", "/" + "a".repeat(255), "/assets/app.js", "/favicon.ico", "/robots.txt", "/api"}) {
			Result r = h.send(remote("GET", path));
			assertEquals(404, r.status(), path + ": " + r);
			assertEquals("{\"error\":\"not_found\"}", r.bodyText(), "the path must not be echoed");
		}
	}

	@Test
	void unauthenticatedProbingOfUnknownPathsRevealsNothingBeyondNotFound() {
		for (String path : new String[] {"/api/admin", "/api/ops/plan", "/api/ops/execute", "/api/events", "/admin",
				"/config/mcaseserver.json", "/accounts.json", "/server.properties", "/logs/latest.log"}) {
			Result r = h.send(remote("GET", path));
			assertEquals(404, r.status(), path);
			assertFalse(r.bodyText().contains(path));
		}
	}

	// ------------------------------------------------------------------ methods

	@Test
	void unsupportedMethodsAreAnswered405AndClose() {
		String[] methods = {"PUT", "DELETE", "PATCH", "OPTIONS", "TRACE", "CONNECT", "PROPFIND", "PURGE", "FOO", "get",
				"Get", "post", "", " ", "GET ", "G\u00c9T"};
		for (String method : methods) {
			Result r = h.send(remote(method, "/api/me"));
			assertEquals(405, r.status(), "method '" + method + "': " + r);
			assertEquals("method_not_allowed", r.error());
			assertTrue(r.response.close());
			Result onRoot = h.send(remote(method, "/"));
			assertEquals(405, onRoot.status(), "method '" + method + "' on /");
		}
	}

	@Test
	void wrongMethodOnAKnownRouteIsAnswered405() {
		Result getOnPost = h.send(remote("GET", "/api/auth/login"));
		assertEquals(405, getOnPost.status());
		Result postOnGet = h.send(remote("POST", "/api/me").body("{}"));
		assertEquals(405, postOnGet.status());
		assertEquals(405, h.send(remote("POST", "/").body("{}")).status());
		// No information about authentication is leaked through the method error.
		assertEquals(405, h.send(h.authed(h.aliceSession(), "POST", "/api/me")).status());
	}

	@Test
	void headIsServedByTheGetRouteWithTheSamePolicy() {
		assertEquals(401, h.send(remote("HEAD", "/api/me")).status());
		Sess s = h.aliceSession();
		assertEquals(200, h.send(h.authed(s, "HEAD", "/api/me")).status());
		assertEquals(405, h.send(remote("HEAD", "/api/auth/login")).status());
	}

	@Test
	void requestsWithExtremeHeaderValuesNeverCauseServerErrors() {
		String huge = "x".repeat(100_000);
		Rq[] requests = {
				remote("GET", "/api/me").cookie(huge),
				remote("GET", "/api/me").cookie(huge + "=" + huge),
				remote("GET", "/api/me").cookie("=;=;;==;"),
				remote("GET", "/api/me").cookie(SecurityHarness.COOKIE_SECURE + "=" + huge),
				remote("GET", "/api/me").header("user-agent", huge),
				remote("GET", "/api/me").header("user-agent", "agent\r\nX-Injected: 1"),
				remote("GET", "/api/me").header("x-csrf-token", huge),
				remote("GET", "/api/me").header("if-none-match", huge).header("accept-encoding", huge),
				remote("POST", "/api/auth/login").body("{}").set("origin", huge),
				remote("POST", "/api/auth/login").body("{}").without("origin").header("referer", "http://[" + huge),
				remote("POST", "/api/auth/login").body("{}").set("content-type", huge),
				remote("GET", "/api/me").header("x-forwarded-for", huge).header("x-forwarded-proto", huge),
		};
		for (Rq rq : requests) {
			Result r = h.send(rq);
			assertTrue(r.status() < 500, r.toString());
		}
	}
}
