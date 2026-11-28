package de.mcaseserver.web.ops;

import de.mcaseserver.core.selection.ChunkSet;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

/**
 * Binary transport form of a selection, sent base64-encoded by the panel.
 *
 * <pre>
 * u8  version (1)
 * u8  flags (bit 0: inverted; other bits must be 0)
 * i32 region count (big endian)
 * per region: i32 x, i32 z, u8 kind (0 = all 1024 chunks, 1 = partial), then for partial 128 bytes:
 *             bit (index &amp; 7) of byte (index &gt;&gt; 3) is chunk index = localX + localZ * 32
 * </pre>
 *
 * Decoding is strict: regions must lie inside the world limits, appear once, and partial sets must be non-empty and
 * not full. Trailing bytes are rejected.
 */
public final class SelectionCodec {
	public static final int VERSION = 1;
	public static final int MAX_REGIONS = 100_000;
	private static final int BITMAP_BYTES = ChunkSet.SIZE / 8;

	/** The input is not a valid encoded selection; the message is a stable error code detail. */
	public static final class InvalidSelection extends Exception {
		private static final long serialVersionUID = 1L;

		public InvalidSelection(String message) {
			super(message);
		}
	}

	private SelectionCodec() {
	}

	public static Selection decode(String base64) throws InvalidSelection {
		if (base64 == null) {
			throw new InvalidSelection("missing");
		}
		byte[] bytes;
		try {
			bytes = Base64.getDecoder().decode(base64);
		} catch (IllegalArgumentException e) {
			throw new InvalidSelection("base64");
		}
		return decode(bytes);
	}

	public static Selection decode(byte[] bytes) throws InvalidSelection {
		ByteBuffer in = ByteBuffer.wrap(bytes);
		try {
			if (Byte.toUnsignedInt(in.get()) != VERSION) {
				throw new InvalidSelection("version");
			}
			int flags = Byte.toUnsignedInt(in.get());
			if ((flags & ~1) != 0) {
				throw new InvalidSelection("flags");
			}
			int count = in.getInt();
			if (count < 0 || count > MAX_REGIONS) {
				throw new InvalidSelection("too_many_regions");
			}
			Selection selection = new Selection();
			Set<RegionCoord> seen = new HashSet<>();
			for (int i = 0; i < count; i++) {
				RegionCoord region = new RegionCoord(in.getInt(), in.getInt());
				if (!region.isInWorld() || !seen.add(region)) {
					throw new InvalidSelection("region");
				}
				int kind = Byte.toUnsignedInt(in.get());
				if (kind == 0) {
					selection.addRegion(region);
				} else if (kind == 1) {
					byte[] bitmap = new byte[BITMAP_BYTES];
					in.get(bitmap);
					int added = 0;
					for (int index = 0; index < ChunkSet.SIZE; index++) {
						if ((bitmap[index >> 3] >> (index & 7) & 1) != 0) {
							selection.addChunk(region.chunk(index));
							added++;
						}
					}
					if (added == 0 || added == ChunkSet.SIZE) {
						throw new InvalidSelection("partial_region");
					}
				} else {
					throw new InvalidSelection("region_kind");
				}
			}
			if (in.hasRemaining()) {
				throw new InvalidSelection("trailing_bytes");
			}
			selection.setInverted((flags & 1) != 0);
			return selection;
		} catch (BufferUnderflowException e) {
			throw new InvalidSelection("truncated");
		}
	}

	/** Encodes a selection (used by tests and for symmetry with the frontend encoder). */
	public static byte[] encode(Selection selection) {
		var regions = selection.storedRegions();
		int size = 6;
		for (RegionCoord region : regions) {
			size += 9 + (selection.storedChunks(region).isFull() ? 0 : BITMAP_BYTES);
		}
		ByteBuffer out = ByteBuffer.allocate(size);
		out.put((byte) VERSION);
		out.put((byte) (selection.isInverted() ? 1 : 0));
		out.putInt(regions.size());
		for (RegionCoord region : regions) {
			ChunkSet set = selection.storedChunks(region);
			out.putInt(region.x());
			out.putInt(region.z());
			if (set.isFull()) {
				out.put((byte) 0);
			} else {
				out.put((byte) 1);
				byte[] bitmap = new byte[BITMAP_BYTES];
				set.forEachIndex(index -> bitmap[index >> 3] |= (byte) (1 << (index & 7)));
				out.put(bitmap);
			}
		}
		return out.array();
	}
}
