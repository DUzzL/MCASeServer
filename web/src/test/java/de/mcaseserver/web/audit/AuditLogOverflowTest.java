package de.mcaseserver.web.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.web.testsupport.WorldFixtures.MutableClock;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The daily byte cap of the audit log (256 MiB). The cap is a constant, so the tests pre-size the day's file to just
 * below it: the log starts counting from the size of an existing file.
 */
class AuditLogOverflowTest {
	private static final long CAP = 256L << 20;
	private static final Instant T0 = Instant.parse("2026-10-26T10:00:00Z");
	private static final LocalDate DAY = LocalDate.of(2026, 10, 26);

	@TempDir
	Path dir;
	final MutableClock clock = new MutableClock(T0);

	private static AuditEvent event(String type) {
		return new AuditEvent(type, null, "Alice", "203.0.113.7", null, null, null, Map.of(), "ok");
	}

	private static int lineLength(AuditEvent event, Instant now) {
		return AuditLog.format(event, now).getBytes(StandardCharsets.UTF_8).length;
	}

	private static void setLength(Path file, long size) throws IOException {
		try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
			raf.setLength(size);
		}
	}

	private static String tail(Path file, int bytes) throws IOException {
		try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
			int n = (int) Math.min(bytes, raf.length());
			raf.seek(raf.length() - n);
			byte[] buffer = new byte[n];
			raf.readFully(buffer);
			return new String(buffer, StandardCharsets.UTF_8);
		}
	}

	private static int count(String text, String needle) {
		int count = 0;
		for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
			count++;
		}
		return count;
	}

	@Test
	void anEventThatStillFitsIsWrittenAndOneByteMoreIsNot() throws IOException {
		try (AuditLog log = new AuditLog(dir, 30, clock)) {
			int length = lineLength(event("login.success"), clock.instant());
			Path file = log.fileFor(DAY);
			setLength(file, CAP - length);
			assertTrue(log.log(event("login.success")), "exactly at the cap is still written");
			assertEquals(CAP, Files.size(file));
			assertFalse(log.log(event("login.success")), "above the cap nothing is written");
			assertEquals(1, log.failureCount());
		}
	}

	@Test
	void pastTheCapOneOverflowMarkerIsWrittenAndFurtherEventsAreDropped() throws IOException {
		try (AuditLog log = new AuditLog(dir, 30, clock)) {
			Path file = log.fileFor(DAY);
			setLength(file, CAP - 10);
			assertFalse(log.log(event("login.success")));
			long afterMarker = Files.size(file);
			assertTrue(afterMarker > CAP - 10, "the marker was appended");
			String tail = tail(file, 400);
			assertEquals(1, count(tail, "\"type\":\"audit.overflow\""), tail);
			assertTrue(tail.contains("\"limitBytes\":\"" + CAP + "\""), tail);
			assertTrue(tail.endsWith("}}\n"), "the marker is one complete line");

			for (int i = 0; i < 20; i++) {
				assertFalse(log.log(event("login.failure")));
			}
			assertEquals(afterMarker, Files.size(file), "no further bytes after the marker");
			assertEquals(21, log.failureCount(), "every dropped event is counted as a failure");
		}
	}

	@Test
	void theNextUtcDayStartsANewFileThatAcceptsEventsAgain() throws IOException {
		try (AuditLog log = new AuditLog(dir, 30, clock)) {
			setLength(log.fileFor(DAY), CAP);
			assertFalse(log.log(event("login.success")));
			clock.advance(Duration.ofDays(1));
			assertTrue(log.log(event("login.success")), "a new day has a new budget");
			Path tomorrow = log.fileFor(DAY.plusDays(1));
			String text = Files.readString(tomorrow, StandardCharsets.UTF_8);
			assertEquals(1, count(text, "\"type\":\"login.success\""));
			assertEquals(0, count(text, "audit.overflow"));
		}
	}

	@Test
	void aSecondOverflowOnALaterDayWritesItsOwnMarker() throws IOException {
		try (AuditLog log = new AuditLog(dir, 30, clock)) {
			Path today = log.fileFor(DAY);
			setLength(today, CAP);
			assertFalse(log.log(event("a")));
			assertEquals(1, count(tail(today, 400), "audit.overflow"));

			clock.advance(Duration.ofDays(1));
			Path tomorrow = log.fileFor(DAY.plusDays(1));
			setLength(tomorrow, CAP);
			assertFalse(log.log(event("b")));
			assertEquals(1, count(tail(tomorrow, 400), "audit.overflow"));
		}
	}

	@Test
	void aNormalLogNeverWritesAnOverflowMarker() throws IOException {
		try (AuditLog log = new AuditLog(dir, 30, clock)) {
			for (int i = 0; i < 50; i++) {
				assertTrue(log.log(event("login.success")));
			}
			String text = Files.readString(log.fileFor(DAY), StandardCharsets.UTF_8);
			assertEquals(0, count(text, "audit.overflow"));
			assertEquals(50, count(text, "\"type\":\"login.success\""));
			assertEquals(0, log.failureCount());
		}
	}
}
