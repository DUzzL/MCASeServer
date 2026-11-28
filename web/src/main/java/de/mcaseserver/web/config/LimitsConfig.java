package de.mcaseserver.web.config;

/**
 * Resource limits.
 *
 * @param tileThreads          rendering threads, 0..64; 0 = automatic (max(1, cores / 4))
 * @param maxConcurrentJobs    1..16
 * @param tileCacheMemoryMb    16..8192
 * @param tileCacheDiskMb      0..1048576 (0 disables the disk cache)
 * @param maxHeapFraction      share of the max heap the panel may use, 0.05..0.8
 * @param pauseAboveMspt       pause background work above this server MSPT, 10..1000
 * @param maxUploadBytes       1 MiB..16 GiB
 * @param maxChunkBytes        decompressed size cap per chunk, 1 MiB..256 MiB
 * @param maxSelectionCsvBytes selection CSV size cap, 64 KiB..256 MiB
 * @param maxExportBytes       size cap of one export archive, 1 MiB..1 TiB
 */
public record LimitsConfig(int tileThreads, int maxConcurrentJobs, int tileCacheMemoryMb, int tileCacheDiskMb,
		double maxHeapFraction, int pauseAboveMspt, long maxUploadBytes, int maxChunkBytes,
		int maxSelectionCsvBytes, long maxExportBytes) {

	public static LimitsConfig defaults() {
		return new LimitsConfig(0, 2, 128, 1024, 0.25, 45, 1073741824L, 33554432, 16777216, 8L << 30);
	}
}
