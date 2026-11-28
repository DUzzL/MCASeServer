package de.mcaseserver.core.ops;

import de.mcaseserver.core.change.Changes;
import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.chunk.ChunkFormatException;
import de.mcaseserver.core.chunk.ChunkParts;
import de.mcaseserver.core.chunk.UnsupportedVersionException;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.script.ScriptExecutionException;
import de.mcaseserver.core.script.ScriptTimeoutException;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import de.mcaseserver.core.version.DataVersions;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Applies a list of field changes ({@link Changes}) to the selected chunks of regions. Plans only; nothing is written
 * here, the returned change sets are applied by a transaction.
 *
 * <p>Only chunks whose NBT, compression or timestamp actually changed are re-encoded; every other chunk of a rewritten
 * file is copied as the raw compressed stream and verified byte for byte. A file without any changed chunk is not
 * rewritten at all. The verifiers decode every re-encoded slot of the written file and compare it with the intended
 * compound.
 *
 * <p>A region is skipped (no changes, {@link RegionChanges#problems()} filled) if a selected chunk cannot be read, has
 * a DataVersion outside {@code 2834} to {@code 5023}, or cannot be changed because its data is malformed, or if a
 * chunk that is kept cannot be carried over (unreadable slot, custom compression).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.job.ChangeFieldsJob, {@code Region.applyFieldChanges}), MIT
 * License. Differences: atomic per region coordinate, raw copy of unchanged chunks, no silent loss of chunks that
 * cannot be parsed, the entities and poi files follow in the same change set.
 */
public final class ChangeOperation {
	private final RegionFolders folders;
	private final RegionReadLimits limits;
	private final Changes changes;
	private final boolean force;
	private final ExternalFiles external = new ExternalFiles();

	/**
	 * @param force "force" mode: create tags that do not exist; otherwise only existing tags are changed
	 */
	public ChangeOperation(RegionFolders folders, RegionReadLimits limits, Changes changes, boolean force) {
		this.folders = Objects.requireNonNull(folders, "folders");
		this.limits = Objects.requireNonNull(limits, "limits");
		this.changes = Objects.requireNonNull(changes, "changes");
		this.force = force;
	}

	/**
	 * Plans the changes for the selected chunks of one region coordinate. Reads files but never writes.
	 *
	 * @param selected chunks to change (index = (x &amp; 31) + (z &amp; 31) * 32)
	 */
	public RegionChanges changesFor(RegionCoord region, ChunkSet selected) throws IOException {
		List<String> problems = new ArrayList<>();
		List<RegionChanges.FileEffect> effects = new ArrayList<>();
		List<FileChange> fileChanges = new ArrayList<>();
		int affectedChunks = 0;
		try (RegionTriple triple = RegionTriple.open(folders, region, limits, problems)) {
			if (changes.isEmpty() || !problems.isEmpty()) {
				return result(region, effects, 0, fileChanges, problems);
			}
			FileBuilder[] builders = new FileBuilder[3];
			List<Map<Integer, String>> broken = List.of(new HashMap<>(), new HashMap<>(), new HashMap<>());
			for (int part = 0; part < 3; part++) {
				if (triple.exists(part)) {
					builders[part] = new FileBuilder(triple.file(part), region, limits);
				}
			}

			try {
				for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
					if (!triple.anyAllocated(i)) {
						continue;
					}
					if (selected.get(i)) {
						if (changeChunk(triple, builders, region, i, problems)) {
							affectedChunks++;
						}
					} else {
						keepChunk(triple, builders, broken, region, i);
					}
				}
			} catch (ScriptTimeoutException e) {
				// a script that never returns would cost the time limit for every remaining chunk: give up on the region
				problems.add(e.getMessage() + "; region skipped");
			}

			if (!problems.isEmpty()) {
				return result(region, effects, 0, fileChanges, problems);
			}
			for (int part = 0; part < 3; part++) {
				FileBuilder builder = builders[part];
				if (builder == null || builder.encodedCount() == 0) {
					continue;
				}
				problems.addAll(broken.get(part).values());
				if (problems.isEmpty()) {
					builder.appendChanges(fileChanges, external);
					effects.add(new RegionChanges.FileEffect(builder.file(), triple.reader(part).header().allocatedCount(),
							builder.encodedCount(), false));
				}
			}
			if (!problems.isEmpty()) {
				return result(region, new ArrayList<>(), 0, new ArrayList<>(), problems);
			}
			return result(region, effects, affectedChunks, fileChanges, problems);
		}
	}

	private static RegionChanges result(RegionCoord region, List<RegionChanges.FileEffect> effects, int affected,
			List<FileChange> fileChanges, List<String> problems) {
		return new RegionChanges(region, List.copyOf(effects), affected,
				problems.isEmpty() ? List.copyOf(fileChanges) : List.of(), List.copyOf(problems));
	}

	/** Chunks that are not selected stay as they are: raw copies. */
	private void keepChunk(RegionTriple triple, FileBuilder[] builders, List<Map<Integer, String>> broken,
			RegionCoord region, int index) {
		for (int part = 0; part < 3; part++) {
			if (!triple.allocated(part, index)) {
				continue;
			}
			List<String> issue = new ArrayList<>(1);
			ChunkReadResult.Raw raw = ChunkCodec.readRaw(triple.reader(part), index,
					describe(triple, part, region, index), issue);
			if (raw != null) {
				builders[part].raw(index, raw);
			} else {
				broken.get(part).put(index, issue.getFirst());
			}
		}
	}

	/** Reads, changes and (if something changed) re-encodes a selected chunk. Returns true if it changed. */
	private boolean changeChunk(RegionTriple triple, FileBuilder[] builders, RegionCoord region, int index,
			List<String> problems) {
		ChunkReadResult.Raw[] raws = new ChunkReadResult.Raw[3];
		ChunkParts.Part[] parts = new ChunkParts.Part[3];
		CompoundTag[] originals = new CompoundTag[3];
		boolean ok = true;
		for (int part = 0; part < 3; part++) {
			if (!triple.allocated(part, index)) {
				continue;
			}
			String what = describe(triple, part, region, index);
			raws[part] = ChunkCodec.readRaw(triple.reader(part), index, what, problems);
			CompoundTag root = raws[part] == null ? null : ChunkCodec.decode(raws[part], limits, what, problems);
			if (root == null) {
				ok = false;
				continue;
			}
			originals[part] = root.copy();
			parts[part] = new ChunkParts.Part(root, raws[part].compression(), raws[part].timestamp());
		}
		if (!ok) {
			return false;
		}
		ChunkParts chunk = new ChunkParts(parts[RegionTriple.REGION], parts[RegionTriple.ENTITIES],
				parts[RegionTriple.POI]);
		String chunkText = "chunk " + (region.x() * 32 + (index & 31)) + "," + (region.z() * 32 + (index >> 5));
		try {
			// every part has to be of a writable version, not only the one that decides the layout
			for (int part = 0; part < 3; part++) {
				if (parts[part] != null) {
					ChunkFormat.of(DataVersions.of(parts[part].root()));
				}
			}
			chunk.format();
			changes.apply(chunk, force, new ChunkCoord(region.x() * 32 + (index & 31), region.z() * 32 + (index >> 5)));
		} catch (ScriptTimeoutException e) {
			throw e;
		} catch (ScriptExecutionException e) {
			problems.add(chunkText + ": " + e.getMessage());
			return false;
		} catch (UnsupportedVersionException e) {
			problems.add(chunkText + ": " + e.getMessage());
			return false;
		} catch (ChunkFormatException e) {
			problems.add(chunkText + ": malformed chunk data (" + e.getMessage() + ")");
			return false;
		} catch (RuntimeException e) {
			problems.add(chunkText + ": cannot be changed (" + e.getClass().getSimpleName() + ")");
			return false;
		}

		boolean changed = false;
		for (int part = 0; part < 3; part++) {
			if (parts[part] == null) {
				continue;
			}
			ChunkParts.Part now = parts[part];
			boolean partChanged = !now.root().equals(originals[part]) || now.compression() != raws[part].compression()
					|| now.timestamp() != raws[part].timestamp();
			if (partChanged) {
				builders[part].encoded(index, now.root(), now.compression(), now.timestamp());
				changed = true;
			} else {
				builders[part].raw(index, raws[part]);
			}
		}
		return changed;
	}

	static String describe(RegionTriple triple, int part, RegionCoord region, int index) {
		Path file = triple.file(part);
		return file.getFileName() + " (" + RegionTriple.NAMES[part] + ") chunk " + (region.x() * 32 + (index & 31))
				+ "," + (region.z() * 32 + (index >> 5));
	}
}
