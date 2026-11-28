package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.ChunkData.StoredCompression;
import de.mcaseserver.core.region.CompressionType;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Checks how the chunk is stored: the filter matches (with {@code =}) if the chunk has at least one part and every
 * part that exists (region, entities, poi) uses the given compression. The compression is read from the chunk header
 * in the region file; no NBT is decoded.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.filters.CompressionFilter), MIT License. Values keep the
 * spelling of the original: {@code GZIP}, {@code ZLIB}, {@code UNCOMPRESSED}, {@code LZ4} and the same with
 * {@code _EXT} for data stored in an external {@code .mcc} file; the original numeric codes 1 to 4 and -127 to -124
 * are accepted as well. The original value {@code NONE} (no data) is not available.
 *
 * @param comparator {@code =} or {@code !=}
 * @param kind       the compression to look for
 */
public record CompressionFilter(Comparator comparator, Kind kind) implements Filter {

	/** Compression of a stored chunk part, including whether it is stored externally. */
	public enum Kind {
		GZIP(CompressionType.GZIP, false, 1),
		ZLIB(CompressionType.ZLIB, false, 2),
		UNCOMPRESSED(CompressionType.NONE, false, 3),
		LZ4(CompressionType.LZ4, false, 4),
		GZIP_EXT(CompressionType.GZIP, true, -127),
		ZLIB_EXT(CompressionType.ZLIB, true, -126),
		UNCOMPRESSED_EXT(CompressionType.NONE, true, -125),
		LZ4_EXT(CompressionType.LZ4, true, -124);

		private final CompressionType type;
		private final boolean external;
		private final int code;

		Kind(CompressionType type, boolean external, int code) {
			this.type = type;
			this.external = external;
			this.code = code;
		}

		/** The kind of a stored part, or {@code null} for custom compression. */
		public static Kind of(StoredCompression stored) {
			for (Kind k : values()) {
				if (k.type == stored.type() && k.external == stored.external()) {
					return k;
				}
			}
			return null;
		}

		/** Parses a name (case insensitive) or numeric code; returns {@code null} if there is no such kind. */
		public static Kind parse(String text) {
			String upper = text.toUpperCase(Locale.ROOT);
			for (Kind k : values()) {
				if (k.name().equals(upper) || Integer.toString(k.code).equals(text)) {
					return k;
				}
			}
			return null;
		}
	}

	public CompressionFilter {
		Objects.requireNonNull(comparator, "comparator");
		Objects.requireNonNull(kind, "kind");
		if (!FilterType.COMPRESSION.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type Compression");
		}
	}

	@Override
	public FilterType type() {
		return FilterType.COMPRESSION;
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		List<StoredCompression> stored = evaluation.data().storedCompressions();
		boolean equal = !stored.isEmpty();
		for (StoredCompression s : stored) {
			if (Kind.of(s) != kind) {
				equal = false;
				break;
			}
		}
		return comparator == Comparator.EQUAL ? equal : !equal;
	}

	@Override
	public String toString() {
		return "Compression " + comparator.query() + " " + FilterText.value(kind.name());
	}
}
