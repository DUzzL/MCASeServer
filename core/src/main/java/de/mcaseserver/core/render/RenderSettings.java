package de.mcaseserver.core.render;

/**
 * Settings of the map renderer; the defaults are those of MCA Selector's {@code WorldConfig}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.config.WorldConfig), MIT License.
 *
 * @param renderHeight    highest block y that is drawn ({@value #MIN_RENDER_HEIGHT} to {@value #MAX_RENDER_HEIGHT})
 * @param shade           shade the terrain by the height difference to its neighbours
 * @param shadeWater      shade water by its depth (only has an effect together with {@code shade})
 * @param shadeAltitude   brighten high and darken low terrain (only has an effect together with {@code shade})
 * @param renderCaves     draw the first block below the first overhead cover instead of the surface
 * @param renderLayerOnly draw only the blocks of the layer at {@code renderHeight}; ignored if {@code renderCaves}
 *                        is set
 */
public record RenderSettings(int renderHeight, boolean shade, boolean shadeWater, boolean shadeAltitude,
		boolean renderCaves, boolean renderLayerOnly) {
	public static final int MIN_RENDER_HEIGHT = -64;
	public static final int MAX_RENDER_HEIGHT = 319;
	public static final int DEFAULT_RENDER_HEIGHT = 319;

	public static final RenderSettings DEFAULT = new RenderSettings(DEFAULT_RENDER_HEIGHT, true, true, true, false,
			false);

	public RenderSettings {
		if (renderHeight < MIN_RENDER_HEIGHT || renderHeight > MAX_RENDER_HEIGHT) {
			throw new IllegalArgumentException("renderHeight out of range: " + renderHeight);
		}
	}
}
