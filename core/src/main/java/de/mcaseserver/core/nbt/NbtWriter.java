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
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Map;

/** Encoder for big-endian binary NBT (Java Edition). Enforces the same depth limit as the reader. */
public final class NbtWriter {
	private final DataOutputStream out;
	private final int maxDepth;

	private NbtWriter(OutputStream out, int maxDepth) {
		this.out = new DataOutputStream(out);
		this.maxDepth = maxDepth;
	}

	public static void write(NamedTag root, OutputStream out, NbtLimits limits) throws IOException {
		NbtWriter writer = new NbtWriter(out, limits.maxDepth());
		writer.out.writeByte(root.tag().type().id());
		writer.writeString(root.name());
		writer.writePayload(root.tag(), 1);
		writer.out.flush();
	}

	public static byte[] toBytes(NamedTag root, NbtLimits limits) {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		try {
			write(root, buffer, limits);
		} catch (IOException e) {
			// With an in-memory stream only limit violations (NbtException: depth, string length) can occur.
			throw new UncheckedIOException(e);
		}
		return buffer.toByteArray();
	}

	private void writePayload(Tag tag, int depth) throws IOException {
		switch (tag) {
			case Tag.EndTag end -> throw new NbtException("end tag cannot be written as a value");
			case ByteTag t -> out.writeByte(t.value());
			case ShortTag t -> out.writeShort(t.value());
			case IntTag t -> out.writeInt(t.value());
			case LongTag t -> out.writeLong(t.value());
			// Raw bits keep non-canonical NaN payloads, so unmodified data round-trips byte-identically.
			case FloatTag t -> out.writeInt(Float.floatToRawIntBits(t.value()));
			case DoubleTag t -> out.writeLong(Double.doubleToRawLongBits(t.value()));
			case StringTag t -> writeString(t.value());
			case ByteArrayTag t -> {
				out.writeInt(t.value().length);
				out.write(t.value());
			}
			case IntArrayTag t -> {
				out.writeInt(t.value().length);
				for (int v : t.value()) {
					out.writeInt(v);
				}
			}
			case LongArrayTag t -> {
				out.writeInt(t.value().length);
				for (long v : t.value()) {
					out.writeLong(v);
				}
			}
			case ListTag list -> {
				checkDepth(depth);
				out.writeByte(list.isEmpty() ? list.elementType().id() : list.get(0).type().id());
				out.writeInt(list.size());
				for (Tag element : list.elements()) {
					writePayload(element, depth + 1);
				}
			}
			case CompoundTag compound -> {
				checkDepth(depth);
				for (Map.Entry<String, Tag> e : compound.entrySet()) {
					out.writeByte(e.getValue().type().id());
					writeString(e.getKey());
					writePayload(e.getValue(), depth + 1);
				}
				out.writeByte(TagType.END.id());
			}
		}
	}

	private void writeString(String value) throws IOException {
		try {
			out.writeUTF(value);
		} catch (java.io.UTFDataFormatException e) {
			throw new NbtException("string too long for NBT (more than 65535 encoded bytes)");
		}
	}

	private void checkDepth(int depth) throws NbtException {
		if (depth > maxDepth) {
			throw new NbtException("nesting depth exceeds limit of " + maxDepth);
		}
	}
}
