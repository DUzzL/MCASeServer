package de.mcaseserver.core.ops;

import de.mcaseserver.core.chunk.ChunkFormat;
import de.mcaseserver.core.chunk.ChunkFormatException;
import de.mcaseserver.core.chunk.ChunkRelocator;
import de.mcaseserver.core.chunk.UnsupportedVersionException;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import de.mcaseserver.core.version.DataVersions;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Swaps two chunks: each one is moved to the position of the other (all three parts: chunk data, entities, poi). If one
 * of the positions is empty the other chunk is moved there. Plans only; nothing is written here.
 *
 * <p>The result is one change set that covers every file of both region coordinates, so a swap across two regions is a
 * single atomic transaction (the original saves the two regions one after the other). The change set is attached to
 * the region of chunk {@code a} ({@link RegionChanges#region()}); {@link #regions()} lists both.
 *
 * <p>Both chunks are decoded, relocated horizontally (entity UUIDs are kept, because both chunks move and nothing is
 * duplicated), and re-encoded with their compression and timestamp. Only DataVersions 2834 to 5023 are processed; if
 * either chunk has another DataVersion, or cannot be read, nothing is swapped (problem). All other chunks of the
 * rewritten files are copied raw and verified byte for byte.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.ui.DialogHelper.swapChunks), MIT License.
 */
public final class SwapOperation {
	private final RegionFolders folders;
	private final ChunkCoord a;
	private final ChunkCoord b;
	private final RegionReadLimits limits;
	private final ExternalFiles external = new ExternalFiles();

	/** @throws IllegalArgumentException if both coordinates are the same chunk or outside the world */
	public SwapOperation(RegionFolders folders, ChunkCoord a, ChunkCoord b, RegionReadLimits limits) {
		this.folders = Objects.requireNonNull(folders, "folders");
		this.a = Objects.requireNonNull(a, "a");
		this.b = Objects.requireNonNull(b, "b");
		this.limits = Objects.requireNonNull(limits, "limits");
		if (a.equals(b)) {
			throw new IllegalArgumentException("two different chunks are required");
		}
		if (!a.isInWorld() || !b.isInWorld()) {
			throw new IllegalArgumentException("chunk outside the world");
		}
	}

	/** The one or two region coordinates the swap touches, in the order of {@code a}, {@code b}. */
	public Set<RegionCoord> regions() {
		Set<RegionCoord> regions = new TreeSet<>();
		regions.add(a.region());
		regions.add(b.region());
		return regions;
	}

	/** Plans the swap. Reads files but never writes. */
	public RegionChanges changes() throws IOException {
		RegionCoord regionA = a.region();
		RegionCoord regionB = b.region();
		List<String> problems = new ArrayList<>();
		try (RegionTriple filesA = RegionTriple.open(folders, regionA, limits, problems);
				RegionTriple filesB = regionA.equals(regionB) ? filesA
						: RegionTriple.open(folders, regionB, limits, problems)) {
			if (!problems.isEmpty()) {
				return failed(regionA, problems);
			}
			int indexA = a.index();
			int indexB = b.index();
			ChunkReadResult.Raw[] rawA = new ChunkReadResult.Raw[3];
			ChunkReadResult.Raw[] rawB = new ChunkReadResult.Raw[3];
			CompoundTag[] rootA = new CompoundTag[3];
			CompoundTag[] rootB = new CompoundTag[3];
			load(filesA, regionA, indexA, rawA, rootA, problems);
			load(filesB, regionB, indexB, rawB, rootB, problems);
			if (!problems.isEmpty()) {
				return failed(regionA, problems);
			}
			boolean existsA = anyPart(rawA);
			boolean existsB = anyPart(rawB);
			if (!existsA && !existsB) {
				return new RegionChanges(regionA, List.of(), 0, List.of(), List.of());
			}

			// Chunk A moves to B's position and vice versa.
			relocate(rootA, b.x() - a.x(), b.z() - a.z(), "chunk " + a.x() + "," + a.z(), problems);
			relocate(rootB, a.x() - b.x(), a.z() - b.z(), "chunk " + b.x() + "," + b.z(), problems);
			if (!problems.isEmpty()) {
				return failed(regionA, problems);
			}

			List<RegionCoord> distinct = regionA.equals(regionB) ? List.of(regionA) : List.of(regionA, regionB);
			FileBuilder[][] builders = new FileBuilder[distinct.size()][3];
			List<String> keepProblems = new ArrayList<>();
			for (int r = 0; r < distinct.size(); r++) {
				RegionTriple files = r == 0 ? filesA : filesB;
				for (int part = 0; part < 3; part++) {
					// A part is involved if either chunk has it: it leaves one file and lands in the other.
					boolean involved = rawA[part] != null || rawB[part] != null;
					if (!involved) {
						continue;
					}
					builders[r][part] = new FileBuilder(files.file(part), distinct.get(r), limits);
					fillRaw(files, builders[r][part], distinct.get(r), part, keepProblems);
				}
			}
			problems.addAll(keepProblems);
			if (!problems.isEmpty()) {
				return failed(regionA, problems);
			}

			int rA = 0;
			int rB = regionA.equals(regionB) ? 0 : 1;
			for (int part = 0; part < 3; part++) {
				// A's data goes to B's slot, B's data goes to A's slot.
				place(builders[rB][part], indexB, rootA[part], rawA[part]);
				place(builders[rA][part], indexA, rootB[part], rawB[part]);
			}

			List<RegionChanges.FileEffect> effects = new ArrayList<>();
			List<FileChange> fileChanges = new ArrayList<>();
			for (int r = 0; r < distinct.size(); r++) {
				RegionTriple files = r == 0 ? filesA : filesB;
				for (int part = 0; part < 3; part++) {
					FileBuilder builder = builders[r][part];
					if (builder == null) {
						continue;
					}
					builder.appendChanges(fileChanges, external);
					if (!files.exists(part) && builder.count() == 0) {
						continue;
					}
					int before = files.exists(part) ? files.reader(part).header().allocatedCount() : 0;
					effects.add(new RegionChanges.FileEffect(builder.file(), before, builder.encodedCount(),
							builder.count() == 0));
				}
			}
			int moved = (existsA ? 1 : 0) + (existsB ? 1 : 0);
			return new RegionChanges(regionA, List.copyOf(effects), moved, List.copyOf(fileChanges), List.of());
		}
	}

	private static boolean anyPart(ChunkReadResult.Raw[] raws) {
		return raws[0] != null || raws[1] != null || raws[2] != null;
	}

	private static RegionChanges failed(RegionCoord region, List<String> problems) {
		return new RegionChanges(region, List.of(), 0, List.of(), List.copyOf(problems));
	}

	private void load(RegionTriple files, RegionCoord region, int index, ChunkReadResult.Raw[] raws,
			CompoundTag[] roots, List<String> problems) {
		for (int part = 0; part < 3; part++) {
			if (!files.allocated(part, index)) {
				continue;
			}
			String what = ChangeOperation.describe(files, part, region, index);
			raws[part] = ChunkCodec.readRaw(files.reader(part), index, what, problems);
			if (raws[part] != null) {
				roots[part] = ChunkCodec.decode(raws[part], limits, what, problems);
			}
		}
	}

	private static void relocate(CompoundTag[] roots, int dx, int dz, String chunkText, List<String> problems) {
		ChunkRelocator relocator = ChunkRelocator.keepingUuids();
		for (int part = 0; part < 3; part++) {
			if (roots[part] == null) {
				continue;
			}
			try {
				ChunkFormat.of(DataVersions.of(roots[part]));
				boolean moved = switch (part) {
					case RegionTriple.REGION -> relocator.relocateRegionChunk(roots[part], dx, dz, 0);
					case RegionTriple.ENTITIES -> relocator.relocateEntitiesChunk(roots[part], dx, dz, 0);
					default -> relocator.relocatePoiChunk(roots[part], dx, dz, 0);
				};
				if (!moved) {
					problems.add(chunkText + ": " + RegionTriple.NAMES[part] + " part has no position data to move");
				}
			} catch (UnsupportedVersionException e) {
				problems.add(chunkText + " (" + RegionTriple.NAMES[part] + "): " + e.getMessage());
			} catch (ChunkFormatException | ArithmeticException e) {
				problems.add(chunkText + " (" + RegionTriple.NAMES[part] + "): malformed chunk data ("
						+ e.getMessage() + ")");
			}
		}
	}

	private void fillRaw(RegionTriple files, FileBuilder builder, RegionCoord region, int part, List<String> problems) {
		if (!files.exists(part)) {
			return;
		}
		for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
			if (files.allocated(part, i)) {
				ChunkReadResult.Raw raw = ChunkCodec.readRaw(files.reader(part), i,
						ChangeOperation.describe(files, part, region, i), problems);
				if (raw != null) {
					builder.raw(i, raw);
				}
			}
		}
	}

	private static void place(FileBuilder builder, int index, CompoundTag root, ChunkReadResult.Raw raw) {
		if (builder == null) {
			return;
		}
		if (root != null) {
			builder.encoded(index, root, raw.compression(), raw.timestamp());
		} else {
			builder.remove(index);
		}
	}
}
