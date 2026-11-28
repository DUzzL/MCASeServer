package de.mcaseserver.core.nbt;

import static de.mcaseserver.core.nbt.NbtTestSupport.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.nbt.Tag.StringTag;
import java.io.ByteArrayOutputStream;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;

class NbtWriterLimitsTest {
	private static void write(NamedTag root, NbtLimits limits) throws NbtException {
		try {
			NbtWriter.write(root, new ByteArrayOutputStream(), limits);
		} catch (NbtException e) {
			throw e;
		} catch (java.io.IOException e) {
			throw new AssertionError("expected NbtException but got " + e, e);
		}
	}

	// ---- depth -------------------------------------------------------------------------------------------------

	@Test
	void compoundsDeeperThanMaxDepthAreRejected() throws NbtException {
		for (int max : new int[] {1, 2, 5, 64, 512}) {
			NbtLimits limits = new NbtLimits(max, 1000);
			// Exactly max levels is fine and reads back with the same limits.
			NamedTag fits = new NamedTag("", NbtTestSupport.nestedCompounds(max));
			byte[] bytes = NbtWriter.toBytes(fits, limits);
			assertEquals(fits, NbtReader.readCompoundRoot(bytes, limits));

			NamedTag tooDeep = new NamedTag("", NbtTestSupport.nestedCompounds(max + 1));
			NbtException e = assertThrows(NbtException.class, () -> write(tooDeep, limits), "max " + max);
			assertTrue(e.getMessage().contains("depth"), e.getMessage());
		}
	}

	@Test
	void listsDeeperThanMaxDepthAreRejected() throws NbtException {
		for (int max : new int[] {2, 3, 5, 64, 512}) {
			NbtLimits limits = new NbtLimits(max, 1000);
			// The root compound is depth 1, so max - 1 nested lists fit.
			NamedTag fits = new NamedTag("", NbtTestSupport.nestedLists(max - 1));
			byte[] bytes = NbtWriter.toBytes(fits, limits);
			assertEquals(fits, NbtReader.readCompoundRoot(bytes, limits));

			NamedTag tooDeep = new NamedTag("", NbtTestSupport.nestedLists(max));
			assertThrows(NbtException.class, () -> write(tooDeep, limits), "max " + max);
		}
	}

	@Test
	void defaultDepthBoundaryIs512() {
		NamedTag ok = new NamedTag("", NbtTestSupport.nestedCompounds(512));
		NamedTag tooDeep = new NamedTag("", NbtTestSupport.nestedCompounds(513));
		NbtWriter.toBytes(ok, DEFAULT);
		assertThrows(NbtException.class, () -> write(tooDeep, DEFAULT));
	}

	@Test
	void toBytesReportsLimitViolationsAsUncheckedIoException() {
		NamedTag tooDeep = new NamedTag("", NbtTestSupport.nestedCompounds(513));
		UncheckedIOException e = assertThrows(UncheckedIOException.class, () -> NbtWriter.toBytes(tooDeep, DEFAULT));
		assertInstanceOf(NbtException.class, e.getCause());
	}

	@Test
	void selfContainingCompoundFailsWithNbtExceptionNotStackOverflow() throws Throwable {
		CompoundTag c = new CompoundTag();
		c.put("self", c);
		NamedTag root = new NamedTag("", c);

		NbtException e = assertThrows(NbtException.class, () -> write(root, DEFAULT));
		assertTrue(e.getMessage().contains("depth"), e.getMessage());
		// Also at the largest configurable depth.
		NbtTestSupport.onLargeStack(
				() -> assertThrows(NbtException.class, () -> write(root, new NbtLimits(512, 10))));
		assertThrows(UncheckedIOException.class, () -> NbtWriter.toBytes(root, DEFAULT));
	}

	@Test
	void selfContainingListAndMutualCycleFailWithNbtException() {
		ListTag list = new ListTag();
		list.add(list);
		CompoundTag viaList = new CompoundTag();
		viaList.put("l", list);
		assertThrows(NbtException.class, () -> write(new NamedTag("", viaList), DEFAULT));

		CompoundTag a = new CompoundTag();
		CompoundTag b = new CompoundTag();
		a.put("b", b);
		b.put("a", a);
		assertThrows(NbtException.class, () -> write(new NamedTag("", a), DEFAULT));
	}

	@Test
	void endTagRootIsRejected() {
		assertThrows(NbtException.class, () -> write(new NamedTag("", Tag.EndTag.INSTANCE), DEFAULT));
	}

	// ---- string length -----------------------------------------------------------------------------------------

	@Test
	void stringValueWithMoreThan65535EncodedBytesIsRejected() {
		String tooLongAscii = "a".repeat(65536);
		// 21846 three-byte characters = 65538 bytes while the char count is far below 65535.
		String tooLongMultiByte = "日".repeat(21846);
		// NUL needs two bytes each in modified UTF-8: 32768 * 2 = 65536.
		String tooLongNul = "\0".repeat(32768);
		for (String value : new String[] {tooLongAscii, tooLongMultiByte, tooLongNul}) {
			CompoundTag c = new CompoundTag();
			c.put("s", new StringTag(value));
			assertThrows(NbtException.class, () -> write(new NamedTag("", c), DEFAULT));
		}
	}

	@Test
	void stringInsideListIsChecked() {
		ListTag list = new ListTag();
		list.add(new StringTag("a".repeat(70_000)));
		CompoundTag c = new CompoundTag();
		c.put("l", list);
		assertThrows(NbtException.class, () -> write(new NamedTag("", c), DEFAULT));
	}

	@Test
	void compoundKeyWithMoreThan65535EncodedBytesIsRejected() {
		CompoundTag c = new CompoundTag();
		c.putInt("k".repeat(65536), 1);
		assertThrows(NbtException.class, () -> write(new NamedTag("", c), DEFAULT));
	}

	@Test
	void rootNameWithMoreThan65535EncodedBytesIsRejected() {
		NamedTag root = new NamedTag("n".repeat(70_000), new CompoundTag());
		// Regression (fixed in phase 2): the root name is written with DataOutputStream.writeUTF directly instead of NbtWriter.writeString, so
		// the failure surfaces as java.io.UTFDataFormatException rather than NbtException.
		assertThrows(NbtException.class, () -> write(root, DEFAULT));
	}

	@Test
	void stringsAtExactlyTheLimitAreAccepted() {
		CompoundTag c = new CompoundTag();
		c.put("s", new StringTag("a".repeat(65535)));
		c.put("t", new StringTag("日".repeat(21845)));
		NbtWriter.toBytes(new NamedTag("a".repeat(65535), c), DEFAULT);
	}
}
