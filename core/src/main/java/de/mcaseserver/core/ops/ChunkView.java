package de.mcaseserver.core.ops;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.ChunkProblem;
import de.mcaseserver.core.region.ChunkReadResult;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.region.RegionFileReader;
import de.mcaseserver.core.region.RegionFormat;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The three parts of one chunk (chunk data, entities, poi) as the chunk editor loads them, each with the hash that
 * {@link ChunkEditOperation} later compares to detect concurrent changes.
 *
 * @param chunk    the chunk
 * @param region   chunk data part
 * @param entities entities part
 * @param poi      points-of-interest part
 */
public record ChunkView(ChunkCoord chunk, Part region, Part entities, Part poi) {

	/**
	 * One part of a chunk.
	 *
	 * @param exists      the slot exists (also if it cannot be decoded)
	 * @param hash        {@link ChunkEditOperation#ABSENT} if the slot does not exist, else the hash of its stored
	 *                    stream ({@link ChunkEditOperation#partHash}), or a marker starting with {@code unreadable:} if
	 *                    even the stream cannot be read
	 * @param compression compression of the stored stream; {@code null} if absent or the stream cannot be read
	 * @param external    the stream is stored in an external {@code .mcc} file
	 * @param timestamp   slot timestamp (epoch seconds), 0 if absent
	 * @param root        decoded root compound; {@code null} if absent or not decodable
	 * @param problem     why an existing slot could not be decoded; {@code null} otherwise
	 */
	public record Part(boolean exists, String hash, CompressionType compression, boolean external, int timestamp,
			CompoundTag root, String problem) {
		static Part absent() {
			return new Part(false, ChunkEditOperation.ABSENT, null, false, 0, null, null);
		}
	}

	/**
	 * Reads the three parts of a chunk. Corrupt data never throws; it is reported in {@link Part#problem()}.
	 *
	 * @throws IOException only for unexpected I/O errors
	 */
	public static ChunkView load(RegionFolders folders, ChunkCoord chunk, RegionReadLimits limits) throws IOException {
		Objects.requireNonNull(folders, "folders");
		Objects.requireNonNull(chunk, "chunk");
		Objects.requireNonNull(limits, "limits");
		List<Path> all = folders.all();
		return new ChunkView(chunk, loadPart(all.get(0), chunk, limits), loadPart(all.get(1), chunk, limits),
				loadPart(all.get(2), chunk, limits));
	}

	private static Part loadPart(Path folder, ChunkCoord chunk, RegionReadLimits limits) throws IOException {
		Path file = folder.resolve(RegionFormat.regionFileName(chunk.region().x(), chunk.region().z()));
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			return Part.absent();
		}
		int index = chunk.index();
		try (RegionFileReader reader = RegionFileReader.open(file, limits)) {
			ChunkProblem fileProblem = reader.fileProblem();
			if (fileProblem != null && fileProblem.kind() == ChunkProblem.Kind.HEADER_TRUNCATED) {
				return new Part(false, ChunkEditOperation.ABSENT, null, false, 0, null,
						"Regionsdatei ist beschädigt: " + fileProblem.detail());
			}
			if (!reader.header().isAllocated(index)) {
				return Part.absent();
			}
			ChunkReadResult raw = reader.readRaw(index);
			String hash = ChunkEditOperation.hashOf(raw);
			int timestamp = reader.header().timestamp(index);
			if (raw instanceof ChunkReadResult.Failed failed) {
				return new Part(true, hash, null, false, timestamp, null,
						failed.problem().kind() + " (" + failed.problem().detail() + ")");
			}
			if (!(raw instanceof ChunkReadResult.Raw stream)) {
				return Part.absent();
			}
			if (stream.compression() == CompressionType.CUSTOM) {
				return new Part(true, hash, stream.compression(), stream.external(), stream.timestamp(), null,
						"benutzerdefinierte Kompression (127) kann nicht gelesen werden");
			}
			List<String> problems = new ArrayList<>(1);
			CompoundTag root = ChunkCodec.decode(stream, limits, "Slot", problems);
			return new Part(true, hash, stream.compression(), stream.external(), stream.timestamp(), root,
					problems.isEmpty() ? null : problems.getFirst());
		} catch (NoSuchFileException e) {
			// Removed meanwhile: the part is gone.
			return Part.absent();
		}
	}
}
