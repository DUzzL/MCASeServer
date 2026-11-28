package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.CompressionType;
import de.mcaseserver.core.selection.ChunkCoord;
import java.util.List;
import java.util.Objects;
import java.util.function.BiPredicate;

/**
 * Eager {@link ChunkData} over already decoded roots. Useful for evaluating a filter against a single chunk and for
 * tests.
 */
public final class SimpleChunkData implements ChunkData {
	private final ChunkCoord coord;
	private final int timestamp;
	private final CompoundTag region;
	private final CompoundTag entities;
	private final CompoundTag poi;
	private final List<StoredCompression> compressions;
	private final BiPredicate<Integer, Integer> generated;

	private SimpleChunkData(Builder b) {
		this.coord = b.coord;
		this.timestamp = b.timestamp;
		this.region = b.region;
		this.entities = b.entities;
		this.poi = b.poi;
		this.compressions = List.copyOf(b.compressions);
		this.generated = b.generated;
	}

	public static Builder at(ChunkCoord coord) {
		return new Builder(Objects.requireNonNull(coord, "coord"));
	}

	public static Builder at(int chunkX, int chunkZ) {
		return new Builder(new ChunkCoord(chunkX, chunkZ));
	}

	@Override
	public ChunkCoord coord() {
		return coord;
	}

	@Override
	public int timestamp() {
		return timestamp;
	}

	@Override
	public List<StoredCompression> storedCompressions() {
		return compressions;
	}

	@Override
	public CompoundTag region() {
		return region;
	}

	@Override
	public CompoundTag entities() {
		return entities;
	}

	@Override
	public CompoundTag poi() {
		return poi;
	}

	@Override
	public boolean chunkGenerated(int chunkX, int chunkZ) {
		return generated.test(chunkX, chunkZ);
	}

	/** Collects the parts of a {@link SimpleChunkData}. */
	public static final class Builder {
		private final ChunkCoord coord;
		private int timestamp;
		private CompoundTag region;
		private CompoundTag entities;
		private CompoundTag poi;
		private final java.util.ArrayList<StoredCompression> compressions = new java.util.ArrayList<>();
		private BiPredicate<Integer, Integer> generated = (x, z) -> false;

		private Builder(ChunkCoord coord) {
			this.coord = coord;
		}

		public Builder timestamp(int timestamp) {
			this.timestamp = timestamp;
			return this;
		}

		/** Sets the region chunk and records it as stored with the given compression. */
		public Builder region(CompoundTag region, CompressionType compression) {
			this.region = region;
			this.compressions.add(new StoredCompression(compression, false));
			return this;
		}

		/** Sets the region chunk without recording a compression. */
		public Builder region(CompoundTag region) {
			this.region = region;
			return this;
		}

		public Builder entities(CompoundTag entities) {
			this.entities = entities;
			return this;
		}

		public Builder poi(CompoundTag poi) {
			this.poi = poi;
			return this;
		}

		public Builder compression(CompressionType type, boolean external) {
			this.compressions.add(new StoredCompression(type, external));
			return this;
		}

		/** Defines which absolute chunk positions count as generated (default: none). */
		public Builder generated(BiPredicate<Integer, Integer> generated) {
			this.generated = Objects.requireNonNull(generated, "generated");
			return this;
		}

		public SimpleChunkData build() {
			return new SimpleChunkData(this);
		}
	}
}
