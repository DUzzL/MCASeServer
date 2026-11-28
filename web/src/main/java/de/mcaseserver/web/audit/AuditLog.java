package de.mcaseserver.web.audit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Append-only audit log in JSON Lines format, one file per UTC day ({@code mcaseserver-audit-YYYY-MM-DD.log}).
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Every event is one line; control characters and line/paragraph separators are stripped from all values,
 *       so inputs cannot forge additional lines (log injection).</li>
 *   <li>Values of detail keys containing {@code password}, {@code token}, {@code session}, {@code cookie},
 *       {@code totp} or {@code secret} (case-insensitive) are replaced by {@value #REDACTED}.</li>
 *   <li>Each line is written with a single append and flushed to the file system before {@link #log} returns.</li>
 *   <li>{@link #log} never throws; I/O failures are counted in {@link #failureCount()} and the caller decides
 *       how to report them.</li>
 *   <li>Files that match the exact name pattern and are older than the retention period are deleted at startup and
 *       whenever the day rolls over. No other file in the directory is ever touched.</li>
 * </ul>
 */
public final class AuditLog implements AutoCloseable {
	/** Placeholder written instead of secret-looking values. */
	public static final String REDACTED = "[redacted]";
	/** Maximum length of any string value. */
	public static final int MAX_VALUE_CHARS = 512;
	/** Maximum length of the user agent. */
	public static final int MAX_USER_AGENT_CHARS = 200;
	/** Maximum length of a detail key. */
	public static final int MAX_KEY_CHARS = 64;

	private static final String PREFIX = "mcaseserver-audit-";
	private static final String SUFFIX = ".log";
	private static final Pattern FILE_PATTERN = Pattern.compile(
		"mcaseserver-audit-([0-9]{4}-[0-9]{2}-[0-9]{2})[.]log");
	private static final String[] SECRET_KEY_PARTS = {"password", "token", "session", "cookie", "totp", "secret"};
	private static final DateTimeFormatter TIME_FORMAT =
		DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
	private static final char REPLACEMENT = (char) 0xFFFD;
	private static final char[] HEX = "0123456789abcdef".toCharArray();

	private final Path dir;
	private final int retentionDays;
	private final Clock clock;
	private final ReentrantLock lock = new ReentrantLock();
	private final AtomicLong failures = new AtomicLong();

	private FileChannel channel;
	private LocalDate channelDate;
	/** Bytes written for the current day; writing stops (with one marker line) at {@link #MAX_BYTES_PER_DAY}. */
	private long bytesToday;
	private boolean overflowMarked;
	private static final long MAX_BYTES_PER_DAY = 256L << 20;
	private boolean closed;

	/**
	 * Creates the log and applies the retention policy.
	 *
	 * @param dir           directory for the log files; created if missing
	 * @param retentionDays files with a date older than {@code today - retentionDays} are deleted (at least 1)
	 * @param clock         time source; the UTC calendar date of {@code clock.instant()} selects the file
	 * @throws IllegalArgumentException if {@code retentionDays} is below 1
	 */
	public AuditLog(Path dir, int retentionDays, Clock clock) {
		if (retentionDays < 1) {
			throw new IllegalArgumentException("retentionDays must be at least 1");
		}
		this.dir = dir;
		this.retentionDays = retentionDays;
		this.clock = clock;
		lock.lock();
		try {
			applyRetention(today(clock.instant()));
		} finally {
			lock.unlock();
		}
	}

	/** Returns the path of the log file for the given UTC date. */
	public Path fileFor(LocalDate date) {
		return dir.resolve(PREFIX + date + SUFFIX);
	}

	/** Number of events (and retention passes) that failed due to I/O errors since creation. */
	public long failureCount() {
		return failures.get();
	}

	/**
	 * Appends the event. Never throws.
	 *
	 * @return {@code true} if the line was written and flushed, {@code false} if it was lost
	 */
	public boolean log(AuditEvent event) {
		byte[] line;
		LocalDate today;
		try {
			// One instant for both the time stamp and the file date, so a line never lands in the wrong day file.
			Instant now = clock.instant();
			line = format(event, now).getBytes(StandardCharsets.UTF_8);
			today = today(now);
		} catch (RuntimeException e) {
			failures.incrementAndGet();
			return false;
		}
		lock.lock();
		try {
			if (closed) {
				failures.incrementAndGet();
				return false;
			}
			if (channel == null || !today.equals(channelDate)) {
				closeChannel();
				if (channelDate == null || today.isAfter(channelDate)) {
					applyRetention(today);
				}
				channel = openChannel(today);
				channelDate = today;
				bytesToday = channel.size();
				overflowMarked = false;
			}
			if (bytesToday + line.length > MAX_BYTES_PER_DAY) {
				// A flood must not fill the disk the world lives on; one marker says that entries were dropped.
				if (!overflowMarked) {
					overflowMarked = true;
					byte[] marker = ("{\"type\":\"audit.overflow\",\"time\":\"" + Instant.now()
							+ "\",\"details\":{\"limitBytes\":\"" + MAX_BYTES_PER_DAY + "\"}}\n")
							.getBytes(StandardCharsets.UTF_8);
					ByteBuffer mb = ByteBuffer.wrap(marker);
					while (mb.hasRemaining()) {
						channel.write(mb);
					}
					channel.force(false);
				}
				failures.incrementAndGet();
				return false;
			}
			bytesToday += line.length;
			ByteBuffer buffer = ByteBuffer.wrap(line);
			while (buffer.hasRemaining()) {
				channel.write(buffer);
			}
			channel.force(false);
			return true;
		} catch (IOException | RuntimeException e) {
			failures.incrementAndGet();
			closeChannel();
			return false;
		} finally {
			lock.unlock();
		}
	}

	/** Closes the current file. Further events are counted as failures. */
	@Override
	public void close() {
		lock.lock();
		try {
			closed = true;
			closeChannel();
		} finally {
			lock.unlock();
		}
	}

	// ---- formatting ----

	/** Renders one event as a single JSON line including the trailing newline. */
	static String format(AuditEvent event, Instant now) {
		StringBuilder sb = new StringBuilder(256);
		sb.append("{\"time\":\"").append(TIME_FORMAT.format(now.truncatedTo(ChronoUnit.MILLIS))).append('"');
		field(sb, "type", event.type(), MAX_VALUE_CHARS);
		field(sb, "account", event.account() == null ? null : event.account().toString(), MAX_VALUE_CHARS);
		field(sb, "accountName", event.accountName(), MAX_VALUE_CHARS);
		field(sb, "clientIp", event.clientIp(), MAX_VALUE_CHARS);
		field(sb, "proxyChain", event.proxyChain(), MAX_VALUE_CHARS);
		field(sb, "userAgent", event.userAgent(), MAX_USER_AGENT_CHARS);
		field(sb, "sessionTag", event.sessionTag(), MAX_VALUE_CHARS);
		field(sb, "result", event.result(), MAX_VALUE_CHARS);
		if (!event.details().isEmpty()) {
			// Sorted by sanitized key for stable output; later duplicates after sanitizing overwrite earlier ones.
			Map<String, String> sorted = new TreeMap<>();
			for (Map.Entry<String, String> entry : event.details().entrySet()) {
				// Redaction looks at the whole key (control characters stripped) before it is shortened for output.
				String fullKey = sanitize(entry.getKey(), Integer.MAX_VALUE);
				boolean secret = isSecretKey(fullKey);
				String key = sanitize(fullKey, MAX_KEY_CHARS);
				if (key.isEmpty()) {
					key = "_";
				}
				String value = secret ? REDACTED : sanitize(entry.getValue(), MAX_VALUE_CHARS);
				sorted.put(key, value);
			}
			sb.append(",\"details\":{");
			boolean first = true;
			for (Map.Entry<String, String> entry : sorted.entrySet()) {
				if (!first) {
					sb.append(',');
				}
				first = false;
				quote(sb, entry.getKey());
				sb.append(':');
				quote(sb, entry.getValue());
			}
			sb.append('}');
		}
		sb.append("}\n");
		return sb.toString();
	}

	private static void field(StringBuilder sb, String name, String value, int maxChars) {
		if (value == null) {
			return;
		}
		sb.append(",\"").append(name).append("\":");
		quote(sb, sanitize(value, maxChars));
	}

	static boolean isSecretKey(String key) {
		String lower = key.toLowerCase(Locale.ROOT);
		for (String part : SECRET_KEY_PARTS) {
			if (lower.contains(part)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Removes control characters, line and paragraph separators and bidirectional override characters, replaces
	 * unpaired surrogates and caps the length (never splitting a surrogate pair).
	 */
	static String sanitize(String value, int maxChars) {
		if (value == null) {
			return "";
		}
		StringBuilder out = new StringBuilder(Math.min(value.length(), maxChars));
		int length = value.length();
		for (int i = 0; i < length && out.length() < maxChars; i++) {
			char c = value.charAt(i);
			if (Character.isHighSurrogate(c)) {
				if (i + 1 < length && Character.isLowSurrogate(value.charAt(i + 1))) {
					if (out.length() + 2 > maxChars) {
						break;
					}
					out.append(c).append(value.charAt(i + 1));
					i++;
				} else {
					out.append(REPLACEMENT);
				}
			} else if (Character.isLowSurrogate(c)) {
				out.append(REPLACEMENT);
			} else if (!isStripped(c)) {
				out.append(c);
			}
		}
		return out.toString();
	}

	private static boolean isStripped(char c) {
		int type = Character.getType(c);
		if (type == Character.CONTROL || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
			return true;
		}
		// Bidirectional marks and overrides could visually reorder log lines.
		return c == 0x061C || c == 0x200E || c == 0x200F || (c >= 0x202A && c <= 0x202E)
			|| (c >= 0x2066 && c <= 0x2069);
	}

	private static void quote(StringBuilder sb, String value) {
		sb.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '"') {
				sb.append("\\\"");
			} else if (c == '\\') {
				sb.append("\\\\");
			} else if (c < 0x20 || c == 0x7F) {
				// Cannot occur after sanitizing; kept as a second line of defence.
				sb.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xF]);
			} else {
				sb.append(c);
			}
		}
		sb.append('"');
	}

	// ---- files ----

	private static LocalDate today(Instant now) {
		return now.atOffset(ZoneOffset.UTC).toLocalDate();
	}

	private FileChannel openChannel(LocalDate date) throws IOException {
		Files.createDirectories(dir);
		Path file = fileFor(date);
		EnumSet<StandardOpenOption> options =
			EnumSet.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
		if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			FileAttribute<?> perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
			return FileChannel.open(file, options, perms);
		}
		return FileChannel.open(file, options);
	}

	private void closeChannel() {
		if (channel != null) {
			try {
				channel.close();
			} catch (IOException e) {
				failures.incrementAndGet();
			}
			channel = null;
		}
	}

	/** Deletes matching files whose date is before {@code today - retentionDays}. Caller holds the lock. */
	private void applyRetention(LocalDate today) {
		if (!Files.isDirectory(dir)) {
			return;
		}
		LocalDate cutoff = today.minusDays(retentionDays);
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path path : stream) {
				LocalDate date = dateOf(path);
				if (date == null || !date.isBefore(cutoff) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
					continue;
				}
				try {
					Files.deleteIfExists(path);
				} catch (IOException e) {
					failures.incrementAndGet();
				}
			}
		} catch (IOException | RuntimeException e) {
			failures.incrementAndGet();
		}
	}

	/** Returns the date encoded in an audit file name, or {@code null} if the name does not match exactly. */
	static LocalDate dateOf(Path path) {
		Path fileName = path.getFileName();
		if (fileName == null) {
			return null;
		}
		Matcher m = FILE_PATTERN.matcher(fileName.toString());
		if (!m.matches()) {
			return null;
		}
		try {
			return LocalDate.parse(m.group(1));
		} catch (DateTimeParseException e) {
			return null;
		}
	}
}
