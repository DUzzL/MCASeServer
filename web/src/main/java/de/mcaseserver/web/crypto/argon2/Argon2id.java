package de.mcaseserver.web.crypto.argon2;

import java.util.Objects;

/**
 * Argon2id (RFC 9106, version 0x13) password hashing.
 *
 * <p>The implementation is a vendored subset of Bouncy Castle (release r1rv86v2), see
 * {@code THIRD_PARTY_LICENSES}. This facade validates the cost parameters and is safe to call from several
 * threads at once: every call uses its own generator and working memory.
 *
 * <p>The password array is passed to the generator as is; it is neither copied nor modified, so the caller
 * stays responsible for zeroing it. The builder and parameter copies of the salt and the working memory blocks are zeroed
 * before returning.
 */
public final class Argon2id
{
    /** Minimum salt length in bytes. */
    public static final int MIN_SALT_LENGTH = 8;

    /** Minimum output length in bytes. */
    public static final int MIN_OUTPUT_LENGTH = 4;

    /** Maximum degree of parallelism (lanes). */
    public static final int MAX_PARALLELISM = 16;

    /** Maximum memory cost in KiB (4 GiB). */
    public static final int MAX_MEMORY_KIB = 4 * 1024 * 1024;

    private Argon2id()
    {
    }

    /**
     * Computes an Argon2id hash (version 0x13) without secret key and associated data.
     *
     * @param password     the password bytes (typically UTF-8); not copied and not modified
     * @param salt         the salt, at least {@value #MIN_SALT_LENGTH} bytes
     * @param memoryKiB    memory cost in KiB, at least {@code 8 * parallelism} and at most {@value #MAX_MEMORY_KIB}
     * @param iterations   number of passes, at least 1
     * @param parallelism  number of lanes, 1 to {@value #MAX_PARALLELISM}
     * @param outputLength tag length in bytes, at least {@value #MIN_OUTPUT_LENGTH}
     * @return the raw hash of {@code outputLength} bytes
     * @throws IllegalArgumentException if a cost parameter is out of range or the salt/output length is too small
     * @throws NullPointerException     if {@code password} or {@code salt} is null
     */
    public static byte[] hash(byte[] password, byte[] salt, int memoryKiB, int iterations, int parallelism,
                              int outputLength)
    {
        Objects.requireNonNull(password, "password");
        Objects.requireNonNull(salt, "salt");
        if (salt.length < MIN_SALT_LENGTH)
        {
            throw new IllegalArgumentException("salt must be at least " + MIN_SALT_LENGTH + " bytes");
        }
        if (outputLength < MIN_OUTPUT_LENGTH)
        {
            throw new IllegalArgumentException("outputLength must be at least " + MIN_OUTPUT_LENGTH);
        }
        if (parallelism < 1 || parallelism > MAX_PARALLELISM)
        {
            throw new IllegalArgumentException("parallelism must be in 1.." + MAX_PARALLELISM);
        }
        if (iterations < 1)
        {
            throw new IllegalArgumentException("iterations must be at least 1");
        }
        if (memoryKiB < 8 * parallelism)
        {
            throw new IllegalArgumentException("memoryKiB must be at least 8 * parallelism");
        }
        if (memoryKiB > MAX_MEMORY_KIB)
        {
            throw new IllegalArgumentException("memoryKiB must be at most " + MAX_MEMORY_KIB);
        }

        Argon2Parameters.Builder builder = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(iterations)
            .withMemoryAsKB(memoryKiB)
            .withParallelism(parallelism)
            .withSalt(salt);
        Argon2Parameters parameters = builder.build();
        try
        {
            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(parameters);
            byte[] out = new byte[outputLength];
            generator.generateBytes(password, out);
            return out;
        }
        finally
        {
            parameters.clear();
            builder.clear();
        }
    }
}
