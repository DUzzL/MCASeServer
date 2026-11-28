package de.mcaseserver.core.region;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtException;
import de.mcaseserver.core.nbt.NbtReader;
import de.mcaseserver.core.region.ChunkProblem.Kind;
import de.mcaseserver.core.region.ChunkReadResult.Absent;
import de.mcaseserver.core.region.ChunkReadResult.Decoded;
import de.mcaseserver.core.region.ChunkReadResult.Failed;
import de.mcaseserver.core.region.ChunkReadResult.Raw;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Objects;

/**
 * Read-only access to one region file. Safe against arbitrary file content: every problem is reported as a
 * {@link ChunkProblem}, nothing is repaired.
 *
 * <p>The file is read with positional reads on a read-only channel; it is never memory-mapped, because a mapping keeps
 * the file locked on Windows and would block the server from replacing it. The server may write the file concurrently;
 * a chunk read during such a write can fail validation, and callers decide whether to retry.
 *
 * <p>Instances are not thread-safe for concurrent use of the same instance.
 */
public final class RegionFileReader implements AutoCloseable {
	private final Path file;
	private final int regionX;
	private final int regionZ;
	private final RegionReadLimits limits;
	private final FileChannel channel;
	private final long fileSize;
	private final RegionHeader header;
	private final ChunkProblem fileProblem;

	private RegionFileReader(Path file, int regionX, int regionZ, RegionReadLimits limits, FileChannel channel,
			long fileSize, RegionHeader header, ChunkProblem fileProblem) {
		this.file = file;
		this.regionX = regionX;
		this.regionZ = regionZ;
		this.limits = limits;
		this.channel = channel;
		this.fileSize = fileSize;
		this.header = header;
		this.fileProblem = fileProblem;
	}

	/**
	 * Opens a region file. The file name must be a valid {@code r.<x>.<z>.mca}; the caller is responsible for having
	 * resolved the path inside an allowed directory.
	 *
	 * @throws IOException if the file cannot be opened at all
	 */
	public static RegionFileReader open(Path file, RegionReadLimits limits) throws IOException {
		Objects.requireNonNull(limits, "limits");
		Path name = file.getFileName();
		int[] coords = name == null ? null : RegionFormat.parseRegionFileName(name.toString());
		if (coords == null) {
			throw new IllegalArgumentException("not a region file name: " + name);
		}
		return open(file, coords[0], coords[1], limits);
	}

	/**
	 * Opens a file that holds region {@code (regionX, regionZ)} under a different name (e.g. a transaction temp file
	 * that must be verified before it is renamed). External chunks are resolved in the same directory.
	 */
	public static RegionFileReader openAs(Path file, int regionX, int regionZ, RegionReadLimits limits)
			throws IOException {
		Objects.requireNonNull(limits, "limits");
		RegionFormat.checkRegionCoord(regionX, regionZ);
		return open(file, regionX, regionZ, limits);
	}

	private static RegionFileReader open(Path file, int regionX, int regionZ, RegionReadLimits limits)
			throws IOException {
		int[] coords = {regionX, regionZ};
		FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
		try {
			long size = channel.size();
			byte[] headerBytes = new byte[RegionFormat.HEADER_BYTES];
			ChunkProblem fileProblem = null;
			RegionHeader header;
			if (size < RegionFormat.HEADER_BYTES) {
				// Vanilla treats such files as empty; report it but expose an empty header.
				if (size > 0) {
					fileProblem = new ChunkProblem(-1, Kind.HEADER_TRUNCATED, "file has only " + size + " bytes");
				}
				header = RegionHeader.parse(headerBytes, RegionFormat.HEADER_BYTES);
			} else {
				readFully(channel, ByteBuffer.wrap(headerBytes), 0);
				header = RegionHeader.parse(headerBytes, size);
			}
			return new RegionFileReader(file, coords[0], coords[1], limits, channel, size, header, fileProblem);
		} catch (IOException | RuntimeException e) {
			channel.close();
			throw e;
		}
	}

	public int regionX() {
		return regionX;
	}

	public int regionZ() {
		return regionZ;
	}

	public long fileSize() {
		return fileSize;
	}

	public RegionHeader header() {
		return header;
	}

	/** File-level problem (e.g. truncated header) or {@code null}. */
	public ChunkProblem fileProblem() {
		return fileProblem;
	}

	/** Header-level problems of all slots. */
	public List<ChunkProblem> headerProblems() {
		return header.problems();
	}

	/** Reads the compressed stream of a slot without decoding it. */
	public ChunkReadResult readRaw(int index) {
		checkIndex(index);
		if (!header.isAllocated(index)) {
			return new Absent();
		}
		if (!header.isUsable(index)) {
			return new Failed(headerProblem(index));
		}
		int sectorBytes = header.sectorCount(index) * RegionFormat.SECTOR_BYTES;
		long position = (long) header.sectorOffset(index) * RegionFormat.SECTOR_BYTES;
		int available = (int) Math.min(sectorBytes, fileSize - position);
		if (available < RegionFormat.CHUNK_HEADER_BYTES) {
			return failed(index, Kind.BAD_LENGTH, "chunk header truncated");
		}
		byte[] sectors = new byte[available];
		try {
			readFully(channel, ByteBuffer.wrap(sectors), position);
		} catch (IOException e) {
			return failed(index, Kind.IO_ERROR, e.getClass().getSimpleName());
		}
		int length = ((sectors[0] & 0xFF) << 24) | ((sectors[1] & 0xFF) << 16) | ((sectors[2] & 0xFF) << 8)
				| (sectors[3] & 0xFF);
		int compressionId = sectors[4] & 0xFF;
		boolean external = (compressionId & RegionFormat.EXTERNAL_FLAG) != 0;
		CompressionType compression = CompressionType.byId(compressionId & ~RegionFormat.EXTERNAL_FLAG);
		if (length <= 0) {
			return failed(index, Kind.BAD_LENGTH, "declared length " + length);
		}
		if (compression == null) {
			return failed(index, Kind.UNKNOWN_COMPRESSION, "compression id " + compressionId);
		}
		if (external) {
			return readExternal(index, compression);
		}
		int streamLength = length - 1;
		if (streamLength > available - RegionFormat.CHUNK_HEADER_BYTES) {
			return failed(index, Kind.BAD_LENGTH,
					"declared length " + length + " exceeds " + (available - RegionFormat.CHUNK_HEADER_BYTES) + " bytes");
		}
		byte[] data = new byte[streamLength];
		System.arraycopy(sectors, RegionFormat.CHUNK_HEADER_BYTES, data, 0, streamLength);
		return new Raw(compression, false, data, header.timestamp(index));
	}

	/** Reads and decodes a slot. */
	public ChunkReadResult read(int index) {
		ChunkReadResult raw = readRaw(index);
		if (!(raw instanceof Raw r)) {
			return raw;
		}
		if (r.compression() == CompressionType.CUSTOM) {
			return failed(index, Kind.CUSTOM_COMPRESSION, "custom compression (id 127) cannot be decoded");
		}
		byte[] nbt;
		try {
			nbt = ChunkCompression.decompress(r.compression(), r.data(), 0, r.data().length,
					limits.maxDecompressedBytes());
		} catch (ChunkCompression.TooLargeException e) {
			return failed(index, Kind.TOO_LARGE, e.getMessage());
		} catch (IOException e) {
			return failed(index, Kind.DECOMPRESSION_FAILED, r.compression() + ": " + e.getMessage());
		}
		try {
			NamedTag root = NbtReader.readCompoundRoot(nbt, limits.nbt());
			return new Decoded((CompoundTag) root.tag(), r.compression(), r.external(), r.timestamp());
		} catch (NbtException e) {
			return failed(index, Kind.NBT_INVALID, e.getMessage());
		}
	}

	/** Convenience: reads a slot by chunk coordinates (absolute or region-relative). */
	public ChunkReadResult read(int chunkX, int chunkZ) {
		return read(RegionFormat.chunkIndex(chunkX, chunkZ));
	}

	private ChunkReadResult readExternal(int index, CompressionType compression) {
		int chunkX = regionX * 32 + (index & 31);
		int chunkZ = regionZ * 32 + (index >> 5);
		Path dir = file.toAbsolutePath().getParent();
		Path external = dir.resolve(RegionFormat.externalFileName(chunkX, chunkZ));
		try {
			BasicFileAttributes attrs = Files.readAttributes(external, BasicFileAttributes.class,
					LinkOption.NOFOLLOW_LINKS);
			if (!attrs.isRegularFile()) {
				return failed(index, Kind.EXTERNAL_UNAVAILABLE, external.getFileName() + " is not a regular file");
			}
			if (attrs.size() > limits.maxExternalBytes()) {
				return failed(index, Kind.EXTERNAL_UNAVAILABLE, external.getFileName() + " exceeds size limit");
			}
			try (FileChannel ch = FileChannel.open(external, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
				long size = ch.size();
				if (size > limits.maxExternalBytes()) {
					return failed(index, Kind.EXTERNAL_UNAVAILABLE, external.getFileName() + " exceeds size limit");
				}
				byte[] data = new byte[(int) size];
				readFully(ch, ByteBuffer.wrap(data), 0);
				return new Raw(compression, true, data, header.timestamp(index));
			}
		} catch (java.nio.file.NoSuchFileException e) {
			return failed(index, Kind.EXTERNAL_UNAVAILABLE, external.getFileName() + " is missing");
		} catch (IOException e) {
			return failed(index, Kind.EXTERNAL_UNAVAILABLE, external.getFileName() + ": " + e.getClass().getSimpleName());
		}
	}

	private ChunkProblem headerProblem(int index) {
		for (ChunkProblem problem : header.problems()) {
			if (problem.index() == index) {
				return problem;
			}
		}
		return new ChunkProblem(index, Kind.OUT_OF_BOUNDS, "invalid location entry");
	}

	private static Failed failed(int index, Kind kind, String detail) {
		return new Failed(new ChunkProblem(index, kind, detail));
	}

	private static void checkIndex(int index) {
		if (index < 0 || index >= RegionFormat.CHUNKS_PER_REGION) {
			throw new IndexOutOfBoundsException("chunk index " + index);
		}
	}

	private static void readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
		long pos = position;
		while (buffer.hasRemaining()) {
			int read = channel.read(buffer, pos);
			if (read < 0) {
				throw new java.io.EOFException("unexpected end of file at " + pos);
			}
			pos += read;
		}
	}

	@Override
	public void close() throws IOException {
		channel.close();
	}
}
