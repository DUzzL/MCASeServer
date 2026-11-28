package de.mcaseserver.core.render;

import java.util.List;

/**
 * Result of rendering one region.
 *
 * @param size              edge length of the image in pixels (512 at scale 1)
 * @param pixels            ARGB image, row by row; chunks that are absent stay 0 (transparent)
 * @param corruptedChunks   region chunk indices (0 to 1023, {@code z * 32 + x}) that could not be read or drawn and
 *                          show the corrupted marker, ascending
 * @param unsupportedChunks number of chunks with a DataVersion below
 *                          {@link de.mcaseserver.core.version.DataVersions#MIN_RENDER_DATA_VERSION}, drawn in
 *                          {@link RegionRenderer#UNSUPPORTED_VERSION_COLOR}
 */
// The array is handed to the caller without copying, to avoid duplicating up to 1 MiB per region.
@SuppressWarnings("ArrayRecordComponent")
public record RenderResult(int size, int[] pixels, List<Integer> corruptedChunks, int unsupportedChunks) {
	public RenderResult {
		corruptedChunks = List.copyOf(corruptedChunks);
	}
}
