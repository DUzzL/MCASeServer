package de.mcaseserver.core.region;

/**
 * Chunk stream compression ids as stored in the 5-byte chunk header (vanilla {@code RegionFileVersion}). The external
 * flag (+128) is handled separately by {@link RegionFormat#EXTERNAL_FLAG}.
 */
public enum CompressionType {
	GZIP(1),
	ZLIB(2),
	NONE(3),
	LZ4(4),
	/** Third-party custom compression (id 127). Never decoded or re-encoded by MCASeServer. */
	CUSTOM(127);

	private final int id;

	CompressionType(int id) {
		this.id = id;
	}

	public int id() {
		return id;
	}

	/** Returns the type for an id without external flag, or {@code null} if unknown. */
	public static CompressionType byId(int id) {
		for (CompressionType type : values()) {
			if (type.id == id) {
				return type;
			}
		}
		return null;
	}
}
