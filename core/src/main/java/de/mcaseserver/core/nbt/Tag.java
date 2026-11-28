package de.mcaseserver.core.nbt;

import java.util.Arrays;
import java.util.Objects;

/**
 * NBT tag model. The API is modeled after Querz/NBT (MIT License) so that code ported from MCA Selector maps directly,
 * but the implementation is independent and hardened for untrusted input (see {@link NbtReader}).
 *
 * <p>Scalar and string tags are immutable values. Array tags wrap their array without copying; callers that hand out
 * arrays to untrusted code must copy them. {@link CompoundTag} and {@link ListTag} are mutable containers.
 */
public sealed interface Tag permits Tag.EndTag, Tag.NumberTag, Tag.StringTag, Tag.ByteArrayTag, Tag.IntArrayTag,
		Tag.LongArrayTag, ListTag, CompoundTag {

	TagType type();

	/** Returns a deep copy; immutable tags return themselves. */
	Tag copy();

	/** Marker for the end of a compound. Never stored inside containers. */
	enum EndTag implements Tag {
		INSTANCE;

		@Override
		public TagType type() {
			return TagType.END;
		}

		@Override
		public Tag copy() {
			return this;
		}
	}

	/** Numeric tags. Conversions follow Java narrowing rules, matching vanilla's lenient numeric getters. */
	sealed interface NumberTag extends Tag permits ByteTag, ShortTag, IntTag, LongTag, FloatTag, DoubleTag {
		long asLong();

		double asDouble();

		default int asInt() {
			return (int) asLong();
		}

		default byte asByte() {
			return (byte) asLong();
		}

		@Override
		default Tag copy() {
			return this;
		}
	}

	record ByteTag(byte value) implements NumberTag {
		@Override
		public TagType type() {
			return TagType.BYTE;
		}

		@Override
		public long asLong() {
			return value;
		}

		@Override
		public double asDouble() {
			return value;
		}
	}

	record ShortTag(short value) implements NumberTag {
		@Override
		public TagType type() {
			return TagType.SHORT;
		}

		@Override
		public long asLong() {
			return value;
		}

		@Override
		public double asDouble() {
			return value;
		}
	}

	record IntTag(int value) implements NumberTag {
		@Override
		public TagType type() {
			return TagType.INT;
		}

		@Override
		public long asLong() {
			return value;
		}

		@Override
		public double asDouble() {
			return value;
		}
	}

	record LongTag(long value) implements NumberTag {
		@Override
		public TagType type() {
			return TagType.LONG;
		}

		@Override
		public long asLong() {
			return value;
		}

		@Override
		public double asDouble() {
			return value;
		}
	}

	record FloatTag(float value) implements NumberTag {
		@Override
		public TagType type() {
			return TagType.FLOAT;
		}

		@Override
		public long asLong() {
			return (long) value;
		}

		@Override
		public double asDouble() {
			return value;
		}
	}

	record DoubleTag(double value) implements NumberTag {
		@Override
		public TagType type() {
			return TagType.DOUBLE;
		}

		@Override
		public long asLong() {
			return (long) value;
		}

		@Override
		public double asDouble() {
			return value;
		}
	}

	record StringTag(String value) implements Tag {
		public StringTag {
			Objects.requireNonNull(value, "value");
		}

		@Override
		public TagType type() {
			return TagType.STRING;
		}

		@Override
		public Tag copy() {
			return this;
		}
	}

	final class ByteArrayTag implements Tag {
		private final byte[] value;

		public ByteArrayTag(byte[] value) {
			this.value = Objects.requireNonNull(value, "value");
		}

		/** The backing array (not copied). */
		public byte[] value() {
			return value;
		}

		@Override
		public TagType type() {
			return TagType.BYTE_ARRAY;
		}

		@Override
		public ByteArrayTag copy() {
			return new ByteArrayTag(value.clone());
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof ByteArrayTag other && Arrays.equals(value, other.value);
		}

		@Override
		public int hashCode() {
			return Arrays.hashCode(value);
		}

		@Override
		public String toString() {
			return "ByteArrayTag[length=" + value.length + "]";
		}
	}

	final class IntArrayTag implements Tag {
		private final int[] value;

		public IntArrayTag(int[] value) {
			this.value = Objects.requireNonNull(value, "value");
		}

		/** The backing array (not copied). */
		public int[] value() {
			return value;
		}

		@Override
		public TagType type() {
			return TagType.INT_ARRAY;
		}

		@Override
		public IntArrayTag copy() {
			return new IntArrayTag(value.clone());
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof IntArrayTag other && Arrays.equals(value, other.value);
		}

		@Override
		public int hashCode() {
			return Arrays.hashCode(value);
		}

		@Override
		public String toString() {
			return "IntArrayTag[length=" + value.length + "]";
		}
	}

	final class LongArrayTag implements Tag {
		private final long[] value;

		public LongArrayTag(long[] value) {
			this.value = Objects.requireNonNull(value, "value");
		}

		/** The backing array (not copied). */
		public long[] value() {
			return value;
		}

		@Override
		public TagType type() {
			return TagType.LONG_ARRAY;
		}

		@Override
		public LongArrayTag copy() {
			return new LongArrayTag(value.clone());
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof LongArrayTag other && Arrays.equals(value, other.value);
		}

		@Override
		public int hashCode() {
			return Arrays.hashCode(value);
		}

		@Override
		public String toString() {
			return "LongArrayTag[length=" + value.length + "]";
		}
	}
}
