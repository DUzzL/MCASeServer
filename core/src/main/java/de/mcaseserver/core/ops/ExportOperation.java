package de.mcaseserver.core.ops;

import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFileWriter;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Copies selected chunks of a world into a ZIP archive laid out like a dimension folder ({@code region/},
 * {@code entities/}, {@code poi/}, oversized chunks as {@code .mcc} next to their region file). Reads only.
 *
 * <p>Chunks are copied as raw compressed streams (never re-encoded). A selected chunk that cannot be read is left out
 * and reported; the export of the other chunks continues. Region files are rebuilt from the selected slots, so a file
 * the server is writing at the same moment can never end up half-copied in the archive.
 */
public final class ExportOperation {
	private static final String[] FOLDER_NAMES = {"region", "entities", "poi"};

	/** Running totals of an export. */
	public static final class Stats {
		private long chunks;
		private long files;
		private long bytes;
		private final List<String> problems = new ArrayList<>();
		private int problemCount;

		public long chunks() {
			return chunks;
		}

		public long files() {
			return files;
		}

		public long bytes() {
			return bytes;
		}

		/** The first problems (at most 50). */
		public List<String> problems() {
			return List.copyOf(problems);
		}

		public int problemCount() {
			return problemCount;
		}

		void problem(String text) {
			problemCount++;
			if (problems.size() < 50) {
				problems.add(text);
			}
		}
	}

	private final RegionFolders folders;
	private final RegionReadLimits limits;

	public ExportOperation(RegionFolders folders, RegionReadLimits limits) {
		this.folders = folders;
		this.limits = limits;
	}

	/** Adds the selected chunks of one region coordinate (all three folders) to the archive. */
	public void exportRegion(RegionCoord region, ChunkSet chunks, ZipOutputStream zip, Stats stats) throws IOException {
		List<Path> all = folders.all();
		for (int f = 0; f < all.size(); f++) {
			Path file = all.get(f).resolve(RegionFormat.regionFileName(region.x(), region.z()));
			if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
				exportFile(region, chunks, file, FOLDER_NAMES[f], f == 0, zip, stats);
			}
		}
	}

	private void exportFile(RegionCoord region, ChunkSet chunks, Path file, String folder, boolean countChunks,
			ZipOutputStream zip, Stats stats) throws IOException {
		RegionFileWriter.Slot[] slots = new RegionFileWriter.Slot[RegionFormat.CHUNKS_PER_REGION];
		int selected = 0;
		try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
			for (int i = 0; i < RegionFormat.CHUNKS_PER_REGION; i++) {
				if (!chunks.get(i) || !reader.header().isAllocated(i)) {
					continue;
				}
				int chunkX = region.x() * 32 + (i & 31);
				int chunkZ = region.z() * 32 + (i >> 5);
				ChunkReadResult raw = reader.readRaw(i);
				if (raw instanceof ChunkReadResult.Raw r && r.compression() != CompressionType.CUSTOM) {
					slots[i] = new RegionFileWriter.Slot(r.compression(), r.data(), r.timestamp());
					selected++;
				} else if (raw instanceof ChunkReadResult.Raw) {
					stats.problem(folder + "/" + file.getFileName() + " chunk " + chunkX + "," + chunkZ
							+ ": benutzerdefinierte Kompression (127), nicht exportiert");
				} else if (raw instanceof ChunkReadResult.Failed failed) {
					stats.problem(folder + "/" + file.getFileName() + " chunk " + chunkX + "," + chunkZ + ": "
							+ failed.problem().kind() + ", nicht exportiert");
				}
			}
		} catch (NoSuchFileException e) {
			return;
		}
		if (selected == 0) {
			return;
		}
		List<String> externalNames = new ArrayList<>();
		List<byte[]> externalData = new ArrayList<>();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		RegionFileWriter.write(slots, out, (index, data) -> {
			externalNames.add(folder + "/" + RegionFormat.externalFileName(region.x() * 32 + (index & 31),
					region.z() * 32 + (index >> 5)));
			externalData.add(data);
		});
		addEntry(zip, folder + "/" + file.getFileName(), out.toByteArray(), stats);
		for (int i = 0; i < externalNames.size(); i++) {
			addEntry(zip, externalNames.get(i), externalData.get(i), stats);
		}
		if (countChunks) {
			stats.chunks += selected;
		}
	}

	private static void addEntry(ZipOutputStream zip, String name, byte[] data, Stats stats) throws IOException {
		ZipEntry entry = new ZipEntry(name);
		zip.putNextEntry(entry);
		zip.write(data);
		zip.closeEntry();
		stats.files++;
		stats.bytes += data.length;
	}
}
