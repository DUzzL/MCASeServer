package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.ChunkAccessors;
import de.mcaseserver.core.chunk.ChunkData;
import de.mcaseserver.core.selection.RegionCoord;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * Compares a numeric chunk property with a value. The property is selected by the {@linkplain #type() filter type}:
 * {@code DataVersion}, {@code InhabitedTime} (ticks), {@code xPos}, {@code yPos}, {@code zPos}, {@code Timestamp}
 * (region header, epoch seconds), {@code LastUpdate} (ticks), {@code LightPopulated}, {@code #Entities},
 * {@code #ProtoEntities}, {@code #TileEntities} and {@code Border}.
 *
 * <p>A property that is not stored (no DataVersion tag, no {@code yPos} before DataVersion 2844) is never equal to,
 * greater than or smaller than anything, so every comparator fails. Counts and the tick fields default to 0 when
 * missing.
 *
 * <p>{@code xPos} and {@code zPos} are the coordinates of the region slot the chunk was read from, not the NBT tags:
 * a chunk whose tags disagree with its slot (for example in a renamed region file) is judged by where it is. This
 * keeps the region prefilter exact.
 *
 * <p>The {@code Border} value is the number of the eight neighbours of a fully generated chunk that do not exist in
 * the region files (0 to 8); chunks that are not fully generated have the value 9. The filter only makes sense for
 * selecting chunks ({@link #selectionOnly()}).
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.filter.NumberFilter and subclasses), MIT License. Deviations:
 * the status of a chunk counts as full for {@code full} and {@code minecraft:full} (the original only accepts
 * {@code full}, which never matches since 23w12a); {@code Timestamp} prints as {@code Timestamp} (the original printed
 * {@code LastUpdate}); {@code Border} accepts 0 to 8 (the original only 0 to 4).
 *
 * @param type       the property
 * @param comparator how to compare
 * @param value      the value to compare with
 */
public record NumberFilter(FilterType type, Comparator comparator, long value) implements Filter {

	/** Value of the {@code Border} property for chunks that are not fully generated. */
	public static final int BORDER_NOT_FULL = 9;

	public NumberFilter {
		Objects.requireNonNull(type, "type");
		Objects.requireNonNull(comparator, "comparator");
		if (type.format() != FilterType.Format.NUMBER || !type.comparators().contains(comparator)) {
			throw new IllegalArgumentException("comparator " + comparator + " not allowed for filter type " + type);
		}
	}

	@Override
	public boolean matches(Evaluation evaluation) {
		ChunkData data = evaluation.data();
		return switch (type) {
			case X_POS -> comparator.test(data.coord().x(), value);
			case Z_POS -> comparator.test(data.coord().z(), value);
			case TIMESTAMP -> comparator.test(data.timestamp(), value);
			case DATA_VERSION -> {
				OptionalInt version = ChunkAccessors.storedDataVersion(data);
				yield version.isPresent() && comparator.test(version.getAsInt(), value);
			}
			case Y_POS -> {
				OptionalInt y = evaluation.accessor().yPos(data);
				yield y.isPresent() && comparator.test(y.getAsInt(), value);
			}
			case INHABITED_TIME -> comparator.test(evaluation.accessor().inhabitedTime(data), value);
			case LAST_UPDATE -> comparator.test(evaluation.accessor().lastUpdate(data), value);
			case LIGHT_POPULATED -> comparator.test(evaluation.accessor().lightPopulated(data), value);
			case ENTITY_AMOUNT -> comparator.test(evaluation.accessor().entityCount(data), value);
			case PROTO_ENTITY_AMOUNT -> comparator.test(evaluation.accessor().protoEntityCount(data), value);
			case TILE_ENTITY_AMOUNT -> comparator.test(evaluation.accessor().blockEntityCount(data), value);
			case BORDER -> comparator.test(border(evaluation), value);
			default -> throw new IllegalStateException("not a number filter: " + type);
		};
	}

	private static int border(Evaluation evaluation) {
		ChunkData data = evaluation.data();
		if (data.region() == null) {
			return BORDER_NOT_FULL;
		}
		String status = evaluation.accessor().status(data);
		if (status == null || !(status.equals("full") || status.equals("minecraft:full"))) {
			return BORDER_NOT_FULL;
		}
		int x = data.coord().x();
		int z = data.coord().z();
		int missing = 0;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if ((dx != 0 || dz != 0) && !data.chunkGenerated(x + dx, z + dz)) {
					missing++;
				}
			}
		}
		return missing;
	}

	@Override
	public RegionMatch matchRegion(RegionCoord region, FilterContext context) {
		long first = switch (type) {
			case X_POS -> (long) region.x() * 32;
			case Z_POS -> (long) region.z() * 32;
			default -> Long.MIN_VALUE;
		};
		if (first == Long.MIN_VALUE) {
			return RegionMatch.PARTIAL;
		}
		int count = 0;
		for (int i = 0; i < 32; i++) {
			if (comparator.test(first + i, value)) {
				count++;
			}
		}
		return count == 0 ? RegionMatch.NONE : count == 32 ? RegionMatch.FULL : RegionMatch.PARTIAL;
	}

	@Override
	public boolean selectionOnly() {
		return type == FilterType.BORDER;
	}

	@Override
	public String toString() {
		return type.queryName() + " " + comparator.query() + " " + value;
	}
}
