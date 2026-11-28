package de.mcaseserver.core.nbt;

import static org.junit.jupiter.api.Assertions.assertThrows;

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
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.function.Executable;

/** Shared helpers for NBT tests: byte builders, deterministic random tree generation and byte mutation. */
final class NbtTestSupport {
	static final NbtLimits DEFAULT = NbtLimits.DEFAULT;

	private static final TagType[] LEAF_TYPES = {
		TagType.BYTE, TagType.SHORT, TagType.INT, TagType.LONG, TagType.FLOAT, TagType.DOUBLE, TagType.BYTE_ARRAY,
		TagType.STRING, TagType.INT_ARRAY, TagType.LONG_ARRAY
	};

	private static final int[] INTERESTING_BYTES = {
		0, 1, 7, 8, 9, 10, 11, 12, 13, 0x7f, 0x80, 0xbf, 0xc0, 0xe0, 0xf0, 0xff
	};
	private static final int[] INTERESTING_INTS = {
		Integer.MAX_VALUE, -1, Integer.MIN_VALUE, 0x10000, 0x00ffffff, 0x40000000
	};

	private NbtTestSupport() {
	}

	@FunctionalInterface
	interface IoWriter {
		void write(DataOutputStream out) throws IOException;
	}

	/** Builds a byte array with a {@link DataOutputStream} (independent encoder for interop checks). */
	static byte[] bytes(IoWriter writer) {
		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		DataOutputStream out = new DataOutputStream(buffer);
		try {
			writer.write(out);
			out.flush();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return buffer.toByteArray();
	}

	/** Compound root with an empty name; the body must write the entries and the closing END byte. */
	static byte[] rootDoc(IoWriter body) {
		return bytes(out -> {
			out.writeByte(TagType.COMPOUND.id());
			out.writeUTF("");
			body.write(out);
		});
	}

	static NamedTag read(byte[] data) throws NbtException {
		return NbtReader.readCompoundRoot(data, DEFAULT);
	}

	static void assertMalformed(byte[] data, String message) {
		assertMalformed(data, DEFAULT, message);
	}

	static void assertMalformed(byte[] data, NbtLimits limits, String message) {
		assertThrows(NbtException.class, () -> NbtReader.readCompoundRoot(data, limits), message);
	}

	/**
	 * Runs the body on a thread with a large stack. Used for inputs far deeper than the NbtLimits maximum (512), which are
	 * rejected by the limit but must not depend on the stack size of the test runner.
	 */
	static void onLargeStack(Executable body) throws Throwable {
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread thread = new Thread(null, () -> {
			try {
				body.execute();
			} catch (Throwable t) {
				failure.set(t);
			}
		}, "nbt-large-stack", 128L * 1024 * 1024);
		thread.start();
		thread.join();
		if (failure.get() != null) {
			throw failure.get();
		}
	}

	static byte[] encode(NamedTag root) {
		return NbtWriter.toBytes(root, DEFAULT);
	}

	// ---- document builders -------------------------------------------------------------------------------------

	/** Root compound chain with {@code depth} nested compounds in total (root is depth 1). */
	static byte[] nestedCompoundDoc(int depth) {
		return bytes(out -> {
			out.writeByte(10);
			out.writeUTF("");
			for (int i = 1; i < depth; i++) {
				out.writeByte(10);
				out.writeUTF("c");
			}
			for (int i = 0; i < depth; i++) {
				out.writeByte(0);
			}
		});
	}

	/** Root compound holding a chain of {@code lists} nested lists; innermost list is at depth lists + 1. */
	static byte[] nestedListDoc(int lists) {
		return bytes(out -> {
			out.writeByte(10);
			out.writeUTF("");
			out.writeByte(9);
			out.writeUTF("l");
			for (int i = 1; i < lists; i++) {
				out.writeByte(9);
				out.writeInt(1);
			}
			out.writeByte(0);
			out.writeInt(0);
			out.writeByte(0);
		});
	}

	/** Alternating compound / list-of-compound chain; innermost compound is at depth 1 + 2 * pairs. */
	static byte[] mixedNestedDoc(int pairs) {
		return bytes(out -> {
			out.writeByte(10);
			out.writeUTF("");
			for (int i = 0; i < pairs; i++) {
				out.writeByte(9);
				out.writeUTF("l");
				out.writeByte(10);
				out.writeInt(1);
			}
			for (int i = 0; i <= pairs; i++) {
				out.writeByte(0);
			}
		});
	}

	static CompoundTag nestedCompounds(int depth) {
		CompoundTag root = new CompoundTag();
		CompoundTag current = root;
		for (int i = 1; i < depth; i++) {
			CompoundTag next = new CompoundTag();
			current.put("c", next);
			current = next;
		}
		return root;
	}

	/** Root compound holding a chain of {@code lists} nested lists. */
	static CompoundTag nestedLists(int lists) {
		CompoundTag root = new CompoundTag();
		ListTag current = new ListTag();
		root.put("l", current);
		for (int i = 1; i < lists; i++) {
			ListTag next = new ListTag();
			current.add(next);
			current = next;
		}
		return root;
	}

	// ---- random trees ------------------------------------------------------------------------------------------

	static NamedTag randomRoot(Random r, int maxDepth) {
		return new NamedTag(randomString(r), randomCompound(r, 1, maxDepth));
	}

	static String randomString(Random r) {
		return switch (r.nextInt(9)) {
			case 0 -> "";
			case 1 -> randomAscii(r, 1 + r.nextInt(12));
			case 2 -> "äöüß€日本語";
			case 3 -> "a\0b\0\0";
			case 4 -> "\0";
			case 5 -> "emoji 😀🚀 🧑‍🚀 end";
			case 6 -> {
				// Arbitrary UTF-16 code units, including unpaired surrogates.
				StringBuilder sb = new StringBuilder();
				int n = r.nextInt(12);
				for (int i = 0; i < n; i++) {
					sb.append((char) r.nextInt(0x10000));
				}
				yield sb.toString();
			}
			case 7 -> randomAscii(r, 300 + r.nextInt(2700));
			default -> randomAscii(r, r.nextInt(4)) + "😀" + randomAscii(r, r.nextInt(4))
					+ "\0\u0080߿ࠀ";
		};
	}

	private static String randomAscii(Random r, int length) {
		StringBuilder sb = new StringBuilder(length);
		for (int i = 0; i < length; i++) {
			sb.append((char) (0x20 + r.nextInt(0x5f)));
		}
		return sb.toString();
	}

	static CompoundTag randomCompound(Random r, int depth, int maxDepth) {
		CompoundTag compound = new CompoundTag();
		int n = r.nextInt(7);
		for (int i = 0; i < n; i++) {
			compound.put(randomString(r), randomTag(r, randomChildType(r, depth + 1, maxDepth), depth + 1, maxDepth));
		}
		return compound;
	}

	static ListTag randomList(Random r, int depth, int maxDepth) {
		if (r.nextInt(10) == 0) {
			return new ListTag();
		}
		TagType elementType = randomChildType(r, depth + 1, maxDepth);
		int length = r.nextInt(5);
		ListTag list = new ListTag(elementType, length);
		for (int i = 0; i < length; i++) {
			list.add(randomTag(r, elementType, depth + 1, maxDepth));
		}
		return list;
	}

	private static TagType randomChildType(Random r, int childDepth, int maxDepth) {
		if (childDepth <= maxDepth && r.nextInt(100) < 35) {
			return r.nextBoolean() ? TagType.COMPOUND : TagType.LIST;
		}
		return LEAF_TYPES[r.nextInt(LEAF_TYPES.length)];
	}

	static Tag randomTag(Random r, TagType type, int depth, int maxDepth) {
		return switch (type) {
			case END -> throw new IllegalArgumentException("END has no value");
			case BYTE -> new ByteTag((byte) r.nextInt());
			case SHORT -> new ShortTag((short) r.nextInt());
			case INT -> new IntTag(r.nextInt());
			case LONG -> new LongTag(r.nextLong());
			case FLOAT -> new FloatTag(Float.intBitsToFloat(r.nextInt()));
			case DOUBLE -> new DoubleTag(Double.longBitsToDouble(r.nextLong()));
			case BYTE_ARRAY -> {
				byte[] a = new byte[r.nextInt(20)];
				r.nextBytes(a);
				yield new ByteArrayTag(a);
			}
			case STRING -> new StringTag(randomString(r));
			case LIST -> randomList(r, depth, maxDepth);
			case COMPOUND -> randomCompound(r, depth, maxDepth);
			case INT_ARRAY -> {
				int[] a = new int[r.nextInt(12)];
				for (int i = 0; i < a.length; i++) {
					a[i] = r.nextInt();
				}
				yield new IntArrayTag(a);
			}
			case LONG_ARRAY -> {
				long[] a = new long[r.nextInt(12)];
				for (int i = 0; i < a.length; i++) {
					a[i] = r.nextLong();
				}
				yield new LongArrayTag(a);
			}
		};
	}

	/** Collects tag types used anywhere in the tree (list element types included) and returns the max depth. */
	static int survey(Tag tag, int depth, Set<TagType> types) {
		types.add(tag.type());
		int max = depth;
		if (tag instanceof CompoundTag c) {
			for (Map.Entry<String, Tag> entry : c.entrySet()) {
				max = Math.max(max, survey(entry.getValue(), depth + 1, types));
			}
		} else if (tag instanceof ListTag l) {
			types.add(l.elementType());
			for (Tag child : l.elements()) {
				max = Math.max(max, survey(child, depth + 1, types));
			}
		}
		return max;
	}

	// ---- mutation ----------------------------------------------------------------------------------------------

	static byte[] mutate(Random r, byte[] input) {
		byte[] data = input.clone();
		int rounds = 1 + r.nextInt(4);
		for (int round = 0; round < rounds; round++) {
			int length = data.length;
			switch (r.nextInt(8)) {
				case 0 -> {
					if (length > 0) {
						data[r.nextInt(length)] ^= (byte) (1 << r.nextInt(8));
					}
				}
				case 1 -> {
					if (length > 0) {
						data[r.nextInt(length)] = (byte) r.nextInt();
					}
				}
				case 2 -> {
					if (length > 0) {
						data[r.nextInt(length)] = (byte) INTERESTING_BYTES[r.nextInt(INTERESTING_BYTES.length)];
					}
				}
				case 3 -> {
					byte[] extra = new byte[1 + r.nextInt(8)];
					r.nextBytes(extra);
					data = insert(data, r.nextInt(length + 1), extra);
				}
				case 4 -> {
					if (length > 0) {
						int from = r.nextInt(length);
						int to = Math.min(length, from + 1 + r.nextInt(8));
						byte[] shorter = new byte[length - (to - from)];
						System.arraycopy(data, 0, shorter, 0, from);
						System.arraycopy(data, to, shorter, from, length - to);
						data = shorter;
					}
				}
				case 5 -> data = Arrays.copyOf(data, r.nextInt(length + 1));
				case 6 -> {
					if (length >= 4) {
						int at = r.nextInt(length - 3);
						int v = INTERESTING_INTS[r.nextInt(INTERESTING_INTS.length)];
						data[at] = (byte) (v >>> 24);
						data[at + 1] = (byte) (v >>> 16);
						data[at + 2] = (byte) (v >>> 8);
						data[at + 3] = (byte) v;
					}
				}
				default -> {
					// Duplicate a slice somewhere else.
					if (length > 0) {
						int from = r.nextInt(length);
						int to = Math.min(length, from + 1 + r.nextInt(16));
						data = insert(data, r.nextInt(length + 1), Arrays.copyOfRange(data, from, to));
					}
				}
			}
		}
		return data;
	}

	private static byte[] insert(byte[] data, int at, byte[] extra) {
		byte[] result = new byte[data.length + extra.length];
		System.arraycopy(data, 0, result, 0, at);
		System.arraycopy(extra, 0, result, at, extra.length);
		System.arraycopy(data, at, result, at + extra.length, data.length - at);
		return result;
	}
}
