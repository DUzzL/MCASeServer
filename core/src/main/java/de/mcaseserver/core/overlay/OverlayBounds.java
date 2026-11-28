package de.mcaseserver.core.overlay;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the text of the lower and upper bound of an overlay. Every type accepts an integer; {@code InhabitedTime} and
 * {@code LastUpdate} also accept a duration such as {@code 1 day 2 hours} (converted to ticks), and {@code Timestamp}
 * accepts a date {@code yyyy-MM-dd[ HH[:mm][:ss]]}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.overlay.overlays.*, net.querz.mcaselector.text.TextHelper),
 * MIT License. Differences: a text that cannot be parsed is reported with a reason instead of becoming "no value";
 * duration units are matched as whole words and must be known; dates are checked strictly.
 */
public final class OverlayBounds {
	/** Longest accepted bound text. */
	public static final int MAX_TEXT_LENGTH = 256;

	private static final int MAX_DURATION_SECONDS = Integer.MAX_VALUE / 20;
	private static final Pattern DURATION_ELEMENT = Pattern.compile("\\G\\s*(\\d+)\\W*([A-Za-z]+)");

	private OverlayBounds() {
	}

	/**
	 * Parses one bound.
	 *
	 * @param zone zone in which a {@code Timestamp} date is read
	 * @throws OverlayFormatException if the text is empty, not valid for the type, or out of range
	 */
	public static int parse(OverlayType type, String raw, ZoneId zone) {
		if (raw == null || raw.isBlank()) {
			throw new OverlayFormatException("empty value");
		}
		if (raw.length() > MAX_TEXT_LENGTH) {
			throw new OverlayFormatException("value is longer than " + MAX_TEXT_LENGTH + " characters");
		}
		String text = raw.trim();
		try {
			return checkRange(type, Integer.parseInt(text));
		} catch (NumberFormatException e) {
			// not a plain integer: try the forms of the type
		}
		return switch (type) {
			case INHABITED_TIME, LAST_UPDATE -> {
				long seconds = parseDurationSeconds(text);
				if (seconds < 0 || seconds > MAX_DURATION_SECONDS) {
					throw new OverlayFormatException("duration out of range");
				}
				yield (int) (seconds * 20);
			}
			case TIMESTAMP -> parseTimestamp(text, zone);
			default -> throw new OverlayFormatException("not a number: \"" + text + "\"");
		};
	}

	private static int checkRange(OverlayType type, int value) {
		if (type.nonNegativeBounds() && value < 0) {
			throw new OverlayFormatException("value must not be negative");
		}
		return value;
	}

	private static long unitSeconds(String unit) {
		return switch (unit.toLowerCase(Locale.ROOT)) {
			case "y", "year", "years" -> 31_536_000L;
			case "month", "months" -> 2_592_000L;
			case "d", "day", "days" -> 86_400L;
			case "h", "hour", "hours" -> 3_600L;
			case "min", "mins", "minute", "minutes" -> 60L;
			case "s", "sec", "secs", "second", "seconds" -> 1L;
			default -> -1L;
		};
	}

	private static long parseDurationSeconds(String text) {
		Matcher m = DURATION_ELEMENT.matcher(text);
		long total = 0;
		int end = 0;
		boolean any = false;
		while (m.find()) {
			long unit = unitSeconds(m.group(2));
			if (unit < 0) {
				throw new OverlayFormatException("unknown duration unit \"" + m.group(2) + "\"");
			}
			try {
				total = Math.addExact(total, Math.multiplyExact(Long.parseLong(m.group(1)), unit));
			} catch (ArithmeticException | NumberFormatException e) {
				throw new OverlayFormatException("duration too large");
			}
			end = m.end();
			any = true;
		}
		if (!any) {
			throw new OverlayFormatException("not a number or duration: \"" + text + "\"");
		}
		if (!text.substring(end).isBlank()) {
			throw new OverlayFormatException("invalid element in duration: " + text.substring(end).trim());
		}
		return total;
	}

	private static DateTimeFormatter timestampFormat() {
		return new DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd[ [HH][:mm][:ss]]")
				.parseDefaulting(ChronoField.HOUR_OF_DAY, 0)
				.parseDefaulting(ChronoField.MINUTE_OF_HOUR, 0)
				.parseDefaulting(ChronoField.SECOND_OF_MINUTE, 0)
				.toFormatter(Locale.ROOT)
				.withResolverStyle(ResolverStyle.STRICT);
	}

	private static int parseTimestamp(String text, ZoneId zone) {
		try {
			LocalDateTime date = LocalDateTime.parse(text, timestampFormat());
			long seconds = ZonedDateTime.of(date, zone).toInstant().getEpochSecond();
			if (seconds < Integer.MIN_VALUE || seconds > Integer.MAX_VALUE) {
				throw new OverlayFormatException("timestamp out of range");
			}
			return (int) seconds;
		} catch (DateTimeParseException e) {
			throw new OverlayFormatException("not a number or date (yyyy-MM-dd[ HH[:mm][:ss]]): \"" + text + "\"");
		}
	}
}
