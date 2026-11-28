package de.mcaseserver.core.nbt;

import static de.mcaseserver.core.nbt.NbtTestSupport.DEFAULT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Random;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.Size;

/**
 * The reader contract for arbitrary input: return a result or throw {@link NbtException}, nothing else. Results are
 * additionally re-encoded and re-read to make sure the decoded tree is internally consistent.
 */
class NbtFuzzTest {
	private static final NbtLimits TIGHT = new NbtLimits(32, 50_000);

	@Provide
	Arbitrary<byte[]> mutatedDocuments() {
		return Arbitraries.longs().map(seed -> {
			Random r = new Random(seed);
			byte[] doc = NbtTestSupport.encode(NbtTestSupport.randomRoot(r, 6));
			return NbtTestSupport.mutate(r, doc);
		});
	}

	@Provide
	Arbitrary<byte[]> heavilyMutatedDocuments() {
		return Arbitraries.longs().map(seed -> {
			Random r = new Random(seed);
			byte[] doc = NbtTestSupport.encode(NbtTestSupport.randomRoot(r, 6));
			for (int i = 0; i < 4; i++) {
				doc = NbtTestSupport.mutate(r, doc);
			}
			return doc;
		});
	}

	@Property(tries = 1500, seed = "1147")
	void mutatedValidDocuments(@ForAll("mutatedDocuments") byte[] data) throws IOException {
		assertReaderContract(data, DEFAULT);
	}

	@Property(tries = 500, seed = "1148")
	void heavilyMutatedValidDocuments(@ForAll("heavilyMutatedDocuments") byte[] data) throws IOException {
		assertReaderContract(data, TIGHT);
	}

	@Property(tries = 600, seed = "2203")
	void pureRandomBytes(@ForAll @Size(max = 4096) byte[] data) throws IOException {
		assertReaderContract(data, DEFAULT);
	}

	/** Random bytes behind a valid compound root header, so that the parser gets past the first checks. */
	@Property(tries = 600, seed = "2204")
	void randomBytesBehindValidRootHeader(@ForAll @Size(max = 4096) byte[] tail) throws IOException {
		byte[] data = new byte[tail.length + 3];
		data[0] = 10;
		System.arraycopy(tail, 0, data, 3, tail.length);
		assertReaderContract(data, TIGHT);
	}

	/** Random bytes made of mostly valid-looking tokens (small type ids, short lengths). */
	@Provide
	Arbitrary<byte[]> structuredNoise() {
		return Arbitraries.longs().map(seed -> {
			Random r = new Random(seed);
			byte[] data = new byte[3 + r.nextInt(300)];
			data[0] = 10;
			for (int i = 3; i < data.length; i++) {
				int roll = r.nextInt(10);
				data[i] = roll < 5 ? (byte) r.nextInt(14) : roll < 8 ? 0 : (byte) r.nextInt();
			}
			return data;
		});
	}

	@Property(tries = 500, seed = "2205")
	void structuredNoiseDocuments(@ForAll("structuredNoise") byte[] data) throws IOException {
		assertReaderContract(data, TIGHT);
	}

	private static void assertReaderContract(byte[] data, NbtLimits limits) throws IOException {
		NamedTag result;
		try {
			result = NbtReader.readCompoundRoot(data, limits);
		} catch (NbtException expected) {
			return;
		} catch (Throwable t) {
			fail("reader threw " + t + " instead of NbtException for " + data.length + " bytes", t);
			return;
		}

		ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		try {
			NbtWriter.write(result, buffer, limits);
		} catch (NbtException tooLong) {
			// A decoded string of raw NUL bytes can need more than 65535 bytes when re-encoded canonically.
			return;
		}
		NamedTag again = NbtReader.readCompoundRoot(buffer.toByteArray(), limits);
		assertEquals(result, again, "re-read of re-encoded result differs");
	}
}
