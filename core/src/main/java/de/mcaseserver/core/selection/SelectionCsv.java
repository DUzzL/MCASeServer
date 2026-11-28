package de.mcaseserver.core.selection;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.MalformedInputException;
import java.nio.charset.UnmappableCharacterException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.PrimitiveIterator;

/**
 * Reads and writes selections in the CSV format of MCA Selector: UTF-8, {@code ;} as separator, optional first line
 * {@code inverted}, {@code rx;rz} for a whole region, {@code rx;rz;cx;cz} for one chunk with absolute chunk coordinates.
 * Lines end with {@code \n} when written; {@code \n}, {@code \r} and {@code \r\n} are accepted when reading.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.selection.Selection#readFromFile/saveToFile), MIT License.
 *
 * <p>Deviations from the original: the reader works on streams instead of files, has limits on line count and line
 * length, skips empty lines and trims whitespace around a line (the original fails on empty lines), accepts only ASCII
 * decimal integers without {@code +} that fit into an int, rejects empty trailing fields such as {@code 1;2;} (the
 * original's {@code split} drops them), rejects coordinates outside the world limits, rejects malformed UTF-8, and
 * does not accept a byte order mark (neither does the original). Chunk limits are derived from region limits, so
 * everything the writer writes can be read back. The writer sorts regions by (x, z) and chunks by index
 * so the output is deterministic; the original wrote in hash map order. Both read and write the stored sets, so the
 * {@code inverted} flag round-trips exactly.
 */
public final class SelectionCsv {
	private static final String INVERTED = "inverted";
	private static final int MAX_INT_CHARS = 11;

	/**
	 * Reader limits.
	 *
	 * @param maxLines maximum number of physical lines, including empty ones
	 * @param maxLineLength maximum number of chars of a physical line, excluding the line terminator but including
	 *     surrounding whitespace
	 * @param maxRegions maximum number of distinct regions in the result; bounds heap use, because each partially
	 *     selected region costs roughly 200 bytes while its CSV line is only about 25 bytes
	 */
	public record Limits(int maxLines, int maxLineLength, int maxRegions) {
		public static final Limits DEFAULT = new Limits(1_000_000, 128, 100_000);

		public Limits {
			if (maxLines < 1 || maxLineLength < 1 || maxRegions < 1) {
				throw new IllegalArgumentException("limits must be positive");
			}
		}

		/** Limits with the default region cap. */
		public Limits(int maxLines, int maxLineLength) {
			this(maxLines, maxLineLength, 100_000);
		}
	}

	private SelectionCsv() {
	}

	// ---------------------------------------------------------------- read

	/** Reads a selection with the default limits. Does not close the stream. */
	public static Selection read(InputStream in) throws IOException, SelectionFormatException {
		return read(in, Limits.DEFAULT);
	}

	/** Reads a selection from UTF-8 bytes. Does not close the stream. */
	public static Selection read(InputStream in, Limits limits) throws IOException, SelectionFormatException {
		Objects.requireNonNull(in, "in");
		return read(new StrictUtf8Reader(in), limits);
	}

	/** Reads a selection with the default limits. Does not close the reader. */
	public static Selection read(Reader in) throws IOException, SelectionFormatException {
		return read(in, Limits.DEFAULT);
	}

	/** Parses a selection from a string with the default limits. */
	public static Selection parse(String text) throws SelectionFormatException {
		try {
			return read(new StringReader(text), Limits.DEFAULT);
		} catch (IOException ex) {
			throw new IllegalStateException("StringReader failed", ex);
		}
	}

	/** Reads a selection. Does not close the reader. */
	public static Selection read(Reader in, Limits limits) throws IOException, SelectionFormatException {
		Objects.requireNonNull(in, "in");
		Objects.requireNonNull(limits, "limits");
		LineReader reader = new LineReader(in, limits.maxLineLength());
		Selection selection = new Selection();
		boolean inverted = false;
		int number = 0;
		while (true) {
			number++;
			String raw;
			try {
				raw = reader.next(number);
			} catch (CharacterCodingException ex) {
				throw new SelectionFormatException(number, "input is not valid UTF-8");
			}
			if (raw == null) {
				break;
			}
			if (number > limits.maxLines()) {
				throw new SelectionFormatException(number, "too many lines (limit " + limits.maxLines() + ")");
			}
			String line = raw.strip();
			if (line.isEmpty()) {
				continue;
			}
			if (number == 1 && INVERTED.equals(line)) {
				inverted = true;
				continue;
			}
			parseLine(selection, line, number);
			if (selection.storedRegionCount() > limits.maxRegions()) {
				throw new SelectionFormatException(number, "too many regions (limit " + limits.maxRegions() + ")");
			}
		}
		// The lines describe the stored sets, so the flag is applied last, exactly like the original.
		selection.setInverted(inverted);
		return selection;
	}

	private static void parseLine(Selection selection, String line, int number) throws SelectionFormatException {
		String[] fields = line.split(";", -1);
		if (fields.length != 2 && fields.length != 4) {
			throw new SelectionFormatException(number, "invalid region or chunk coordinate format, expected rx;rz or rx;rz;cx;cz");
		}
		RegionCoord region = new RegionCoord(parseInt(fields[0], number), parseInt(fields[1], number));
		if (!region.isInWorld()) {
			throw new SelectionFormatException(number, "region " + region.x() + ";" + region.z() + " is outside the world limits (+-"
					+ RegionCoord.MAX_ABS + ")");
		}
		if (fields.length == 2) {
			selection.addRegion(region);
			return;
		}
		ChunkCoord chunk = new ChunkCoord(parseInt(fields[2], number), parseInt(fields[3], number));
		if (!chunk.region().equals(region)) {
			throw new SelectionFormatException(number, "chunk " + chunk.x() + ";" + chunk.z() + " is not in region "
					+ region.x() + ";" + region.z());
		}
		if (!chunk.isInWorld()) {
			throw new SelectionFormatException(number, "chunk " + chunk.x() + ";" + chunk.z() + " is outside the world limits ("
					+ ChunkCoord.MIN + ".." + ChunkCoord.MAX + ")");
		}
		selection.addChunk(chunk);
	}

	/** Strict decimal parser: optional {@code -}, then ASCII digits only, must fit into an int. */
	private static int parseInt(String text, int number) throws SelectionFormatException {
		int length = text.length();
		int start = length > 0 && text.charAt(0) == '-' ? 1 : 0;
		if (length == start || length > MAX_INT_CHARS) {
			throw new SelectionFormatException(number, "not a valid integer: '" + abbreviate(text) + "'");
		}
		for (int i = start; i < length; i++) {
			char c = text.charAt(i);
			if (c < '0' || c > '9') {
				throw new SelectionFormatException(number, "not a valid integer: '" + abbreviate(text) + "'");
			}
		}
		long value = Long.parseLong(text);
		if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
			throw new SelectionFormatException(number, "integer out of range: " + text);
		}
		return (int) value;
	}

	private static String abbreviate(String text) {
		return text.length() <= 16 ? text : text.substring(0, 16) + "...";
	}

	/**
	 * UTF-8 decoder that reports malformed input, but hands out all chars decoded before the error first, so that the
	 * reader can attribute the error to the correct line ({@code InputStreamReader} would throw away the whole chunk).
	 */
	private static final class StrictUtf8Reader extends Reader {
		private final InputStream in;
		private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT);
		private final ByteBuffer bytes = ByteBuffer.allocate(8192);
		private boolean endOfInput;
		private CharacterCodingException pending;

		StrictUtf8Reader(InputStream in) {
			this.in = in;
			bytes.flip();
		}

		@Override
		public int read(char[] cbuf, int off, int len) throws IOException {
			Objects.checkFromIndexSize(off, len, cbuf.length);
			if (len < 2) {
				throw new IllegalArgumentException("buffer too small");
			}
			if (pending != null) {
				throw pending;
			}
			CharBuffer out = CharBuffer.wrap(cbuf, off, len);
			while (true) {
				CoderResult result = decoder.decode(bytes, out, endOfInput);
				int produced = out.position() - off;
				if (result.isOverflow()) {
					return produced;
				}
				if (result.isError()) {
					CharacterCodingException error = result.isMalformed()
							? new MalformedInputException(result.length())
							: new UnmappableCharacterException(result.length());
					if (produced == 0) {
						throw error;
					}
					pending = error;
					return produced;
				}
				if (produced > 0) {
					return produced;
				}
				if (endOfInput) {
					return -1;
				}
				bytes.compact();
				int read = in.read(bytes.array(), bytes.arrayOffset() + bytes.position(), bytes.remaining());
				if (read < 0) {
					endOfInput = true;
				} else {
					bytes.position(bytes.position() + read);
				}
				bytes.flip();
			}
		}

		@Override
		public void close() {
			// the caller owns the stream
		}
	}

	/** Reads chars up to a cap per line; never buffers more than the cap. */
	private static final class LineReader {
		private final Reader in;
		private final int maxLength;
		private final char[] buffer = new char[4096];
		private int position;
		private int limit;
		private boolean skipLineFeed;
		private boolean eof;

		LineReader(Reader in, int maxLength) {
			this.in = in;
			this.maxLength = maxLength;
		}

		/** Returns the next line without terminator, or null at the end of input. */
		String next(int lineNumber) throws IOException, SelectionFormatException {
			StringBuilder line = null;
			while (true) {
				if (position == limit) {
					if (eof) {
						return line == null ? null : line.toString();
					}
					int read = in.read(buffer, 0, buffer.length);
					if (read < 0) {
						eof = true;
						continue;
					}
					position = 0;
					limit = read;
					continue;
				}
				char c = buffer[position++];
				if (skipLineFeed) {
					skipLineFeed = false;
					if (c == '\n') {
						continue;
					}
				}
				if (c == '\n') {
					return line == null ? "" : line.toString();
				}
				if (c == '\r') {
					skipLineFeed = true;
					return line == null ? "" : line.toString();
				}
				if (line == null) {
					line = new StringBuilder();
				}
				if (line.length() >= maxLength) {
					throw new SelectionFormatException(lineNumber, "line too long (limit " + maxLength + " characters)");
				}
				line.append(c);
			}
		}
	}

	// --------------------------------------------------------------- write

	/** Writes the selection. Does not close or flush the writer. */
	public static void write(Selection selection, Writer out) throws IOException {
		Objects.requireNonNull(selection, "selection");
		Objects.requireNonNull(out, "out");
		if (selection.isInverted()) {
			out.write(INVERTED + "\n");
		}
		StringBuilder line = new StringBuilder(48);
		for (RegionCoord region : selection.storedRegions()) {
			ChunkSet chunks = selection.storedChunks(region);
			if (chunks.isFull()) {
				line.setLength(0);
				appendRegion(line, region).append('\n');
				out.write(line.toString());
				continue;
			}
			PrimitiveIterator.OfInt it = chunks.iterator();
			while (it.hasNext()) {
				ChunkCoord chunk = region.chunk(it.nextInt());
				line.setLength(0);
				appendRegion(line, region).append(';').append(chunk.x()).append(';').append(chunk.z()).append('\n');
				out.write(line.toString());
			}
		}
	}

	/** Writes the selection as UTF-8. Flushes, but does not close the stream. */
	public static void write(Selection selection, OutputStream out) throws IOException {
		Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
		write(selection, writer);
		writer.flush();
	}

	/** The selection as CSV text. */
	public static String toCsv(Selection selection) {
		StringWriter writer = new StringWriter();
		try {
			write(selection, writer);
		} catch (IOException ex) {
			throw new IllegalStateException("StringWriter failed", ex);
		}
		return writer.toString();
	}

	private static StringBuilder appendRegion(StringBuilder sb, RegionCoord region) {
		return sb.append(region.x()).append(';').append(region.z());
	}
}
