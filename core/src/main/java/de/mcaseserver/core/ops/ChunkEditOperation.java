package de.mcaseserver.core.ops;

import de.mcaseserver.core.McaseCore;
import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtWriter;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.IntArrayTag;
import de.mcaseserver.core.nbt.Tag.NumberTag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Edits (replaces or deletes) the chunk data, entities and poi parts of <em>one</em> chunk, for the NBT/chunk editor.
 * Plans only; nothing is written here, the returned change set is applied by a transaction.
 *
 * <p>The editor loads a chunk with {@link ChunkView#load} and remembers the {@linkplain #partHash hash} of every part.
 * Planning compares them with the current files and refuses to continue if any part changed meanwhile (the server may
 * have written the chunk), so an edit never overwrites newer data.
 *
 * <p>Every other slot of an affected file is copied as the raw compressed stream and verified byte for byte; a file
 * with an unreadable other slot is not rewritten (nothing is silently dropped). The edited slot is encoded with the
 * compression the part already has ({@code ZLIB} for a new part) and keeps its timestamp (0 for a new part); the
 * verifier decodes the written slot and compares the NBT. Deleting the last chunk of a file deletes the file, and the
 * {@code .mcc} files are kept in line with the slots like in the other operations.
 */
public final class ChunkEditOperation {
	/** The hash of a part that does not exist. */
	public static final String ABSENT = "absent";

	/** Problem text when a part changed since the editor loaded it (callers may test for it with startsWith). */
	public static final String STALE = "Chunk wurde seit dem Laden geändert";

	/** What to do with one part. */
	public enum Kind {
		/** Leave the part as it is. */
		KEEP,
		/** Write {@link PartEdit#root()} as the new part. */
		REPLACE,
		/** Remove the part. */
		DELETE
	}

	/**
	 * The edit of one part.
	 *
	 * @param kind what to do
	 * @param root the new root compound; only used (and required) for {@link Kind#REPLACE}, otherwise ignored
	 */
	public record PartEdit(Kind kind, CompoundTag root) {
		public PartEdit {
			Objects.requireNonNull(kind, "kind");
			if (kind == Kind.REPLACE) {
				Objects.requireNonNull(root, "root");
			} else {
				root = null;
			}
		}

		public static PartEdit keep() {
			return new PartEdit(Kind.KEEP, null);
		}

		public static PartEdit delete() {
			return new PartEdit(Kind.DELETE, null);
		}

		public static PartEdit replace(CompoundTag root) {
			return new PartEdit(Kind.REPLACE, root);
		}
	}

	private final RegionFolders folders;
	private final RegionReadLimits limits;
	private final ChunkCoord chunk;
	private final PartEdit[] edits;
	private final String[] expectedHashes;
	private final ExternalFiles external = new ExternalFiles();

	/**
	 * @param expectedHashes three entries (chunk data, entities, poi): the hashes of the parts as the editor loaded
	 *                       them, {@link #ABSENT} for a part that did not exist
	 */
	public ChunkEditOperation(RegionFolders folders, RegionReadLimits limits, ChunkCoord chunk, PartEdit region,
			PartEdit entities, PartEdit poi, String[] expectedHashes) {
		this.folders = Objects.requireNonNull(folders, "folders");
		this.limits = Objects.requireNonNull(limits, "limits");
		this.chunk = Objects.requireNonNull(chunk, "chunk");
		this.edits = new PartEdit[] {Objects.requireNonNull(region, "region"),
			Objects.requireNonNull(entities, "entities"), Objects.requireNonNull(poi, "poi")};
		Objects.requireNonNull(expectedHashes, "expectedHashes");
		if (expectedHashes.length != 3) {
			throw new IllegalArgumentException("expectedHashes needs 3 entries");
		}
		this.expectedHashes = expectedHashes.clone();
		for (String hash : this.expectedHashes) {
			Objects.requireNonNull(hash, "expectedHashes entry");
		}
	}

	/**
	 * Hash of a stored chunk stream: hex SHA-256 over the compression id byte, the external flag byte, the timestamp
	 * (4 bytes, big endian) and the compressed data.
	 */
	public static String partHash(ChunkReadResult.Raw raw) {
		MessageDigest digest = sha256();
		int timestamp = raw.timestamp();
		digest.update((byte) raw.compression().id());
		digest.update((byte) (raw.external() ? 1 : 0));
		digest.update(new byte[] {(byte) (timestamp >>> 24), (byte) (timestamp >>> 16), (byte) (timestamp >>> 8),
			(byte) timestamp});
		digest.update(raw.data());
		return HexFormat.of().formatHex(digest.digest());
	}

	/** The hash of whatever a slot read returned: stream hash, {@link #ABSENT}, or an {@code unreadable:} marker. */
	static String hashOf(ChunkReadResult result) {
		return switch (result) {
			case ChunkReadResult.Raw raw -> partHash(raw);
			case ChunkReadResult.Absent absent -> ABSENT;
			case ChunkReadResult.Failed failed ->
				"unreadable:" + failed.problem().kind() + ":" + failed.problem().detail();
			case ChunkReadResult.Decoded decoded -> throw new IllegalArgumentException("decoded result has no hash");
		};
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required", e);
		}
	}

	/**
	 * Plans the edit. Reads files but never writes.
	 *
	 * @param region must be the region of the chunk
	 * @throws IllegalArgumentException if {@code region} is not the region of the chunk
	 */
	public RegionChanges changesFor(RegionCoord region) throws IOException {
		Objects.requireNonNull(region, "region");
		if (!region.equals(chunk.region())) {
			throw new IllegalArgumentException("chunk " + chunk + " is not in region " + region);
		}
		List<String> problems = new ArrayList<>();
		if (Arrays.stream(edits).allMatch(e -> e.kind() == Kind.KEEP)) {
			return result(region, List.of(), 0, List.of(), problems);
		}
		validate(problems);
		if (!problems.isEmpty()) {
			return result(region, List.of(), 0, List.of(), problems);
		}

		int index = chunk.index();
		List<RegionChanges.FileEffect> effects = new ArrayList<>();
		List<FileChange> fileChanges = new ArrayList<>();
		try (RegionTriple triple = RegionTriple.open(folders, region, limits, problems)) {
			if (!problems.isEmpty()) {
				return result(region, List.of(), 0, List.of(), problems);
			}
			String[] current = new String[3];
			ChunkReadResult[] currentRaw = new ChunkReadResult[3];
			for (int part = 0; part < 3; part++) {
				currentRaw[part] = triple.allocated(part, index) ? triple.reader(part).readRaw(index)
						: new ChunkReadResult.Absent();
				current[part] = hashOf(currentRaw[part]);
				if (!current[part].equals(expectedHashes[part])) {
					problems.add(STALE);
					return result(region, List.of(), 0, List.of(), problems);
				}
			}

			boolean changed = false;
			for (int part = 0; part < 3; part++) {
				PartEdit edit = edits[part];
				if (edit.kind() == Kind.KEEP) {
					continue;
				}
				boolean existed = triple.allocated(part, index);
				if (edit.kind() == Kind.DELETE && !existed) {
					continue;
				}
				FileBuilder builder = new FileBuilder(triple.file(part), region, limits);
				int before = triple.exists(part) ? triple.reader(part).header().allocatedCount() : 0;
				if (triple.exists(part)) {
					copyOtherSlots(triple, part, index, builder, region, problems);
				}
				if (edit.kind() == Kind.REPLACE) {
					CompressionType compression = CompressionType.ZLIB;
					int timestamp = 0;
					if (existed) {
						timestamp = triple.reader(part).header().timestamp(index);
						if (currentRaw[part] instanceof ChunkReadResult.Raw raw
								&& raw.compression() != CompressionType.CUSTOM) {
							compression = raw.compression();
						}
					}
					if (!checkEncodable(edit.root(), part, problems)) {
						continue;
					}
					builder.encoded(index, edit.root(), compression, timestamp);
				}
				if (!problems.isEmpty()) {
					continue;
				}
				builder.appendChanges(fileChanges, external);
				effects.add(new RegionChanges.FileEffect(triple.file(part), before, 1, builder.count() == 0));
				changed = true;
			}
			if (!problems.isEmpty()) {
				return result(region, List.of(), 0, List.of(), problems);
			}
			return result(region, effects, changed ? 1 : 0, fileChanges, problems);
		}
	}

	private static RegionChanges result(RegionCoord region, List<RegionChanges.FileEffect> effects, int affected,
			List<FileChange> fileChanges, List<String> problems) {
		return new RegionChanges(region, List.copyOf(effects), problems.isEmpty() ? affected : 0,
				problems.isEmpty() ? List.copyOf(fileChanges) : List.of(), List.copyOf(problems));
	}

	/** Raw-copies every slot of the file except the edited one; unreadable slots are problems. */
	private void copyOtherSlots(RegionTriple triple, int part, int index, FileBuilder builder, RegionCoord region,
			List<String> problems) {
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			if (i == index || !triple.allocated(part, i)) {
				continue;
			}
			ChunkReadResult.Raw raw = ChunkCodec.readRaw(triple.reader(part), i,
					ChangeOperation.describe(triple, part, region, i), problems);
			if (raw != null) {
				builder.raw(i, raw);
			}
		}
	}

	/** The new root has to be encodable and small enough to be read back (the verifier decodes it). */
	private boolean checkEncodable(CompoundTag root, int part, List<String> problems) {
		try {
			byte[] nbt = NbtWriter.toBytes(new NamedTag("", root), limits.nbt());
			if (nbt.length > limits.maxDecompressedBytes()) {
				problems.add(partName(part) + ": Daten sind zu groß (" + nbt.length + " Bytes, Limit "
						+ limits.maxDecompressedBytes() + ")");
				return false;
			}
			return true;
		} catch (RuntimeException e) {
			problems.add(partName(part) + ": kann nicht gespeichert werden (" + e.getClass().getSimpleName() + ": "
					+ e.getMessage() + ")");
			return false;
		}
	}

	private static String partName(int part) {
		return RegionTriple.NAMES[part];
	}

	// ---- validation of the new roots ----

	private void validate(List<String> problems) {
		if (edits[RegionTriple.REGION].kind() == Kind.REPLACE) {
			validateRegionRoot(edits[RegionTriple.REGION].root(), problems);
		}
		if (edits[RegionTriple.ENTITIES].kind() == Kind.REPLACE) {
			CompoundTag root = edits[RegionTriple.ENTITIES].root();
			checkMaxVersion(root, "entities", problems);
			checkPosition(root, problems);
		}
		if (edits[RegionTriple.POI].kind() == Kind.REPLACE) {
			checkMaxVersion(edits[RegionTriple.POI].root(), "poi", problems);
		}
	}

	private void validateRegionRoot(CompoundTag root, List<String> problems) {
		Tag version = root.get("DataVersion");
		if (!(version instanceof NumberTag number)) {
			problems.add("region: DataVersion fehlt");
			return;
		}
		long dataVersion = number.asLong();
		if (dataVersion < ChunkFormat.MIN_WRITE_VERSION || dataVersion > McaseCore.MAX_TESTED_DATA_VERSION) {
			problems.add("region: DataVersion " + dataVersion + " wird nicht unterstützt (erlaubt "
					+ ChunkFormat.MIN_WRITE_VERSION + " bis " + McaseCore.MAX_TESTED_DATA_VERSION + ")");
			return;
		}
		ChunkFormat format = ChunkFormat.of((int) dataVersion);
		CompoundTag body = format.body(root);
		if (body == null) {
			problems.add("region: Level fehlt");
			return;
		}
		checkCoordinate(body, "xPos", chunk.x(), problems);
		checkCoordinate(body, "zPos", chunk.z(), problems);
	}

	private static void checkCoordinate(CompoundTag body, String key, int expected, List<String> problems) {
		if (!(body.get(key) instanceof NumberTag number)) {
			problems.add("region: " + key + " fehlt");
		} else if (number.asLong() != expected) {
			problems.add("region: " + key + " ist " + number.asLong() + ", der Chunk liegt bei " + expected);
		}
	}

	private static void checkMaxVersion(CompoundTag root, String name, List<String> problems) {
		if (root.get("DataVersion") instanceof NumberTag number
				&& number.asLong() > McaseCore.MAX_TESTED_DATA_VERSION) {
			problems.add(name + ": DataVersion " + number.asLong() + " ist neuer als die getestete Version "
					+ McaseCore.MAX_TESTED_DATA_VERSION);
		}
	}

	private void checkPosition(CompoundTag root, List<String> problems) {
		Tag position = root.get("Position");
		if (position == null) {
			return;
		}
		if (!(position instanceof IntArrayTag array) || array.value().length != 2) {
			problems.add("entities: Position ist kein Int-Array mit zwei Werten");
		} else if (array.value()[0] != chunk.x() || array.value()[1] != chunk.z()) {
			problems.add("entities: Position [" + array.value()[0] + ", " + array.value()[1]
					+ "] passt nicht zum Chunk [" + chunk.x() + ", " + chunk.z() + "]");
		}
	}
}
