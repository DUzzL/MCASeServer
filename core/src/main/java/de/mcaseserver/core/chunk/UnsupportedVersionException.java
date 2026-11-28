package de.mcaseserver.core.chunk;

/**
 * A chunk with a DataVersion outside the range that may be written ({@link ChunkFormat#MIN_WRITE_VERSION} to
 * {@link ChunkFormat#MAX_WRITE_VERSION}).
 */
public final class UnsupportedVersionException extends RuntimeException {
	private static final long serialVersionUID = 1L;
	private final int dataVersion;

	public UnsupportedVersionException(int dataVersion) {
		super("DataVersion " + dataVersion + " is outside the writable range " + ChunkFormat.MIN_WRITE_VERSION + " to "
				+ ChunkFormat.MAX_WRITE_VERSION);
		this.dataVersion = dataVersion;
	}

	public int dataVersion() {
		return dataVersion;
	}
}
