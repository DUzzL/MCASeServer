package de.mcaseserver.core.nbt;

import static de.mcaseserver.core.nbt.NbtTestSupport.DEFAULT;
import static de.mcaseserver.core.nbt.NbtTestSupport.rootDoc;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Tiny inputs that declare gigantic structures must be rejected quickly and without large allocations. */
class NbtBombResistanceTest {
	private static final Duration LIMIT = Duration.ofSeconds(1);
	private static final long MAX_ALLOCATION_BYTES = 8L * 1024 * 1024;

	@BeforeAll
	static void warmUp() throws NbtException {
		// Load classes before timing so the time limit measures the bomb, not class initialisation.
		NbtReader.readCompoundRoot(NbtTestSupport.encode(new NamedTag("warm", new CompoundTag())), DEFAULT);
		assertThrows(NbtException.class, () -> NbtReader.readCompoundRoot(new byte[] {10, 0, 0, 7}, DEFAULT));
	}

	private static long allocatedBytes() {
		var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
		return bean.getThreadAllocatedBytes(Thread.currentThread().threadId());
	}

	private static void assertFailsFast(byte[] doc, String what) {
		assertTimeoutPreemptively(LIMIT, () -> {
			long before = allocatedBytes();
			assertThrows(NbtException.class, () -> NbtReader.readCompoundRoot(doc, DEFAULT), what);
			long used = allocatedBytes() - before;
			assertTrue(used < MAX_ALLOCATION_BYTES, what + " allocated " + used + " bytes");
		}, what);
	}

	@Test
	void listOfTwoToThe31MinusOneCompounds() {
		byte[] doc = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("bomb");
			out.writeByte(10);
			out.writeInt(Integer.MAX_VALUE);
			out.write(new byte[1000]); // 1000 empty compounds would be valid, 2^31-1 of them are not present
			out.writeByte(0);
		});
		assertFailsFast(doc, "list of 2^31-1 compounds");
	}

	@Test
	void longArrayOfTwoToThe31MinusOneElements() {
		byte[] doc = rootDoc(out -> {
			out.writeByte(12);
			out.writeUTF("bomb");
			out.writeInt(Integer.MAX_VALUE);
			out.write(new byte[1000]);
			out.writeByte(0);
		});
		assertFailsFast(doc, "long array of 2^31-1 elements");
	}

	@Test
	void intAndByteArraysOfTwoToThe31MinusOneElements() {
		for (int type : new int[] {7, 11}) {
			byte[] doc = rootDoc(out -> {
				out.writeByte(type);
				out.writeUTF("bomb");
				out.writeInt(Integer.MAX_VALUE);
				out.write(new byte[1000]);
				out.writeByte(0);
			});
			assertFailsFast(doc, "array type " + type + " of 2^31-1 elements");
		}
	}

	@Test
	void listsOfEveryElementTypeWithMaximumLength() {
		for (TagType type : TagType.values()) {
			byte[] doc = rootDoc(out -> {
				out.writeByte(9);
				out.writeUTF("bomb");
				out.writeByte(type.id());
				out.writeInt(Integer.MAX_VALUE);
				out.write(new byte[1000]);
				out.writeByte(0);
			});
			assertFailsFast(doc, "list of " + type + " with 2^31-1 elements");
		}
	}

	/** Sizes whose byte count overflows 32-bit arithmetic (2^30 ints, 2^29 longs). */
	@Test
	void lengthsWhoseByteSizeOverflowsInt() {
		int[][] cases = {{11, 0x40000000}, {11, 0x40000001}, {12, 0x20000000}, {12, 0x20000001}, {12, 0x7FFFFFFF}};
		for (int[] c : cases) {
			byte[] doc = rootDoc(out -> {
				out.writeByte(c[0]);
				out.writeUTF("bomb");
				out.writeInt(c[1]);
				out.write(new byte[1000]);
				out.writeByte(0);
			});
			assertFailsFast(doc, "array type " + c[0] + " length " + c[1]);
		}
	}

	/** An outer list of lists whose inner lists each declare 2^31-1 compounds: the first inner list must fail. */
	@Test
	void nestedListOfHugeListsBomb() {
		int inner = 200;
		byte[] doc = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("bomb");
			out.writeByte(9);
			out.writeInt(inner);
			for (int i = 0; i < inner; i++) {
				out.writeByte(10);
				out.writeInt(Integer.MAX_VALUE);
			}
			out.writeByte(0);
		});
		assertFailsFast(doc, "nested list bomb");
	}

	/** A list of many long arrays each claiming huge size inside a ~1 KB document. */
	@Test
	void listOfHugeLongArraysBomb() {
		int count = 100;
		byte[] doc = rootDoc(out -> {
			out.writeByte(9);
			out.writeUTF("bomb");
			out.writeByte(12);
			out.writeInt(count);
			for (int i = 0; i < count; i++) {
				out.writeInt(Integer.MAX_VALUE);
			}
			out.writeByte(0);
		});
		assertFailsFast(doc, "list of huge long arrays");
	}

	@Test
	void deepNestingBombs() {
		// 100000 nested levels (a few hundred KB) are rejected at depth 513 without recursion blow-up.
		byte[] deep = NbtTestSupport.nestedCompoundDoc(100_000);
		assertFailsFast(deep, "deep compound bomb");
		byte[] deepLists = NbtTestSupport.nestedListDoc(100_000);
		assertFailsFast(deepLists, "deep list bomb");
	}

	/** Legitimate large documents are not penalised by the checks. */
	@Test
	void largeLegitimateArraysStillRead() {
		byte[] doc = rootDoc(out -> {
			out.writeByte(12);
			out.writeUTF("longs");
			out.writeInt(10_000);
			for (int i = 0; i < 10_000; i++) {
				out.writeLong(i);
			}
			out.writeByte(0);
		});
		assertDoesNotThrow(() -> NbtReader.readCompoundRoot(doc, DEFAULT));
	}
}
