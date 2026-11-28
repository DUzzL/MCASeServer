package de.mcaseserver.core.render;

import de.mcaseserver.core.version.VersionRegistry;

/**
 * The chunk renderers for DataVersions
 * {@value de.mcaseserver.core.version.DataVersions#MIN_RENDER_DATA_VERSION} and above. Chunks below have no
 * renderer.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.VersionHandler), MIT License.
 */
public final class ChunkRenderers {
	private ChunkRenderers() {
	}

	/**
	 * Creates the registry, keyed like the {@code @MCVersionImplementation} values of the original: 100 (15w32a, also
	 * chunks without DataVersion), 1451 (17w47a), 1466 (18w06a), 2203 (19w36a), 2529 (20w17a), 2694 (21w06a), 2709
	 * (21w15a), 2834 (21w37a), 2844 (21w43a) and 5009 (26.3 snapshot 7).
	 */
	public static VersionRegistry<ChunkRenderer> registry() {
		return VersionRegistry.<ChunkRenderer>builder()
				.register(100, new ChunkRenderer_15w32a())
				.register(1451, new ChunkRenderer_17w47a())
				.register(1466, new ChunkRenderer_18w06a())
				.register(2203, new ChunkRenderer_19w36a())
				.register(2529, new ChunkRenderer_20w17a())
				.register(2694, new ChunkRenderer_21w06a())
				.register(2709, new ChunkRenderer_21w15a())
				.register(2834, new ChunkRenderer_21w37a())
				.register(2844, new ChunkRenderer_21w43a())
				.register(5009, new ChunkRenderer_26_3_snapshot_7())
				.build();
	}
}
