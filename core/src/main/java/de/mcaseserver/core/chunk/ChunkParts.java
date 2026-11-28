package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.version.DataVersions;

/**
 * The three decoded parts of one chunk position (region chunk, entities chunk, point-of-interest chunk) together with
 * the slot properties a field change may alter (compression and header timestamp of each part). Any part may be
 * absent. The roots are edited in place; callers keep a copy of the original to find out what changed.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.io.mca.ChunkData), MIT License.
 */
public final class ChunkParts {

	/** One part: its decoded root and how and when it is stored. */
	public static final class Part {
		private final CompoundTag root;
		private CompressionType compression;
		private int timestamp;

		public Part(CompoundTag root, CompressionType compression, int timestamp) {
			this.root = root;
			this.compression = compression;
			this.timestamp = timestamp;
		}

		/** The decoded root, {@code null} if the part is absent. */
		public CompoundTag root() {
			return root;
		}

		public CompressionType compression() {
			return compression;
		}

		public void setCompression(CompressionType compression) {
			this.compression = compression;
		}

		/** The slot timestamp in epoch seconds. */
		public int timestamp() {
			return timestamp;
		}

		public void setTimestamp(int timestamp) {
			this.timestamp = timestamp;
		}

		public boolean present() {
			return root != null;
		}
	}

	private final Part region;
	private final Part entities;
	private final Part poi;

	public ChunkParts(Part region, Part entities, Part poi) {
		this.region = region != null ? region : new Part(null, CompressionType.ZLIB, 0);
		this.entities = entities != null ? entities : new Part(null, CompressionType.ZLIB, 0);
		this.poi = poi != null ? poi : new Part(null, CompressionType.ZLIB, 0);
	}

	public Part region() {
		return region;
	}

	public Part entities() {
		return entities;
	}

	public Part poi() {
		return poi;
	}

	/** The DataVersion of the region chunk, else of the entities chunk, else of the poi chunk. */
	public int dataVersion() {
		CompoundTag root = region.root();
		if (root == null) {
			root = entities.root();
		}
		if (root == null) {
			root = poi.root();
		}
		return DataVersions.of(root);
	}

	/**
	 * The format of the chunk.
	 *
	 * @throws UnsupportedVersionException if the chunk may not be written
	 */
	public ChunkFormat format() {
		return ChunkFormat.of(dataVersion());
	}
}
