package de.mcaseserver.core.ops;

import de.mcaseserver.core.region.ChunkProblem;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.RegionCoord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

/**
 * The (up to) three files of one region coordinate, opened for reading: chunk data, entities, poi. A part whose file
 * does not exist has no reader; {@link #file} is the path it would have.
 */
final class RegionTriple implements AutoCloseable {
	static final int REGION = 0;
	static final int ENTITIES = 1;
	static final int POI = 2;
	static final String[] NAMES = {"region", "entities", "poi"};

	private final RegionCoord coord;
	private final Path[] files = new Path[3];
	private final Path[] folders = new Path[3];
	private final RegionFileReader[] readers = new RegionFileReader[3];

	private RegionTriple(RegionCoord coord) {
		this.coord = coord;
	}

	/**
	 * Opens the files of a region coordinate. A file with a truncated header is not opened and reported in
	 * {@code problems}.
	 */
	static RegionTriple open(RegionFolders folders, RegionCoord coord, RegionReadLimits limits, List<String> problems)
			throws IOException {
		RegionTriple triple = new RegionTriple(coord);
		List<Path> all = folders.all();
		try {
			for (int part = 0; part < 3; part++) {
				triple.folders[part] = all.get(part);
				triple.files[part] = all.get(part).resolve(RegionFormat.regionFileName(coord.x(), coord.z()));
				if (!Files.isRegularFile(triple.files[part], LinkOption.NOFOLLOW_LINKS)) {
					continue;
				}
				try {
					RegionFileReader reader = RegionFileReader.open(triple.files[part], limits);
					ChunkProblem fileProblem = reader.fileProblem();
					if (fileProblem != null && fileProblem.kind() == ChunkProblem.Kind.HEADER_TRUNCATED) {
						problems.add(triple.files[part].getFileName() + " (" + NAMES[part] + "): "
								+ fileProblem.detail());
						reader.close();
						continue;
					}
					triple.readers[part] = reader;
				} catch (NoSuchFileException e) {
					// removed meanwhile: treated as absent
				}
			}
		} catch (IOException | RuntimeException e) {
			triple.close();
			throw e;
		}
		return triple;
	}

	RegionCoord coord() {
		return coord;
	}

	/** The path of the file of a part (whether or not it exists). */
	Path file(int part) {
		return files[part];
	}

	Path folder(int part) {
		return folders[part];
	}

	boolean exists(int part) {
		return readers[part] != null;
	}

	RegionFileReader reader(int part) {
		return readers[part];
	}

	/** True if the part has an allocated slot at the index. */
	boolean allocated(int part, int index) {
		return readers[part] != null && readers[part].header().isAllocated(index);
	}

	/** True if any part has an allocated slot at the index. */
	boolean anyAllocated(int index) {
		for (int part = 0; part < 3; part++) {
			if (allocated(part, index)) {
				return true;
			}
		}
		return false;
	}

	@Override
	public void close() {
		for (int i = 0; i < readers.length; i++) {
			if (readers[i] != null) {
				try {
					readers[i].close();
				} catch (IOException e) {
					// nothing to recover: the reader only holds a read-only channel
				}
				readers[i] = null;
			}
		}
	}
}
