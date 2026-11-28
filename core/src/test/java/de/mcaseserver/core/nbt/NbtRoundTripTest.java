package de.mcaseserver.core.nbt;

import static de.mcaseserver.core.nbt.NbtTestSupport.DEFAULT;
import static de.mcaseserver.core.nbt.NbtTestSupport.encode;
import static de.mcaseserver.core.nbt.NbtTestSupport.read;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.FloatTag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.EnumSet;
import java.util.Random;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

class NbtRoundTripTest {
	@Provide
	Arbitrary<NamedTag> trees() {
		return Arbitraries.longs().map(seed -> NbtTestSupport.randomRoot(new Random(seed), 6));
	}

	@Property(tries = 300, seed = "20261026")
	void randomTreeRoundTrips(@ForAll("trees") NamedTag root) throws NbtException {
		byte[] encoded = encode(root);
		NamedTag decoded = read(encoded);

		assertEquals(root, decoded);
		assertArrayEquals(encoded, encode(decoded), "re-encoded bytes differ");
		// A deep copy must be equivalent as well.
		assertEquals(root.tag(), decoded.tag().copy());
	}

	@Property(tries = 100, seed = "77")
	void randomTreeRoundTripsThroughOffsetOverload(@ForAll("trees") NamedTag root) throws NbtException {
		byte[] encoded = encode(root);
		byte[] padded = new byte[encoded.length + 11];
		System.arraycopy(encoded, 0, padded, 5, encoded.length);
		java.util.Arrays.fill(padded, 0, 5, (byte) 0x7f);
		java.util.Arrays.fill(padded, 5 + encoded.length, padded.length, (byte) 0x55);

		assertEquals(root, NbtReader.readCompoundRoot(padded, 5, encoded.length, DEFAULT));
	}

	/** Meta test: the generator really covers every tag type, list element type and depth ~6. */
	@Test
	void generatorCoversAllTypesAndDepth() {
		Set<TagType> seen = EnumSet.noneOf(TagType.class);
		int maxDepth = 0;
		for (long seed = 0; seed < 400; seed++) {
			NamedTag root = NbtTestSupport.randomRoot(new Random(seed), 6);
			maxDepth = Math.max(maxDepth, NbtTestSupport.survey(root.tag(), 1, seen));
		}
		assertEquals(EnumSet.allOf(TagType.class), seen);
		assertTrue(maxDepth >= 5, "max generated depth " + maxDepth);
	}

	@Test
	void emptyListOfEveryElementTypeKeepsItsType() throws NbtException {
		CompoundTag root = new CompoundTag();
		for (TagType type : TagType.values()) {
			root.put("empty_" + type, type == TagType.END ? new ListTag() : new ListTag(type, 0));
		}
		NamedTag original = new NamedTag("lists", root);

		byte[] encoded = encode(original);
		NamedTag decoded = read(encoded);

		assertEquals(original, decoded);
		for (TagType type : TagType.values()) {
			ListTag list = ((CompoundTag) decoded.tag()).getList("empty_" + type);
			assertEquals(type, list.elementType(), "element type of empty list " + type);
			assertEquals(0, list.size());
		}
		assertArrayEquals(encoded, encode(decoded));
	}

	@Test
	void numericExtremesAndSpecialFloatsRoundTrip() throws NbtException {
		CompoundTag root = new CompoundTag();
		root.putByte("bmin", Byte.MIN_VALUE);
		root.putByte("bmax", Byte.MAX_VALUE);
		root.putShort("smin", Short.MIN_VALUE);
		root.putShort("smax", Short.MAX_VALUE);
		root.putInt("imin", Integer.MIN_VALUE);
		root.putInt("imax", Integer.MAX_VALUE);
		root.putLong("lmin", Long.MIN_VALUE);
		root.putLong("lmax", Long.MAX_VALUE);
		root.putFloat("fnan", Float.NaN);
		root.putFloat("finf", Float.POSITIVE_INFINITY);
		root.putFloat("fninf", Float.NEGATIVE_INFINITY);
		root.putFloat("fnz", -0.0f);
		root.putFloat("fmin", Float.MIN_VALUE);
		root.putDouble("dnan", Double.NaN);
		root.putDouble("dinf", Double.POSITIVE_INFINITY);
		root.putDouble("dnz", -0.0d);
		root.putDouble("dmax", Double.MAX_VALUE);
		NamedTag original = new NamedTag("", root);

		byte[] encoded = encode(original);
		NamedTag decoded = read(encoded);

		assertEquals(original, decoded);
		assertArrayEquals(encoded, encode(decoded));
		CompoundTag out = (CompoundTag) decoded.tag();
		assertEquals(0x80000000, Float.floatToRawIntBits(((FloatTag) out.get("fnz")).value()));
		assertEquals(Double.doubleToRawLongBits(-0.0d), Double.doubleToRawLongBits(((DoubleTag) out.get("dnz")).value()));
		assertEquals(new ByteTag(Byte.MIN_VALUE), out.get("bmin"));
	}

	@Test
	void stringsAtEncodedLengthBoundaryRoundTrip() throws NbtException {
		// 65535 encoded bytes: ASCII, 3-byte chars, and NUL (2 bytes each, odd remainder padded with ASCII).
		String ascii = "a".repeat(65535);
		String threeByte = "日".repeat(21845);
		String nuls = "\0".repeat(32767) + "x";
		CompoundTag root = new CompoundTag();
		root.put("ascii", new StringTag(ascii));
		root.put("three", new StringTag(threeByte));
		root.put("nuls", new StringTag(nuls));
		NamedTag original = new NamedTag("", root);

		byte[] encoded = encode(original);

		assertEquals(original, read(encoded));
		assertArrayEquals(encoded, encode(read(encoded)));
	}

	@Test
	void deepChainsAtMaximumDepthRoundTrip() throws Throwable {
		// The maximum allowed depth (512) must work on the default thread stack, without a large-stack thread.
		NbtLimits max = NbtLimits.DEFAULT;
		for (CompoundTag tree : new CompoundTag[] {
			NbtTestSupport.nestedCompounds(512), NbtTestSupport.nestedLists(511)
		}) {
			NamedTag original = new NamedTag("deep", tree);
			byte[] encoded = NbtWriter.toBytes(original, max);
			assertEquals(original, NbtReader.readCompoundRoot(encoded, max));
		}
	}
}
