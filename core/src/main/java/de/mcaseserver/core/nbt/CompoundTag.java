package de.mcaseserver.core.nbt;

import de.mcaseserver.core.nbt.Tag.ByteArrayTag;
import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.FloatTag;
import de.mcaseserver.core.nbt.Tag.IntArrayTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.LongArrayTag;
import de.mcaseserver.core.nbt.Tag.LongTag;
import de.mcaseserver.core.nbt.Tag.NumberTag;
import de.mcaseserver.core.nbt.Tag.ShortTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Mutable NBT compound. Keeps insertion order so that unmodified data round-trips byte-identically.
 *
 * <p>Typed getters are lenient: they return {@code null} (objects) or the given default (primitives) when the key is
 * missing or holds a different type. Numeric getters accept any numeric tag, like vanilla Minecraft.
 */
public final class CompoundTag implements Tag {
	private final LinkedHashMap<String, Tag> entries;

	public CompoundTag() {
		this.entries = new LinkedHashMap<>();
	}

	@Override
	public TagType type() {
		return TagType.COMPOUND;
	}

	public int size() {
		return entries.size();
	}

	public boolean isEmpty() {
		return entries.isEmpty();
	}

	public boolean containsKey(String key) {
		return entries.containsKey(key);
	}

	/** True if the key exists and holds a tag of the given type. */
	public boolean contains(String key, TagType type) {
		Tag tag = entries.get(key);
		return tag != null && tag.type() == type;
	}

	public Tag get(String key) {
		return entries.get(key);
	}

	public Set<String> keySet() {
		return Collections.unmodifiableSet(entries.keySet());
	}

	public Set<Map.Entry<String, Tag>> entrySet() {
		return Collections.unmodifiableSet(entries.entrySet());
	}

	/** Stores a tag and returns the previous one. End tags cannot be stored. */
	public Tag put(String key, Tag tag) {
		Objects.requireNonNull(key, "key");
		Objects.requireNonNull(tag, "tag");
		if (tag.type() == TagType.END) {
			throw new IllegalArgumentException("end tag cannot be stored in a compound");
		}
		return entries.put(key, tag);
	}

	public Tag remove(String key) {
		return entries.remove(key);
	}

	public void clear() {
		entries.clear();
	}

	public CompoundTag getCompound(String key) {
		return entries.get(key) instanceof CompoundTag c ? c : null;
	}

	public ListTag getList(String key) {
		return entries.get(key) instanceof ListTag l ? l : null;
	}

	public String getString(String key) {
		return entries.get(key) instanceof StringTag s ? s.value() : null;
	}

	public String getString(String key, String defaultValue) {
		String value = getString(key);
		return value != null ? value : defaultValue;
	}

	public NumberTag getNumber(String key) {
		return entries.get(key) instanceof NumberTag n ? n : null;
	}

	public byte getByte(String key, byte defaultValue) {
		NumberTag n = getNumber(key);
		return n != null ? n.asByte() : defaultValue;
	}

	public int getInt(String key, int defaultValue) {
		NumberTag n = getNumber(key);
		return n != null ? n.asInt() : defaultValue;
	}

	public long getLong(String key, long defaultValue) {
		NumberTag n = getNumber(key);
		return n != null ? n.asLong() : defaultValue;
	}

	public double getDouble(String key, double defaultValue) {
		NumberTag n = getNumber(key);
		return n != null ? n.asDouble() : defaultValue;
	}

	/** Backing array or {@code null}. */
	public byte[] getByteArray(String key) {
		return entries.get(key) instanceof ByteArrayTag a ? a.value() : null;
	}

	/** Backing array or {@code null}. */
	public int[] getIntArray(String key) {
		return entries.get(key) instanceof IntArrayTag a ? a.value() : null;
	}

	/** Backing array or {@code null}. */
	public long[] getLongArray(String key) {
		return entries.get(key) instanceof LongArrayTag a ? a.value() : null;
	}

	public void putByte(String key, byte value) {
		put(key, new ByteTag(value));
	}

	public void putShort(String key, short value) {
		put(key, new ShortTag(value));
	}

	public void putInt(String key, int value) {
		put(key, new IntTag(value));
	}

	public void putLong(String key, long value) {
		put(key, new LongTag(value));
	}

	public void putFloat(String key, float value) {
		put(key, new FloatTag(value));
	}

	public void putDouble(String key, double value) {
		put(key, new DoubleTag(value));
	}

	public void putString(String key, String value) {
		put(key, new StringTag(value));
	}

	public void putByteArray(String key, byte[] value) {
		put(key, new ByteArrayTag(value));
	}

	public void putIntArray(String key, int[] value) {
		put(key, new IntArrayTag(value));
	}

	public void putLongArray(String key, long[] value) {
		put(key, new LongArrayTag(value));
	}

	@Override
	public CompoundTag copy() {
		CompoundTag copy = new CompoundTag();
		for (Map.Entry<String, Tag> e : entries.entrySet()) {
			copy.entries.put(e.getKey(), e.getValue().copy());
		}
		return copy;
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof CompoundTag other && entries.equals(other.entries);
	}

	@Override
	public int hashCode() {
		return entries.hashCode();
	}

	@Override
	public String toString() {
		return "CompoundTag[size=" + entries.size() + "]";
	}
}
