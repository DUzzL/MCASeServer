package de.mcaseserver.core.ops;

import de.mcaseserver.core.region.ChunkProblem;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.txn.FileChange;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deletes chunks. Ported in spirit from MCA Selector ({@code net.querz.mcaselector.io.job.DeleteSelectionJob},
 * {@code MCAFile.deleteChunks/deFragment}), MIT License, with these differences:
 * <ul>
 *   <li>Kept chunks are copied as raw compressed streams and verified byte for byte; nothing is re-encoded.</li>
 *   <li>External {@code .mcc} files of deleted chunks are deleted, those of kept chunks are carried over.</li>
 *   <li>A region file with an unreadable slot that is <em>not</em> being deleted is not rewritten (the original would
 *       silently drop such chunks); the operation reports it instead.</li>
 *   <li>The three files of a region coordinate (region, entities, poi) form one atomic change set.</li>
 * </ul>
 */
public final class DeleteOperation {
	private static final Pattern MCC_NAME = Pattern.compile("^c\\.(-?\\d{1,8})\\.(-?\\d{1,8})\\.mcc$");

	private final RegionFolders folders;
	private final RegionReadLimits limits;
	private final Map<Path, Map<Long, Path>> externalFiles = new HashMap<>();

	public DeleteOperation(RegionFolders folders, RegionReadLimits limits) {
		this.folders = folders;
		this.limits = limits;
	}

	/**
	 * Computes the changes that delete the selected chunks of one region coordinate. Reads files but never writes.
	 *
	 * @param delete chunks to delete (index = (x & 31) + (z & 31) * 32)
	 */
	public RegionChanges changesFor(RegionCoord region, ChunkSet delete) throws IOException {
		List<RegionChanges.FileEffect> effects = new ArrayList<>();
		List<FileChange> changes = new ArrayList<>();
		List<String> problems = new ArrayList<>();
		for (Path folder : folders.all()) {
			Path file = folder.resolve(RegionFormat.regionFileName(region.x(), region.z()));
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
				continue;
			}
			planFile(region, delete, folder, file, effects, changes, problems);
		}
		if (!problems.isEmpty()) {
			changes.clear();
		}
		effects.sort((a, b) -> Integer.compare(order(a.file()), order(b.file())));
		int chunksDeleted = effects.stream().filter(e -> e.file().getParent().equals(folders.region()))
				.mapToInt(RegionChanges.FileEffect::chunksAffected).sum();
		return new RegionChanges(region, List.copyOf(effects), chunksDeleted, List.copyOf(changes),
				List.copyOf(problems));
	}

	private int order(Path file) {
		Path parent = file.getParent();
		return parent.equals(folders.region()) ? 0 : parent.equals(folders.entities()) ? 1 : 2;
	}

	private void planFile(RegionCoord region, ChunkSet delete, Path folder, Path file, List<RegionChanges.FileEffect> effects,
			List<FileChange> changes, List<String> problems) throws IOException {
		Map<Long, Path> mcc = externalFiles(folder);
		try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
			if (reader.fileProblem() != null && reader.fileProblem().kind() == ChunkProblem.Kind.HEADER_TRUNCATED) {
				problems.add(file.getFileName() + ": " + reader.fileProblem().detail());
				return;
			}
			RegionFileWriter.Slot[] slots = new RegionFileWriter.Slot[RegionFormat.CHUNKS_PER_REGION];
			ChunkReadResult.Raw[] expected = new ChunkReadResult.Raw[RegionFormat.CHUNKS_PER_REGION];
			int before = 0;
			int deleted = 0;
			int kept = 0;
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				if (!reader.header().isAllocated(i)) {
					continue;
				}
				before++;
				int chunkX = region.x() * 32 + (i & 31);
				int chunkZ = region.z() * 32 + (i >> 5);
				if (delete.get(i)) {
					deleted++;
					Path external = mcc.get(key(chunkX, chunkZ));
					if (external != null) {
						changes.add(new FileChange.Delete(external));
					}
					continue;
				}
				ChunkReadResult raw = reader.readRaw(i);
				if (raw instanceof ChunkReadResult.Raw r && r.compression() == CompressionType.CUSTOM) {
					problems.add(file.getFileName() + " chunk " + chunkX + "," + chunkZ
							+ ": benutzerdefinierte Kompression (127) kann nicht übernommen werden");
				} else if (raw instanceof ChunkReadResult.Raw r) {
					slots[i] = new RegionFileWriter.Slot(r.compression(), r.data(), r.timestamp());
					expected[i] = r;
					kept++;
				} else if (raw instanceof ChunkReadResult.Failed f) {
					problems.add(file.getFileName() + " chunk " + chunkX + "," + chunkZ + ": " + f.problem().kind()
							+ " (beschädigter Chunk, der nicht gelöscht werden soll)");
				}
			}
			if (deleted == 0) {
				return;
			}
			effects.add(new RegionChanges.FileEffect(file, before, deleted, kept == 0));
			if (kept == 0) {
				changes.add(new FileChange.Delete(file));
				// Orphaned external files of this region (e.g. left behind by other tools) go too.
				for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
					Path external = mcc.get(key(region.x() * 32 + (i & 31), region.z() * 32 + (i >> 5)));
					if (external != null && changes.stream().noneMatch(c -> c.target().equals(external))) {
						changes.add(new FileChange.Delete(external));
					}
				}
				return;
			}
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			RegionFileWriter.write(slots, out, (index, data) -> {
				Path target = folder.resolve(RegionFormat.externalFileName(region.x() * 32 + (index & 31),
						region.z() * 32 + (index >> 5)));
				changes.add(new FileChange.Write(target, data, FileChange.Verifier.NONE));
			});
			changes.add(new FileChange.Write(file, out.toByteArray(), written -> verifyKept(written, region, expected)));
		} catch (NoSuchFileException e) {
			// Removed meanwhile: nothing to delete.
		}
	}

	/** Every kept slot must be byte-identical (compression, stream, timestamp); every other slot must be empty. */
	private void verifyKept(Path written, RegionCoord region, ChunkReadResult.Raw[] expected) throws IOException {
		try (RegionFileReader reader = RegionFileReader.openAs(written, region.x(), region.z(), limits)) {
			if (!reader.headerProblems().isEmpty() || reader.fileProblem() != null) {
				throw new IOException("written region has header problems");
			}
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				ChunkReadResult actual = reader.readRaw(i);
				ChunkReadResult.Raw want = expected[i];
				if (want == null) {
					if (!(actual instanceof ChunkReadResult.Absent)) {
						throw new IOException("slot " + i + " should be empty");
					}
					continue;
				}
				if (!(actual instanceof ChunkReadResult.Raw got) || got.compression() != want.compression()
						|| got.external() != want.external() || got.timestamp() != want.timestamp()
						|| !Arrays.equals(got.data(), want.data())) {
					throw new IOException("slot " + i + " differs after rewrite");
				}
			}
		}
	}

	private Map<Long, Path> externalFiles(Path folder) throws IOException {
		Map<Long, Path> cached = externalFiles.get(folder);
		if (cached != null) {
			return cached;
		}
		Map<Long, Path> map = new HashMap<>();
		if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
			try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, "c.*.mcc")) {
				for (Path file : stream) {
					Matcher m = MCC_NAME.matcher(file.getFileName().toString());
					if (m.matches() && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
						map.put(key(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))), file);
					}
				}
			}
		}
		externalFiles.put(folder, map);
		return map;
	}

	private static long key(int chunkX, int chunkZ) {
		return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
	}
}
