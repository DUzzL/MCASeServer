package de.mcaseserver.core.ops;

import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Rewrites the region files of a region coordinate compactly: all chunks one after the other without gaps. Every chunk
 * is carried over as its raw compressed stream; nothing is decoded and no content changes. Plans only; nothing is
 * written here.
 *
 * <p>A file is only rewritten if the compact file is smaller than the current one. A region with an unreadable slot or
 * a chunk with custom compression is skipped (problem) rather than losing the chunk.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.job.DefragmentSelectionJob, {@code MCAFile.deFragment}), MIT
 * License. Differences: no chunk is ever dropped silently, the files of the region coordinate are one atomic change
 * set, and the result is verified slot by slot.
 */
public final class DefragmentOperation {
	private final RegionFolders folders;
	private final RegionReadLimits limits;
	private final ExternalFiles external = new ExternalFiles();

	public DefragmentOperation(RegionFolders folders, RegionReadLimits limits) {
		this.folders = Objects.requireNonNull(folders, "folders");
		this.limits = Objects.requireNonNull(limits, "limits");
	}

	/**
	 * Plans the defragmentation of one region coordinate.
	 *
	 * @param selected the region is processed if at least one chunk is selected; the whole files are rewritten (the
	 *                 original works on whole regions as well)
	 */
	public RegionChanges changesFor(RegionCoord region, ChunkSet selected) throws IOException {
		List<String> problems = new ArrayList<>();
		if (selected.isEmpty()) {
			return new RegionChanges(region, List.of(), 0, List.of(), List.of());
		}
		List<RegionChanges.FileEffect> effects = new ArrayList<>();
		List<FileChange> fileChanges = new ArrayList<>();
		int chunks = 0;
		try (RegionTriple triple = RegionTriple.open(folders, region, limits, problems)) {
			if (!problems.isEmpty()) {
				return new RegionChanges(region, List.of(), 0, List.of(), List.copyOf(problems));
			}
			for (int part = 0; part < 3; part++) {
				if (!triple.exists(part)) {
					continue;
				}
				FileBuilder builder = new FileBuilder(triple.file(part), region, limits);
				for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
					if (!triple.allocated(part, i)) {
						continue;
					}
					ChunkReadResult.Raw raw = ChunkCodec.readRaw(triple.reader(part), i,
							ChangeOperation.describe(triple, part, region, i), problems);
					if (raw != null) {
						builder.raw(i, raw);
					}
				}
				if (!problems.isEmpty() || builder.count() == 0) {
					continue;
				}
				List<FileChange> candidate = new ArrayList<>();
				builder.appendChanges(candidate, external);
				if (compactSize(candidate, builder) < triple.reader(part).fileSize()) {
					fileChanges.addAll(candidate);
					effects.add(new RegionChanges.FileEffect(builder.file(), builder.count(), builder.count(), false));
					if (part == RegionTriple.REGION) {
						chunks = builder.count();
					}
				}
			}
		}
		if (!problems.isEmpty()) {
			return new RegionChanges(region, List.of(), 0, List.of(), List.copyOf(problems));
		}
		return new RegionChanges(region, List.copyOf(effects), chunks, List.copyOf(fileChanges), List.of());
	}

	/** Size of the region file in the candidate changes. */
	private static long compactSize(List<FileChange> changes, FileBuilder builder) {
		for (FileChange change : changes) {
			if (change instanceof FileChange.Write write && write.target().equals(builder.file())) {
				return write.content().length;
			}
		}
		return Long.MAX_VALUE;
	}
}
