package de.mcaseserver.core.ops;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtReader;
import de.mcaseserver.core.nbt.NbtWriter;
import de.mcaseserver.core.region.ChunkCompression;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Collects the slots of one region file that is to be written and turns them into file changes with verifiers.
 *
 * <p>A slot is either a <em>raw</em> copy (compressed stream, compression and timestamp exactly as read) or
 * <em>encoded</em> from a root compound. The verifiers check the written file slot by slot: raw slots must be
 * byte-identical, encoded slots must decode to a compound equal to the intended root with the intended compression and
 * timestamp, every other slot must be empty. Oversized chunks go to {@code .mcc} files (written, or deleted when a
 * chunk no longer needs one); those are verified on their own.
 */
final class FileBuilder {
	private sealed interface Expect permits ExpectRaw, ExpectRoot {
	}

	private record ExpectRaw(ChunkReadResult.Raw raw) implements Expect {
	}

	/**
	 * An encoded slot. Only a digest of the intended NBT is kept (a full region of decoded chunks would be hundreds of
	 * megabytes while the transaction runs). The written slot is decoded and serialized again; as the codec keeps the
	 * order of compound entries and is lossless, equal digests mean the decoded compound equals the intended one.
	 */
	@SuppressWarnings("ArrayRecordComponent")
	private record ExpectRoot(byte[] digest, CompressionType compression, int timestamp) implements Expect {
	}

	private final Path file;
	private final Path folder;
	private final RegionCoord region;
	private final RegionReadLimits limits;
	private final RegionFileWriter.Slot[] slots = new RegionFileWriter.Slot[RegionFormat.CHUNKS_PER_REGION];
	private final Expect[] expect = new Expect[RegionFormat.CHUNKS_PER_REGION];
	private int count;
	private int encodedCount;

	FileBuilder(Path file, RegionCoord region, RegionReadLimits limits) {
		this.file = file;
		this.folder = file.getParent();
		this.region = region;
		this.limits = limits;
	}

	Path file() {
		return file;
	}

	/** Number of slots in the file to be written. */
	int count() {
		return count;
	}

	/** Number of slots that were encoded (changed content). */
	int encodedCount() {
		return encodedCount;
	}

	boolean has(int index) {
		return slots[index] != null;
	}

	void raw(int index, ChunkReadResult.Raw raw) {
		put(index, new RegionFileWriter.Slot(raw.compression(), raw.data(), raw.timestamp()), new ExpectRaw(raw));
	}

	void encoded(int index, CompoundTag root, CompressionType compression, int timestamp) {
		byte[] nbt = NbtWriter.toBytes(new NamedTag("", root), limits.nbt());
		RegionFileWriter.Slot slot = new RegionFileWriter.Slot(compression, ChunkCompression.compress(compression, nbt),
				timestamp);
		put(index, slot, new ExpectRoot(digest(nbt), compression, timestamp));
		encodedCount++;
	}

	void remove(int index) {
		if (slots[index] != null) {
			count--;
			slots[index] = null;
			expect[index] = null;
		}
	}

	private void put(int index, RegionFileWriter.Slot slot, Expect expectation) {
		if (slots[index] == null) {
			count++;
		}
		slots[index] = slot;
		expect[index] = expectation;
	}

	/**
	 * Adds the changes that write this file (or delete it if no slot is left) and fix up the external files.
	 *
	 * @param ext lists the external files that exist in the folder
	 */
	void appendChanges(List<FileChange> changes, ExternalFiles ext) throws IOException {
		List<Path> existingExternal = ext.inRegion(folder, region);
		if (count == 0) {
			if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
				changes.add(new FileChange.Delete(file));
			}
			for (Path mcc : existingExternal) {
				changes.add(new FileChange.Delete(mcc));
			}
			return;
		}
		Set<Integer> externalIndices = new HashSet<>();
		Set<Path> externalPaths = new HashSet<>();
		List<FileChange> mccChanges = new java.util.ArrayList<>();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(slots, out, (index, data) -> {
			externalIndices.add(index);
			Path target = folder.resolve(RegionFormat.externalFileName(region.x() * 32 + (index & 31),
					region.z() * 32 + (index >> 5)));
			externalPaths.add(target);
			if (!sameContent(target, data)) {
				mccChanges.add(new FileChange.Write(target, data, mccVerifier(expect[index])));
			}
		});
		changes.addAll(mccChanges);
		for (Path mcc : existingExternal) {
			if (!externalPaths.contains(mcc)) {
				changes.add(new FileChange.Delete(mcc));
			}
		}
		changes.add(new FileChange.Write(file, out.toByteArray(), written -> verify(written, externalIndices)));
	}

	private static boolean sameContent(Path path, byte[] data) {
		try {
			return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == data.length
					&& Arrays.equals(Files.readAllBytes(path), data);
		} catch (IOException e) {
			return false;
		}
	}

	private FileChange.Verifier mccVerifier(Expect expectation) {
		return written -> {
			byte[] bytes = Files.readAllBytes(written);
			if (expectation instanceof ExpectRaw raw) {
				if (!Arrays.equals(bytes, raw.raw().data())) {
					throw new IOException("external file differs from the source stream");
				}
			} else if (expectation instanceof ExpectRoot root) {
				byte[] nbt = ChunkCompression.decompress(root.compression(), bytes, 0, bytes.length,
						limits.maxDecompressedBytes());
				NamedTag decoded = NbtReader.readCompoundRoot(nbt, limits.nbt());
				if (!Arrays.equals(root.digest(), digest(NbtWriter.toBytes(decoded, limits.nbt())))) {
					throw new IOException("external file does not decode to the intended chunk");
				}
			}
		};
	}

	private void verify(Path written, Set<Integer> externalIndices) throws IOException {
		// Before the commit the file has a temporary name and its external files are not in place yet.
		boolean inPlace = written.getFileName().equals(file.getFileName());
		try (RegionFileReader reader = RegionFileReader.openAs(written, region.x(), region.z(), limits)) {
			if (!reader.headerProblems().isEmpty() || reader.fileProblem() != null) {
				throw new IOException("written region has header problems");
			}
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				Expect want = expect[i];
				if (want == null) {
					if (reader.header().isAllocated(i)) {
						throw new IOException("slot " + i + " should be empty");
					}
					continue;
				}
				if (!reader.header().isAllocated(i)) {
					throw new IOException("slot " + i + " is missing");
				}
				if (externalIndices.contains(i) && !inPlace) {
					continue;
				}
				if (want instanceof ExpectRaw raw) {
					verifyRaw(reader, i, raw.raw());
				} else if (want instanceof ExpectRoot root) {
					verifyRoot(reader, i, root);
				}
			}
		}
	}

	private static byte[] digest(byte[] bytes) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(bytes);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required", e);
		}
	}

	private static void verifyRaw(RegionFileReader reader, int i, ChunkReadResult.Raw want) throws IOException {
		if (!(reader.readRaw(i) instanceof ChunkReadResult.Raw got) || got.compression() != want.compression()
				|| got.timestamp() != want.timestamp() || !Arrays.equals(got.data(), want.data())) {
			throw new IOException("slot " + i + " differs after rewrite");
		}
	}

	private void verifyRoot(RegionFileReader reader, int i, ExpectRoot want) throws IOException {
		if (!(reader.read(i) instanceof ChunkReadResult.Decoded got) || got.compression() != want.compression()
				|| got.timestamp() != want.timestamp()
				|| !Arrays.equals(want.digest(), digest(NbtWriter.toBytes(new NamedTag("", got.root()), limits.nbt())))) {
			throw new IOException("slot " + i + " does not decode to the intended chunk");
		}
	}
}
