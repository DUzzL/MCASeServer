package de.mcaseserver.core.nbt;

/** NBT tag type ids as stored in binary NBT. */
public enum TagType {
	END(0, 0),
	BYTE(1, 1),
	SHORT(2, 2),
	INT(3, 4),
	LONG(4, 8),
	FLOAT(5, 4),
	DOUBLE(6, 8),
	BYTE_ARRAY(7, 4),
	STRING(8, 2),
	LIST(9, 5),
	COMPOUND(10, 1),
	INT_ARRAY(11, 4),
	LONG_ARRAY(12, 4);

	private static final TagType[] BY_ID = values();

	private final byte id;
	private final int minEncodedSize;

	TagType(int id, int minEncodedSize) {
		this.id = (byte) id;
		this.minEncodedSize = minEncodedSize;
	}

	public byte id() {
		return id;
	}

	/**
	 * Smallest number of payload bytes a value of this type occupies in binary NBT. Used to reject element counts that
	 * cannot fit into the remaining input before any memory is allocated.
	 */
	int minEncodedSize() {
		return minEncodedSize;
	}

	/** Returns the type for an id, or {@code null} if the id is unknown. */
	public static TagType byId(int id) {
		return id >= 0 && id < BY_ID.length ? BY_ID[id] : null;
	}
}
