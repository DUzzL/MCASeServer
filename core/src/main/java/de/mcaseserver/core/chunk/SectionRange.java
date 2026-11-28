package de.mcaseserver.core.chunk;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An inclusive range of section indices (16 blocks high), used for section ranges of imports and for
 * {@code DeleteSections}. Either end may be open ({@link Integer#MIN_VALUE} / {@link Integer#MAX_VALUE}).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.util.range.Range and RangeParser), MIT License. Differences: the
 * class is an immutable record, and malformed text is reported by {@link IllegalArgumentException} instead of
 * {@code null}.
 */
public record SectionRange(int from, int to) {
	/** All sections. */
	public static final SectionRange ALL = new SectionRange(Integer.MIN_VALUE, Integer.MAX_VALUE);

	/** Section indices cannot leave this window (they are stored in one signed byte). */
	public static final SectionRange STORABLE = new SectionRange(-127, 126);

	/** A hard limit for the number of ranges in one list (denial of service protection). */
	public static final int MAX_RANGES = 64;

	private static final Pattern RANGE = Pattern.compile("^(-?\\d*)(:?)(-?\\d*)$");

	public boolean contains(int value) {
		return from <= value && to >= value;
	}

	/** True if the range covers every section. */
	public boolean isAll() {
		return from == Integer.MIN_VALUE && to == Integer.MAX_VALUE;
	}

	/** Number of sections in the range; only meaningful for a closed range. */
	public int count() {
		return to - from + 1;
	}

	/** This range cut to the window; an empty or inverted range becomes the window itself, like the original. */
	public SectionRange limit(SectionRange window) {
		if (from > to) {
			return window;
		}
		return new SectionRange(Math.max(from, window.from), Math.min(to, window.to));
	}

	/** True if any of the ranges contains the value. */
	public static boolean anyContains(List<SectionRange> ranges, int value) {
		for (SectionRange range : ranges) {
			if (range.contains(value)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Parses a comma separated list. {@code 1} is a single section, {@code :1} everything up to 1, {@code 1:} from 1
	 * up, {@code 1:4} from 1 to 4, {@code :} or {@code true} everything.
	 *
	 * @throws IllegalArgumentException for malformed text
	 */
	public static List<SectionRange> parseList(String text) {
		if ("true".equals(text.trim())) {
			return List.of(ALL);
		}
		List<SectionRange> result = new ArrayList<>();
		int start = 0;
		while (true) {
			int comma = text.indexOf(',', start);
			String part = comma < 0 ? text.substring(start) : text.substring(start, comma);
			result.add(parse(part));
			if (result.size() > MAX_RANGES) {
				throw new IllegalArgumentException("more than " + MAX_RANGES + " ranges");
			}
			if (comma < 0) {
				return List.copyOf(result);
			}
			start = comma + 1;
		}
	}

	/** Parses one range, see {@link #parseList}. */
	public static SectionRange parse(String text) {
		String trimmed = text.trim();
		Matcher m = RANGE.matcher(trimmed);
		if (trimmed.isEmpty() || !m.matches()) {
			throw new IllegalArgumentException("invalid range \"" + trimmed + "\"");
		}
		boolean single = m.group(2).isEmpty();
		try {
			int from = m.group(1).isEmpty() ? Integer.MIN_VALUE : Integer.parseInt(m.group(1));
			int to = m.group(3).isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(m.group(3));
			if (single) {
				if (m.group(1).isEmpty()) {
					throw new IllegalArgumentException("invalid range \"" + trimmed + "\"");
				}
				return new SectionRange(from, from);
			}
			return new SectionRange(from, to);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("invalid range \"" + trimmed + "\"", e);
		}
	}

	/** Canonical text of a list; round-trips through {@link #parseList}. */
	public static String toText(List<SectionRange> ranges) {
		if (ranges.size() == 1 && ranges.getFirst().isAll()) {
			return "true";
		}
		StringBuilder sb = new StringBuilder();
		for (SectionRange range : ranges) {
			if (!sb.isEmpty()) {
				sb.append(", ");
			}
			sb.append(range);
		}
		return sb.toString();
	}

	@Override
	public String toString() {
		if (from == to) {
			return Integer.toString(from);
		}
		return (from == Integer.MIN_VALUE ? "" : Integer.toString(from)) + ":"
				+ (to == Integer.MAX_VALUE ? "" : Integer.toString(to));
	}
}
