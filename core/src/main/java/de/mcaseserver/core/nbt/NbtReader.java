package de.mcaseserver.core.nbt;

import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.FloatTag;
import de.mcaseserver.core.nbt.Tag.IntArrayTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.LongArrayTag;
import de.mcaseserver.core.nbt.Tag.LongTag;
import de.mcaseserver.core.nbt.Tag.ShortTag;
import de.mcaseserver.core.nbt.Tag.StringTag;

/**
 * Decoder for big-endian binary NBT (Java Edition) from an in-memory buffer.
 *
 * <p>All input is treated as untrusted. Every length is checked against the remaining input before memory is
 * allocated, nesting and tag count are limited by {@link NbtLimits}, and any violation raises {@link NbtException}.
 * Decoding never throws unchecked exceptions for malformed input.
 */
public final class NbtReader {
	private final byte[] data;
	private final int end;
	private final NbtLimits limits;
	private int pos;
	private long tagCount;

	private NbtReader(byte[] data, int offset, int length, NbtLimits limits) {
		this.data = data;
		this.pos = offset;
		this.end = offset + length;
		this.limits = limits;
	}

	/** Reads a document whose root must be a compound. Trailing bytes after the root are ignored, as in vanilla. */
	public static NamedTag readCompoundRoot(byte[] data, NbtLimits limits) throws NbtException {
		return readCompoundRoot(data, 0, data.length, limits);
	}

	public static NamedTag readCompoundRoot(byte[] data, int offset, int length, NbtLimits limits) throws NbtException {
		if (offset < 0 || length < 0 || offset > data.length - length) {
			throw new IllegalArgumentException("invalid range");
		}
		NbtReader reader = new NbtReader(data, offset, length, limits);
		int typeId = reader.readUnsignedByte();
		if (typeId != TagType.COMPOUND.id()) {
			throw new NbtException("root tag is not a compound (type " + typeId + ")");
		}
		String name = reader.readString();
		Tag root = reader.readPayload(TagType.COMPOUND, 1);
		return new NamedTag(name, root);
	}

	private Tag readPayload(TagType type, int depth) throws NbtException {
		if (++tagCount > limits.maxTags()) {
			throw new NbtException("tag count exceeds limit of " + limits.maxTags());
		}
		return switch (type) {
			case END -> throw new NbtException("unexpected end tag at offset " + pos);
			case BYTE -> new ByteTag((byte) readUnsignedByte());
			case SHORT -> new ShortTag(readShort());
			case INT -> new IntTag(readInt());
			case LONG -> new LongTag(readLong());
			case FLOAT -> new FloatTag(Float.intBitsToFloat(readInt()));
			case DOUBLE -> new DoubleTag(Double.longBitsToDouble(readLong()));
			case BYTE_ARRAY -> readByteArray();
			case STRING -> new StringTag(readString());
			case LIST -> readList(depth);
			case COMPOUND -> readCompound(depth);
			case INT_ARRAY -> readIntArray();
			case LONG_ARRAY -> readLongArray();
		};
	}

	private CompoundTag readCompound(int depth) throws NbtException {
		checkDepth(depth);
		CompoundTag compound = new CompoundTag();
		while (true) {
			int typeId = readUnsignedByte();
			if (typeId == TagType.END.id()) {
				return compound;
			}
			TagType type = typeOf(typeId);
			String key = readString();
			compound.put(key, readPayload(type, depth + 1));
		}
	}

	private ListTag readList(int depth) throws NbtException {
		checkDepth(depth);
		TagType elementType = typeOf(readUnsignedByte());
		int length = readLength();
		if (elementType == TagType.END && length > 0) {
			throw new NbtException("list of end tags with non-zero length at offset " + pos);
		}
		require((long) length * elementType.minEncodedSize());
		// Do not trust the declared length for pre-allocation beyond a small bound.
		ListTag list = new ListTag(elementType, Math.min(length, 1024));
		for (int i = 0; i < length; i++) {
			list.add(readPayload(elementType, depth + 1));
		}
		return list;
	}

	private ByteArrayTag readByteArray() throws NbtException {
		int length = readLength();
		require(length);
		byte[] array = new byte[length];
		System.arraycopy(data, pos, array, 0, length);
		pos += length;
		return new ByteArrayTag(array);
	}

	private IntArrayTag readIntArray() throws NbtException {
		int length = readLength();
		require((long) length * Integer.BYTES);
		int[] array = new int[length];
		for (int i = 0; i < length; i++) {
			array[i] = readInt();
		}
		return new IntArrayTag(array);
	}

	private LongArrayTag readLongArray() throws NbtException {
		int length = readLength();
		require((long) length * Long.BYTES);
		long[] array = new long[length];
		for (int i = 0; i < length; i++) {
			array[i] = readLong();
		}
		return new LongArrayTag(array);
	}

	private void checkDepth(int depth) throws NbtException {
		if (depth > limits.maxDepth()) {
			throw new NbtException("nesting depth exceeds limit of " + limits.maxDepth());
		}
	}

	private static TagType typeOf(int typeId) throws NbtException {
		TagType type = TagType.byId(typeId);
		if (type == null) {
			throw new NbtException("unknown tag type " + typeId);
		}
		return type;
	}

	private int readLength() throws NbtException {
		int length = readInt();
		if (length < 0) {
			throw new NbtException("negative length " + length + " at offset " + (pos - 4));
		}
		return length;
	}

	private void require(long bytes) throws NbtException {
		if (bytes > end - pos) {
			throw new NbtException("unexpected end of data: need " + bytes + " bytes at offset " + pos
					+ ", " + (end - pos) + " available");
		}
	}

	private int readUnsignedByte() throws NbtException {
		require(1);
		return data[pos++] & 0xFF;
	}

	private short readShort() throws NbtException {
		require(2);
		short value = (short) (((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF));
		pos += 2;
		return value;
	}

	private int readInt() throws NbtException {
		require(4);
		int value = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
				| ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
		pos += 4;
		return value;
	}

	private long readLong() throws NbtException {
		long high = readInt() & 0xFFFFFFFFL;
		long low = readInt() & 0xFFFFFFFFL;
		return (high << 32) | low;
	}

	/** Decodes a length-prefixed Modified UTF-8 string (as written by {@link java.io.DataOutput#writeUTF}). */
	private String readString() throws NbtException {
		require(2);
		int length = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
		pos += 2;
		require(length);
		int limit = pos + length;
		char[] chars = new char[length];
		int count = 0;
		while (pos < limit) {
			int a = data[pos] & 0xFF;
			if (a < 0x80) {
				// A raw NUL is not canonical modified UTF-8, but DataInput#readUTF (and thus vanilla) accepts it.
				chars[count++] = (char) a;
				pos++;
			} else if ((a & 0xE0) == 0xC0) {
				if (pos + 1 >= limit) {
					throw new NbtException("truncated UTF-8 sequence at offset " + pos);
				}
				int b = data[pos + 1] & 0xFF;
				if ((b & 0xC0) != 0x80) {
					throw new NbtException("malformed UTF-8 at offset " + pos);
				}
				chars[count++] = (char) (((a & 0x1F) << 6) | (b & 0x3F));
				pos += 2;
			} else if ((a & 0xF0) == 0xE0) {
				if (pos + 2 >= limit) {
					throw new NbtException("truncated UTF-8 sequence at offset " + pos);
				}
				int b = data[pos + 1] & 0xFF;
				int c = data[pos + 2] & 0xFF;
				if ((b & 0xC0) != 0x80 || (c & 0xC0) != 0x80) {
					throw new NbtException("malformed UTF-8 at offset " + pos);
				}
				chars[count++] = (char) (((a & 0x0F) << 12) | ((b & 0x3F) << 6) | (c & 0x3F));
				pos += 3;
			} else {
				throw new NbtException("malformed UTF-8 at offset " + pos);
			}
		}
		return new String(chars, 0, count);
	}
}
