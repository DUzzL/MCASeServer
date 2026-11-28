package de.mcaseserver.web.crypto.argon2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Tests for the vendored Bouncy Castle Argon2/BLAKE2b code and the {@link Argon2id} facade.
 *
 * <p>Sources of the expected values:
 * <ul>
 *   <li>RFC 9106 section 5.3 (Argon2d/i/id with secret and associated data). The identical vectors are in
 *       Bouncy Castle r1rv86v2 {@code Argon2Test.testVectorsFromInternetDraft}.</li>
 *   <li>The Argon2id vectors of the reference implementation (P-H-C/phc-winner-argon2 {@code src/test.c});
 *       note that the {@code hashTest} calls in Bouncy Castle's {@code Argon2Test} are all Argon2i, so they are
 *       listed separately below.</li>
 *   <li>Bouncy Castle's Argon2i vectors (version 0x10 and 0x13), minus the 2^18 and 2^20 KiB cases to keep heap
 *       and run time small.</li>
 *   <li>RFC 7693 appendix A for BLAKE2b-512.</li>
 * </ul>
 */
class Argon2idTest
{
    private static final byte[] SALT_16 = HexFormat.of().parseHex("02020202020202020202020202020202");
    private static final byte[] RFC_PASSWORD =
        HexFormat.of().parseHex("0101010101010101010101010101010101010101010101010101010101010101");
    private static final byte[] RFC_SECRET = HexFormat.of().parseHex("0303030303030303");
    private static final byte[] RFC_AD = HexFormat.of().parseHex("040404040404040404040404");

    private static byte[] hex(String s)
    {
        return HexFormat.of().parseHex(s);
    }

    private static byte[] utf8(String s)
    {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** Runs the package-private generator directly, which exposes type, version, secret and additional data. */
    private static byte[] generate(int type, int version, int iterations, int memoryKiB, int parallelism,
                                   byte[] password, byte[] salt, byte[] secret, byte[] additional, int outLen)
    {
        Argon2Parameters.Builder builder = new Argon2Parameters.Builder(type)
            .withVersion(version)
            .withIterations(iterations)
            .withMemoryAsKB(memoryKiB)
            .withParallelism(parallelism)
            .withSalt(salt)
            .withSecret(secret)
            .withAdditional(additional);
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(builder.build());
        byte[] out = new byte[outLen];
        generator.generateBytes(password, out);
        return out;
    }

    // ---------------------------------------------------------------------------------------------------------
    // RFC 9106 section 5.3 (secret and associated data), through the package-private generator
    // ---------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("RFC 9106 5.3 Argon2id with secret and associated data")
    void rfc9106Argon2id()
    {
        byte[] tag = generate(Argon2Parameters.ARGON2_id, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, RFC_SECRET, RFC_AD, 32);
        assertArrayEquals(hex("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659"), tag);
    }

    @Test
    @DisplayName("RFC 9106 5.3 Argon2d with secret and associated data")
    void rfc9106Argon2d()
    {
        byte[] tag = generate(Argon2Parameters.ARGON2_d, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, RFC_SECRET, RFC_AD, 32);
        assertArrayEquals(hex("512b391b6f1162975371d30919734294f868e3be3984f3c1a13a4db9fabe4acb"), tag);
    }

    @Test
    @DisplayName("RFC 9106 5.3 Argon2i with secret and associated data")
    void rfc9106Argon2i()
    {
        byte[] tag = generate(Argon2Parameters.ARGON2_i, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, RFC_SECRET, RFC_AD, 32);
        assertArrayEquals(hex("c814d9d1dc7f37aa13f0d77f2494bda1c8de6b016dd388d29952a4c4672b6ce8"), tag);
    }

    @Test
    @DisplayName("RFC 9106 5.3 Argon2id parameters without secret/ad differ from the vector")
    void secretAndAdditionalDataAreUsed()
    {
        byte[] full = generate(Argon2Parameters.ARGON2_id, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, RFC_SECRET, RFC_AD, 32);
        byte[] noSecret = generate(Argon2Parameters.ARGON2_id, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, null, RFC_AD, 32);
        byte[] noAd = generate(Argon2Parameters.ARGON2_id, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, RFC_SECRET, null, 32);
        byte[] facade = Argon2id.hash(RFC_PASSWORD, SALT_16, 32, 3, 4, 32);
        assertNotEquals(HexFormat.of().formatHex(full), HexFormat.of().formatHex(noSecret));
        assertNotEquals(HexFormat.of().formatHex(full), HexFormat.of().formatHex(noAd));
        // The facade has neither secret nor ad, so it must equal the generator without them.
        assertArrayEquals(generate(Argon2Parameters.ARGON2_id, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, null, null, 32), facade);
    }

    // ---------------------------------------------------------------------------------------------------------
    // Argon2id vectors of the reference implementation (src/test.c), through the facade
    // ---------------------------------------------------------------------------------------------------------

    private static void assertFacade(int iterations, int memoryKiB, int parallelism, String password, String salt,
                                     String expectedHex)
    {
        byte[] out = Argon2id.hash(utf8(password), utf8(salt), memoryKiB, iterations, parallelism, 32);
        assertEquals(expectedHex, HexFormat.of().formatHex(out));
    }

    @Test
    @Tag("slow")
    @DisplayName("[slow, 64 MiB] reference Argon2id t=2 m=65536 p=1 password/somesalt")
    void referenceVectorWellKnown()
    {
        assertFacade(2, 65536, 1, "password", "somesalt",
            "09316115d5cf24ed5a15a31a3ba326e5cf32edc24702987c02b6566f61913cf7");
    }

    @Test
    @DisplayName("reference Argon2id small vectors (m=256)")
    void referenceVectorsSmall()
    {
        assertFacade(2, 256, 1, "password", "somesalt",
            "9dfeb910e80bad0311fee20f9c0e2b12c17987b4cac90c2ef54d5b3021c68bfe");
        assertFacade(2, 256, 2, "password", "somesalt",
            "6d093c501fd5999645e0ea3bf620d7b8be7fd2db59c20d9fff9539da2bf57037");
    }

    @Test
    @Tag("slow")
    @DisplayName("[slow, 64 MiB each] reference Argon2id vectors with m=65536")
    void referenceVectors64MiB()
    {
        assertFacade(1, 65536, 1, "password", "somesalt",
            "f6a5adc1ba723dddef9b5ac1d464e180fcd9dffc9d1cbf76cca2fed795d9ca98");
        assertFacade(4, 65536, 1, "password", "somesalt",
            "9025d48e68ef7395cca9079da4c4ec3affb3c8911fe4f86d1a2520856f63172c");
        assertFacade(2, 65536, 1, "differentpassword", "somesalt",
            "0b84d652cf6b0c4beaef0dfe278ba6a80df6696281d7e0d2891b817d8c458fde");
        assertFacade(2, 65536, 1, "password", "diffsalt",
            "bdf32b05ccc42eb15d58fd19b1f856b113da1e9a5874fdcc544308565aa8141c");
    }

    // ---------------------------------------------------------------------------------------------------------
    // Bouncy Castle Argon2Test vectors (all Argon2i), through the package-private generator
    // ---------------------------------------------------------------------------------------------------------

    private static void assertBcArgon2i(int version, int iterations, int memoryExponent, int parallelism,
                                        String password, String salt, String expectedHex, int outLen)
    {
        byte[] out = generate(Argon2Parameters.ARGON2_i, version, iterations, 1 << memoryExponent, parallelism,
            utf8(password), utf8(salt), null, null, outLen);
        assertEquals(expectedHex, HexFormat.of().formatHex(out));
    }

    @Test
    @DisplayName("Bouncy Castle Argon2i version 0x10 vectors (small)")
    void bcArgon2iV10Small()
    {
        int v = Argon2Parameters.ARGON2_VERSION_10;
        assertBcArgon2i(v, 2, 8, 1, "password", "somesalt",
            "fd4dd83d762c49bdeaf57c47bdcd0c2f1babf863fdeb490df63ede9975fccf06", 32);
        assertBcArgon2i(v, 2, 8, 2, "password", "somesalt",
            "b6c11560a6a9d61eac706b79a2f97d68b4463aa3ad87e00c07e2b01e90c564fb", 32);
    }

    @Test
    @Tag("slow")
    @DisplayName("[slow, 64 MiB each] Bouncy Castle Argon2i version 0x10 vectors")
    void bcArgon2iV10Large()
    {
        int v = Argon2Parameters.ARGON2_VERSION_10;
        assertBcArgon2i(v, 2, 16, 1, "password", "somesalt",
            "f6c4db4a54e2a370627aff3db6176b94a2a209a62c8e36152711802f7b30c694", 32);
        assertBcArgon2i(v, 1, 16, 1, "password", "somesalt",
            "81630552b8f3b1f48cdb1992c4c678643d490b2b5eb4ff6c4b3438b5621724b2", 32);
        assertBcArgon2i(v, 4, 16, 1, "password", "somesalt",
            "f212f01615e6eb5d74734dc3ef40ade2d51d052468d8c69440a3a1f2c1c2847b", 32);
        assertBcArgon2i(v, 2, 16, 1, "differentpassword", "somesalt",
            "e9c902074b6754531a3a0be519e5baf404b30ce69b3f01ac3bf21229960109a3", 32);
        assertBcArgon2i(v, 2, 16, 1, "password", "diffsalt",
            "79a103b90fe8aef8570cb31fc8b22259778916f8336b7bdac3892569d4f1c497", 32);
    }

    @Test
    @Tag("slow")
    @DisplayName("[slow, 64 MiB] Bouncy Castle Argon2i version 0x10, 112 byte output (long H')")
    void bcArgon2iV10LongOutput()
    {
        assertBcArgon2i(Argon2Parameters.ARGON2_VERSION_10, 2, 16, 1, "password", "diffsalt",
            "1a097a5d1c80e579583f6e19c7e4763ccb7c522ca85b7d58143738e12ca39f8e6e42734c950ff2463675b97c37ba"
                + "39feba4a9cd9cc5b4c798f2aaf70eb4bd044c8d148decb569870dbd923430b82a083f284beae777812cce18cdac68ee8ccef"
                + "c6ec9789f30a6b5a034591f51af830f4",
            112);
    }

    @Test
    @DisplayName("Bouncy Castle Argon2i version 0x13 vectors (small)")
    void bcArgon2iV13Small()
    {
        int v = Argon2Parameters.ARGON2_VERSION_13;
        assertBcArgon2i(v, 2, 8, 1, "password", "somesalt",
            "89e9029f4637b295beb027056a7336c414fadd43f6b208645281cb214a56452f", 32);
        assertBcArgon2i(v, 2, 8, 2, "password", "somesalt",
            "4ff5ce2769a1d7f4c8a491df09d41a9fbe90e5eb02155a13e4c01e20cd4eab61", 32);
    }

    @Test
    @Tag("slow")
    @DisplayName("[slow, 64 MiB each] Bouncy Castle Argon2i version 0x13 vectors")
    void bcArgon2iV13Large()
    {
        int v = Argon2Parameters.ARGON2_VERSION_13;
        assertBcArgon2i(v, 2, 16, 1, "password", "somesalt",
            "c1628832147d9720c5bd1cfd61367078729f6dfb6f8fea9ff98158e0d7816ed0", 32);
        assertBcArgon2i(v, 1, 16, 1, "password", "somesalt",
            "d168075c4d985e13ebeae560cf8b94c3b5d8a16c51916b6f4ac2da3ac11bbecf", 32);
        assertBcArgon2i(v, 4, 16, 1, "password", "somesalt",
            "aaa953d58af3706ce3df1aefd4a64a84e31d7f54175231f1285259f88174ce5b", 32);
        assertBcArgon2i(v, 2, 16, 1, "differentpassword", "somesalt",
            "14ae8da01afea8700c2358dcef7c5358d9021282bd88663a4562f59fb74d22ee", 32);
        assertBcArgon2i(v, 2, 16, 1, "password", "diffsalt",
            "b0357cccfbef91f3860b0dba447b2348cbefecadaf990abfe9cc40726c521271", 32);
    }

    @Test
    @DisplayName("generator is reusable and a custom block pool gives the same result as the default pool")
    void generatorReuseAndBlockPools()
    {
        byte[] expected = generate(Argon2Parameters.ARGON2_id, Argon2Parameters.ARGON2_VERSION_13, 3, 32, 4,
            RFC_PASSWORD, SALT_16, null, null, 32);
        for (int capacity : new int[] {64, 1})
        {
            Argon2BytesGenerator.FixedBlockPool pool = new Argon2BytesGenerator.FixedBlockPool(capacity);
            Argon2Parameters parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withIterations(3)
                .withMemoryAsKB(32)
                .withParallelism(4)
                .withSalt(SALT_16)
                .withBlockPool(pool)
                .build();
            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(parameters);
            for (int run = 0; run < 3; run++)
            {
                byte[] out = new byte[32];
                generator.generateBytes(RFC_PASSWORD, out);
                assertArrayEquals(expected, out, "pool capacity " + capacity + ", run " + run);
            }
        }
    }

    @Test
    @DisplayName("Bouncy Castle testPermutations: equal result only for equal passwords")
    void bcPermutations()
    {
        byte[] root = utf8("aac");
        byte[][] salts = new byte[3][16];
        for (int t = 0; t < 16; t++)
        {
            salts[1][t] = (byte)t;
            salts[2][t] = (byte)(16 - t);
        }
        for (int len = root.length - 1; len < root.length + 2; len++)
        {
            byte[] buf = new byte[len];
            for (int a = 0; a < root.length; a++)
            {
                for (int b = 0; b < buf.length; b++)
                {
                    buf[b] = root[(a + b) % root.length];
                }
                List<byte[]> permutations = new ArrayList<>();
                permute(permutations, buf, 0, buf.length - 1);
                for (byte[] candidate : permutations)
                {
                    for (byte[] salt : salts)
                    {
                        byte[] expected = generate(Argon2Parameters.ARGON2_i, Argon2Parameters.ARGON2_VERSION_10, 1,
                            1 << 8, 2, root, salt, null, null, 32);
                        byte[] value = generate(Argon2Parameters.ARGON2_i, Argon2Parameters.ARGON2_VERSION_10, 1,
                            1 << 8, 2, candidate, salt, null, null, 32);
                        assertEquals(Arrays.equals(root, candidate), Arrays.equals(expected, value));
                    }
                }
            }
        }
    }

    private static void permute(List<byte[]> out, byte[] a, int l, int r)
    {
        if (l == r)
        {
            out.add(a.clone());
            return;
        }
        for (int i = l; i <= r; i++)
        {
            swap(a, l, i);
            permute(out, a, l + 1, r);
            swap(a, l, i);
        }
    }

    private static void swap(byte[] buf, int i, int j)
    {
        byte b = buf[i];
        buf[i] = buf[j];
        buf[j] = b;
    }

    // ---------------------------------------------------------------------------------------------------------
    // BLAKE2b
    // ---------------------------------------------------------------------------------------------------------

    private static byte[] blake2b512(byte[] data, int chunk)
    {
        Blake2bDigest digest = new Blake2bDigest(512);
        for (int pos = 0; pos < data.length; pos += chunk)
        {
            digest.update(data, pos, Math.min(chunk, data.length - pos));
        }
        byte[] out = new byte[64];
        digest.doFinal(out, 0);
        return out;
    }

    @Test
    @DisplayName("BLAKE2b-512 RFC 7693 appendix A and empty input")
    void blake2bKnownAnswers()
    {
        assertEquals("ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d1"
            + "7d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923",
            HexFormat.of().formatHex(blake2b512(utf8("abc"), 3)));
        assertEquals("786a02f742015903c6c6fd852552d272912f4740e15847618a86e217f71f5419"
            + "d25e1031afee585313896444934eb04b903a685b1448b755d56f701afe9be2ce",
            HexFormat.of().formatHex(blake2b512(new byte[0], 1)));
    }

    @Test
    @DisplayName("BLAKE2b chunked updates equal one-shot updates around block boundaries")
    void blake2bChunking()
    {
        Random random = new Random(42);
        for (int len : new int[] {1, 127, 128, 129, 255, 256, 257, 1000, 1024, 4099})
        {
            byte[] data = new byte[len];
            random.nextBytes(data);
            byte[] oneShot = blake2b512(data, Math.max(1, len));
            for (int chunk : new int[] {1, 7, 64, 127, 128, 129, 500})
            {
                assertArrayEquals(oneShot, blake2b512(data, chunk), "len " + len + ", chunk " + chunk);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Facade behaviour and argument validation
    // ---------------------------------------------------------------------------------------------------------

    @Test
    @DisplayName("facade returns the requested output length and does not modify its inputs")
    void facadeOutputAndInputs()
    {
        byte[] password = utf8("password");
        byte[] salt = utf8("somesalt");
        for (int outLen : new int[] {4, 16, 32, 63, 64, 65, 96, 97, 128, 1024})
        {
            byte[] out = Argon2id.hash(password, salt, 64, 1, 2, outLen);
            assertEquals(outLen, out.length);
        }
        assertArrayEquals(utf8("password"), password);
        assertArrayEquals(utf8("somesalt"), salt);
        assertNotEquals(HexFormat.of().formatHex(Argon2id.hash(password, salt, 64, 1, 2, 32)),
            HexFormat.of().formatHex(Argon2id.hash(password, salt, 64, 1, 2, 33)).substring(0, 64));
    }

    @Test
    @DisplayName("facade accepts the boundary values")
    void facadeBoundariesAccepted()
    {
        byte[] password = utf8("pw");
        assertEquals(4, Argon2id.hash(password, new byte[8], 8, 1, 1, 4).length);
        assertEquals(4, Argon2id.hash(password, new byte[8], 128, 1, 16, 4).length);
        assertEquals(32, Argon2id.hash(new byte[0], new byte[16], 16, 1, 2, 32).length);
    }

    @Test
    @DisplayName("facade rejects invalid arguments with IllegalArgumentException")
    void facadeValidation()
    {
        byte[] password = utf8("pw");
        byte[] salt = new byte[16];
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, new byte[7], 64, 1, 1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, new byte[0], 64, 1, 1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 64, 1, 1, 3));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 64, 1, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 64, 1, 1, -1));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 64, 0, 1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 64, -1, 1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 64, 1, 0, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 64, 1, -1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 4096, 1, 17, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 7, 1, 1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 15, 1, 2, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 127, 1, 16, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, 0, 1, 1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, -64, 1, 1, 32));
    }

    @Test
    @DisplayName("facade rejects memoryKiB above 4 GiB before allocating anything")
    void facadeMemoryUpperBound()
    {
        byte[] password = utf8("pw");
        byte[] salt = new byte[16];
        int limit = 4 * 1024 * 1024;
        assertEquals(limit, Argon2id.MAX_MEMORY_KIB);
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, limit + 1, 1, 1, 32));
        assertThrows(IllegalArgumentException.class, () -> Argon2id.hash(password, salt, Integer.MAX_VALUE, 1, 1, 32));
        assertThrows(IllegalArgumentException.class,
            () -> Argon2id.hash(password, salt, Integer.MAX_VALUE, Integer.MAX_VALUE, 16, Integer.MAX_VALUE));
    }

    @Test
    @DisplayName("facade rejects null password and salt")
    void facadeNulls()
    {
        assertThrows(NullPointerException.class, () -> Argon2id.hash(null, new byte[16], 64, 1, 1, 32));
        assertThrows(NullPointerException.class, () -> Argon2id.hash(new byte[1], null, 64, 1, 1, 32));
    }

    // ---------------------------------------------------------------------------------------------------------
    // Thread safety
    // ---------------------------------------------------------------------------------------------------------

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("parallel calls from several threads give identical results")
    void parallelCalls() throws Exception
    {
        byte[] password = utf8("password");
        byte[] salt = utf8("somesalt");
        byte[] expectedA = Argon2id.hash(password, salt, 4096, 2, 2, 32);
        byte[] expectedB = Argon2id.hash(utf8("otherpassword"), salt, 2048, 3, 1, 48);
        assertFalse(Arrays.equals(expectedA, expectedB));

        int threads = 4;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try
        {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<byte[][]>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++)
            {
                Callable<byte[][]> task = () -> {
                    ready.countDown();
                    start.await();
                    byte[][] results = new byte[6][];
                    for (int k = 0; k < results.length; k += 2)
                    {
                        results[k] = Argon2id.hash(password, salt, 4096, 2, 2, 32);
                        results[k + 1] = Argon2id.hash(utf8("otherpassword"), salt, 2048, 3, 1, 48);
                    }
                    return results;
                };
                futures.add(executor.submit(task));
            }
            ready.await();
            start.countDown();
            for (Future<byte[][]> future : futures)
            {
                byte[][] results = future.get(50, TimeUnit.SECONDS);
                for (int k = 0; k < results.length; k += 2)
                {
                    assertArrayEquals(expectedA, results[k]);
                    assertArrayEquals(expectedB, results[k + 1]);
                }
            }
        }
        finally
        {
            executor.shutdownNow();
        }
    }
}
