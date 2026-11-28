package de.mcaseserver.web.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditLogTest {
	private static final Instant T0 = Instant.parse("2026-10-26T23:59:58.123456Z");

	/** Settable UTC clock. */
	private static final class TestClock extends Clock {
		private volatile Instant now;

		TestClock(Instant now) {
			this.now = now;
		}

		void set(Instant instant) {
			this.now = instant;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			return now;
		}
	}

	private static List<String> lines(Path file) throws IOException {
		String content = Files.readString(file, StandardCharsets.UTF_8);
		if (content.isEmpty()) {
			return List.of();
		}
		assertTrue(content.endsWith("\n"), "file must end with newline");
		return List.of(content.substring(0, content.length() - 1).split("\n", -1));
	}

	private static JsonObject parse(String line) {
		return JsonParser.parseString(line).getAsJsonObject();
	}

	@Test
	void writesOneJsonObjectPerLineWithAllFields(@TempDir Path dir) throws IOException {
		TestClock clock = new TestClock(T0);
		UUID id = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
		try (AuditLog log = new AuditLog(dir, 90, clock)) {
			Map<String, String> details = new LinkedHashMap<>();
			details.put("dimension", "minecraft:overworld");
			details.put("regions", "12");
			assertTrue(log.log(new AuditEvent("login.success", id, "Steve", "203.0.113.5", "198.51.100.1, 10.0.0.1",
				"Mozilla/5.0", "ab12cd34", details, "ok")));
			assertTrue(log.log(AuditEvent.of("logout", null, null, null)));
			assertEquals(0, log.failureCount());
		}
		List<String> lines = lines(dir.resolve("mcaseserver-audit-2026-10-26.log"));
		assertEquals(2, lines.size());
		JsonObject first = parse(lines.get(0));
		assertEquals("2026-10-26T23:59:58.123Z", first.get("time").getAsString());
		assertEquals("login.success", first.get("type").getAsString());
		assertEquals(id.toString(), first.get("account").getAsString());
		assertEquals("Steve", first.get("accountName").getAsString());
		assertEquals("203.0.113.5", first.get("clientIp").getAsString());
		assertEquals("198.51.100.1, 10.0.0.1", first.get("proxyChain").getAsString());
		assertEquals("Mozilla/5.0", first.get("userAgent").getAsString());
		assertEquals("ab12cd34", first.get("sessionTag").getAsString());
		assertEquals("ok", first.get("result").getAsString());
		assertEquals("minecraft:overworld", first.getAsJsonObject("details").get("dimension").getAsString());
		assertEquals("12", first.getAsJsonObject("details").get("regions").getAsString());
		JsonObject second = parse(lines.get(1));
		assertEquals("logout", second.get("type").getAsString());
		assertFalse(second.has("account"));
		assertFalse(second.has("details"));
		assertFalse(second.has("result"));
	}

	@Test
	void appendsToExistingFileAcrossInstances(@TempDir Path dir) throws IOException {
		TestClock clock = new TestClock(T0);
		try (AuditLog log = new AuditLog(dir, 90, clock)) {
			log.log(AuditEvent.of("a", null, null, null));
		}
		try (AuditLog log = new AuditLog(dir, 90, clock)) {
			log.log(AuditEvent.of("b", null, null, null));
		}
		assertEquals(2, lines(dir.resolve("mcaseserver-audit-2026-10-26.log")).size());
	}

	@Test
	void createsMissingDirectory(@TempDir Path dir) throws IOException {
		Path nested = dir.resolve("logs").resolve("audit");
		try (AuditLog log = new AuditLog(nested, 30, new TestClock(T0))) {
			assertTrue(log.log(AuditEvent.of("x", null, null, null)));
		}
		assertTrue(Files.isRegularFile(nested.resolve("mcaseserver-audit-2026-10-26.log")));
	}

	@Test
	void rotatesByUtcDateAtWriteTime(@TempDir Path dir) throws IOException {
		TestClock clock = new TestClock(T0);
		try (AuditLog log = new AuditLog(dir, 90, clock)) {
			log.log(AuditEvent.of("before", null, null, null));
			clock.set(Instant.parse("2026-10-27T00:00:01Z"));
			log.log(AuditEvent.of("after1", null, null, null));
			log.log(AuditEvent.of("after2", null, null, null));
			// A clock that is not at UTC offset must still select the UTC date.
			clock.set(Instant.parse("2026-10-27T23:59:59Z"));
			log.log(AuditEvent.of("lateSameDay", null, null, null));
		}
		assertEquals(1, lines(dir.resolve("mcaseserver-audit-2026-10-26.log")).size());
		List<String> day2 = lines(dir.resolve("mcaseserver-audit-2026-10-27.log"));
		assertEquals(3, day2.size());
		assertEquals("2026-10-27T00:00:01.000Z", parse(day2.get(0)).get("time").getAsString());
	}

	@Test
	void retentionDeletesOnlyOldMatchingFilesAtStartup(@TempDir Path dir) throws IOException {
		// today = 2026-10-26, retention 10 days -> cutoff 2026-10-16; the cutoff day itself is kept.
		String[] keep = {
			"mcaseserver-audit-2026-10-16.log", "mcaseserver-audit-2026-10-26.log",
			"mcaseserver-audit-2026-11-30.log",
			// names that do not match the exact pattern, however old
			"mcaseserver-audit-2020-01-01.log.gz", "mcaseserver-audit-2020-01-01.txt",
			"xmcaseserver-audit-2020-01-01.log", "mcaseserver-audit-2020-01-01.log.bak",
			"mcaseserver-audit-2020-1-1.log", "mcaseserver-audit-.log", "notes.txt",
			"mcaseserver-audit-2020-13-45.log"
		};
		String[] delete = {
			"mcaseserver-audit-2026-10-15.log", "mcaseserver-audit-2020-01-01.log"
		};
		for (String name : keep) {
			Files.writeString(dir.resolve(name), "x");
		}
		for (String name : delete) {
			Files.writeString(dir.resolve(name), "x");
		}
		Files.createDirectory(dir.resolve("mcaseserver-audit-2019-01-01.log"));
		try (AuditLog log = new AuditLog(dir, 10, new TestClock(Instant.parse("2026-10-26T12:00:00Z")))) {
			assertEquals(0, log.failureCount());
		}
		for (String name : keep) {
			assertTrue(Files.exists(dir.resolve(name)), name + " must be kept");
		}
		for (String name : delete) {
			assertFalse(Files.exists(dir.resolve(name)), name + " must be deleted");
		}
		assertTrue(Files.isDirectory(dir.resolve("mcaseserver-audit-2019-01-01.log")), "directories are never deleted");
	}

	@Test
	void retentionRunsOnRotation(@TempDir Path dir) throws IOException {
		TestClock clock = new TestClock(Instant.parse("2026-10-01T12:00:00Z"));
		try (AuditLog log = new AuditLog(dir, 2, clock)) {
			log.log(AuditEvent.of("d1", null, null, null));
			assertTrue(Files.exists(dir.resolve("mcaseserver-audit-2026-10-01.log")));
			clock.set(Instant.parse("2026-10-03T12:00:00Z"));
			log.log(AuditEvent.of("d3", null, null, null));
			// cutoff = 2026-10-01 -> kept
			assertTrue(Files.exists(dir.resolve("mcaseserver-audit-2026-10-01.log")));
			clock.set(Instant.parse("2026-10-04T12:00:00Z"));
			log.log(AuditEvent.of("d4", null, null, null));
			assertFalse(Files.exists(dir.resolve("mcaseserver-audit-2026-10-01.log")));
			assertTrue(Files.exists(dir.resolve("mcaseserver-audit-2026-10-03.log")));
			assertTrue(Files.exists(dir.resolve("mcaseserver-audit-2026-10-04.log")));
		}
	}

	@Test
	void invalidRetentionRejected(@TempDir Path dir) {
		assertThrows(IllegalArgumentException.class, () -> new AuditLog(dir, 0, new TestClock(T0)));
	}

	@Test
	void stripsControlCharactersAndPreventsLineForging(@TempDir Path dir) throws IOException {
		try (AuditLog log = new AuditLog(dir, 90, new TestClock(T0))) {
			String evil = "Steve" + "\r\n" + "{\"time\":\"forged\"}" + (char) 0 + (char) 0x1b + "[31m" + (char) 0x2028
				+ (char) 0x2029 + (char) 0x85 + "end" + (char) 0x202E + "gnp";
			log.log(new AuditEvent("t\nx", null, evil, "1.2.3.4\n", null, "ua\tagent\r\n", null,
				Map.of("k\ney", "v\nal"), null));
		}
		List<String> lines = lines(dir.resolve("mcaseserver-audit-2026-10-26.log"));
		assertEquals(1, lines.size());
		JsonObject o = parse(lines.get(0));
		assertEquals("tx", o.get("type").getAsString());
		assertEquals("Steve{\"time\":\"forged\"}[31mendgnp", o.get("accountName").getAsString());
		assertEquals("1.2.3.4", o.get("clientIp").getAsString());
		assertEquals("uaagent", o.get("userAgent").getAsString());
		assertEquals("val", o.getAsJsonObject("details").get("key").getAsString());
		assertTrue(o.get("time").getAsString().startsWith("2026-10-26T"));
		String raw = Files.readString(dir.resolve("mcaseserver-audit-2026-10-26.log"));
		for (char c : raw.substring(0, raw.length() - 1).toCharArray()) {
			assertFalse(Character.isISOControl(c) || c == 0x2028 || c == 0x2029, "control char in output");
		}
	}

	@Test
	void capsValueLengths(@TempDir Path dir) throws IOException {
		try (AuditLog log = new AuditLog(dir, 90, new TestClock(T0))) {
			log.log(new AuditEvent("t", null, "n".repeat(5000), null, null, "u".repeat(5000), null,
				Map.of("d", "v".repeat(5000)), null));
		}
		JsonObject o = parse(lines(dir.resolve("mcaseserver-audit-2026-10-26.log")).get(0));
		assertEquals(512, o.get("accountName").getAsString().length());
		assertEquals(200, o.get("userAgent").getAsString().length());
		assertEquals(512, o.getAsJsonObject("details").get("d").getAsString().length());
	}

	@Test
	void capDoesNotSplitSurrogatePairsAndReplacesLoneSurrogates() {
		String pair = new String(Character.toChars(0x1F600));
		String capped = AuditLog.sanitize("a" + pair.repeat(10), 4);
		assertEquals("a" + pair, capped);
		String replacement = String.valueOf((char) 0xFFFD);
		assertEquals(replacement, AuditLog.sanitize(String.valueOf((char) 0xD800), 10));
		assertEquals(replacement, AuditLog.sanitize(String.valueOf((char) 0xDC00), 10));
		assertEquals("", AuditLog.sanitize(null, 10));
	}

	@Test
	void escapesQuotesAndBackslashes(@TempDir Path dir) throws IOException {
		try (AuditLog log = new AuditLog(dir, 90, new TestClock(T0))) {
			log.log(new AuditEvent("t", null, "a\"b\\c", null, null, null, null, Map.of("q\"", "x\\\"y"), null));
		}
		JsonObject o = parse(lines(dir.resolve("mcaseserver-audit-2026-10-26.log")).get(0));
		assertEquals("a\"b\\c", o.get("accountName").getAsString());
		assertEquals("x\\\"y", o.getAsJsonObject("details").get("q\"").getAsString());
	}

	@Test
	void redactsSecretLookingDetailKeys(@TempDir Path dir) throws IOException {
		Map<String, String> details = new LinkedHashMap<>();
		details.put("password", "hunter2");
		details.put("NewPassword", "hunter3");
		details.put("csrfToken", "tok");
		details.put("X-Session-Id", "sid");
		details.put("Cookie", "c");
		details.put("totpCode", "123456");
		details.put("clientSecret", "s");
		details.put("reason", "wrong password");
		details.put("dimension", "minecraft:the_nether");
		try (AuditLog log = new AuditLog(dir, 90, new TestClock(T0))) {
			log.log(new AuditEvent("t", null, null, null, null, null, null, details, null));
		}
		String raw = Files.readString(dir.resolve("mcaseserver-audit-2026-10-26.log"));
		for (String secret : new String[] {"hunter2", "hunter3", "\"tok\"", "\"sid\"", "\"123456\""}) {
			assertFalse(raw.contains(secret), secret);
		}
		JsonObject d = parse(raw.trim()).getAsJsonObject("details");
		for (String key : new String[] {"password", "NewPassword", "csrfToken", "X-Session-Id", "Cookie", "totpCode",
			"clientSecret"}) {
			assertEquals(AuditLog.REDACTED, d.get(key).getAsString(), key);
		}
		// Values are not inspected, only keys.
		assertEquals("wrong password", d.get("reason").getAsString());
		assertEquals("minecraft:the_nether", d.get("dimension").getAsString());
	}

	@Test
	void redactionCannotBeBypassedByLongOrObfuscatedKeys(@TempDir Path dir) throws IOException {
		Map<String, String> details = new LinkedHashMap<>();
		details.put("x".repeat(70) + "Password", "long-key-secret");
		details.put("pass" + (char) 0 + "word", "control-char-secret");
		details.put("TO\nKEN", "newline-secret");
		try (AuditLog log = new AuditLog(dir, 90, new TestClock(T0))) {
			assertTrue(log.log(new AuditEvent("t", null, null, null, null, null, null, details, null)));
		}
		String raw = Files.readString(dir.resolve("mcaseserver-audit-2026-10-26.log"));
		assertFalse(raw.contains("long-key-secret"));
		assertFalse(raw.contains("control-char-secret"));
		assertFalse(raw.contains("newline-secret"));
		assertEquals(3, raw.split(java.util.regex.Pattern.quote(AuditLog.REDACTED), -1).length - 1);
	}

	@Test
	void timestampAndFileDateComeFromTheSameInstant(@TempDir Path dir) throws IOException {
		TestClock clock = new TestClock(Instant.parse("2026-10-26T23:59:59.999Z"));
		try (AuditLog log = new AuditLog(dir, 90, clock)) {
			log.log(AuditEvent.of("edge", null, null, null));
		}
		JsonObject o = parse(lines(dir.resolve("mcaseserver-audit-2026-10-26.log")).get(0));
		assertEquals("2026-10-26T23:59:59.999Z", o.get("time").getAsString());
	}

	@Test
	void ioFailureIsCountedAndNeverThrown(@TempDir Path dir) throws IOException {
		Path blocker = dir.resolve("blocked");
		Files.writeString(blocker, "i am a file, not a directory");
		AuditLog log = new AuditLog(blocker, 90, new TestClock(T0));
		assertFalse(log.log(AuditEvent.of("x", null, null, null)));
		assertFalse(log.log(AuditEvent.of("y", null, null, null)));
		assertTrue(log.failureCount() >= 2);
		log.close();
		assertFalse(log.log(AuditEvent.of("after-close", null, null, null)));
	}

	@Test
	void recoversAfterFailure(@TempDir Path dir) throws IOException {
		Path target = dir.resolve("audit");
		Files.writeString(target, "blocking file");
		try (AuditLog log = new AuditLog(target, 90, new TestClock(T0))) {
			assertFalse(log.log(AuditEvent.of("lost", null, null, null)));
			long failures = log.failureCount();
			Files.delete(target);
			assertTrue(log.log(AuditEvent.of("kept", null, null, null)));
			assertEquals(failures, log.failureCount());
		}
		assertEquals(1, lines(target.resolve("mcaseserver-audit-2026-10-26.log")).size());
	}

	@Test
	void nullEventDoesNotThrow(@TempDir Path dir) {
		try (AuditLog log = new AuditLog(dir, 90, new TestClock(T0))) {
			assertFalse(log.log(null));
			assertEquals(1, log.failureCount());
		}
	}

	@Test
	void eventRequiresType() {
		assertThrows(IllegalArgumentException.class, () -> AuditEvent.of("", null, null, null));
		assertThrows(IllegalArgumentException.class, () -> AuditEvent.of(null, null, null, null));
	}

	@Test
	void nullDetailValueIsWrittenAsEmptyString(@TempDir Path dir) throws IOException {
		Map<String, String> details = new LinkedHashMap<>();
		details.put("k", null);
		try (AuditLog log = new AuditLog(dir, 90, new TestClock(T0))) {
			assertTrue(log.log(new AuditEvent("t", null, null, null, null, null, null, details, null)));
		}
		JsonObject o = parse(lines(dir.resolve("mcaseserver-audit-2026-10-26.log")).get(0));
		assertEquals("", o.getAsJsonObject("details").get("k").getAsString());
		assertNull(o.get("account"));
	}

	@Test
	void concurrentWritesProduceValidLines(@TempDir Path dir) throws Exception {
		int threads = 8;
		int perThread = 250;
		TestClock clock = new TestClock(Instant.parse("2026-10-26T12:00:00Z"));
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch start = new CountDownLatch(1);
		List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
		try (AuditLog log = new AuditLog(dir, 90, clock)) {
			for (int t = 0; t < threads; t++) {
				int thread = t;
				futures.add(pool.submit(() -> {
					start.await();
					for (int i = 0; i < perThread; i++) {
						log.log(new AuditEvent("concurrent", null, "thread-" + thread, "10.0.0." + thread, null, null,
							null, Map.of("id", thread + ":" + i, "pad", "p".repeat(300)), "ok"));
					}
					return null;
				}));
			}
			start.countDown();
			for (java.util.concurrent.Future<?> f : futures) {
				f.get(60, TimeUnit.SECONDS);
			}
			assertEquals(0, log.failureCount());
		} finally {
			pool.shutdownNow();
		}
		List<String> lines = lines(dir.resolve("mcaseserver-audit-2026-10-26.log"));
		assertEquals(threads * perThread, lines.size());
		Set<String> ids = new HashSet<>();
		for (String line : lines) {
			JsonObject o = parse(line);
			assertEquals("concurrent", o.get("type").getAsString());
			assertTrue(ids.add(o.getAsJsonObject("details").get("id").getAsString()), "duplicate or corrupt line");
		}
		assertEquals(threads * perThread, ids.size());
	}
}
