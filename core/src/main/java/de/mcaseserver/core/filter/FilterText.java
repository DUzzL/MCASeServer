package de.mcaseserver.core.filter;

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
 * Text helpers of the filter syntax: quoting, durations and timestamps.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.text.TextHelper and Filter.escape), MIT License.
 */
final class FilterText {
	private static final Pattern DURATION_ELEMENT = Pattern.compile("\\G\\s*(\\d+)\\W*([A-Za-z]+)");

	private FilterText() {
	}

	/** True for the characters a value may consist of without quotes. */
	static boolean isUnquotedChar(char c) {
		return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == ',' || c == '-'
				|| c == '+' || c == ':';
	}

	/** Wraps a value in double quotes and escapes backslashes and double quotes. */
	static String quote(String value) {
		StringBuilder sb = new StringBuilder(value.length() + 2).append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c == '"' || c == '\\') {
				sb.append('\\');
			}
			sb.append(c);
		}
		return sb.append('"').toString();
	}

	/** The value as written in canonical filter text: bare if possible, quoted otherwise. */
	static String value(String value) {
		if (value.isEmpty()) {
			return quote(value);
		}
		for (int i = 0; i < value.length(); i++) {
			if (!isUnquotedChar(value.charAt(i))) {
				return quote(value);
			}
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

	/**
	 * Parses a duration such as {@code 5 minutes} or {@code 1 day 2 hours} into seconds. Units: y/year(s), month(s),
	 * d/day(s), h/hour(s), min/mins/minute(s), s/sec/secs/second(s); elements are added up.
	 *
	 * @throws IllegalArgumentException if the text is not a duration or the sum does not fit into a long
	 */
	static long parseDuration(String text) {
		Matcher m = DURATION_ELEMENT.matcher(text);
		long total = 0;
		int end = 0;
		boolean any = false;
		while (m.find()) {
			long unit = unitSeconds(m.group(2));
			if (unit < 0) {
				throw new IllegalArgumentException("unknown duration unit \"" + m.group(2) + "\"");
			}
			try {
				total = Math.addExact(total, Math.multiplyExact(Long.parseLong(m.group(1)), unit));
			} catch (ArithmeticException | NumberFormatException e) {
				throw new IllegalArgumentException("duration too large");
			}
			end = m.end();
			any = true;
		}
		if (!any) {
			throw new IllegalArgumentException("could not parse anything from duration string");
		}
		if (!text.substring(end).isBlank()) {
			throw new IllegalArgumentException("invalid element in duration string: " + text.substring(end).trim());
		}
		return total;
	}

	/** Converts seconds to ticks (20 per second); throws if the result does not fit into a long. */
	static long secondsToTicks(long seconds) {
		try {
			return Math.multiplyExact(seconds, 20L);
		} catch (ArithmeticException e) {
			throw new IllegalArgumentException("duration too large");
		}
	}

	private static DateTimeFormatter timestampFormat() {
		return new DateTimeFormatterBuilder().appendPattern("uuuu-MM-dd[ [HH][:mm][:ss]]")
				.parseDefaulting(ChronoField.HOUR_OF_DAY, 0)
				.parseDefaulting(ChronoField.MINUTE_OF_HOUR, 0)
				.parseDefaulting(ChronoField.SECOND_OF_MINUTE, 0)
				.toFormatter(Locale.ROOT)
				.withResolverStyle(ResolverStyle.STRICT);
	}

	/**
	 * Parses {@code yyyy-MM-dd[ HH[:mm][:ss]]} in the given zone and returns epoch seconds as stored in region
	 * headers.
	 *
	 * @throws IllegalArgumentException if the text is not a valid date or the instant does not fit into an int
	 */
	static int parseTimestamp(String text, ZoneId zone) {
		try {
			LocalDateTime date = LocalDateTime.parse(text.trim(), timestampFormat());
			long seconds = ZonedDateTime.of(date, zone).toInstant().getEpochSecond();
			if (seconds < Integer.MIN_VALUE || seconds > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("timestamp out of range");
			}
			return (int) seconds;
		} catch (DateTimeParseException e) {
			throw new IllegalArgumentException("could not parse date time");
		}
	}
}
