/*
 * Vendored from Bouncy Castle r1rv86v2 (org.bouncycastle.util.Pack), Bouncy Castle License (MIT-style);
 * see THIRD_PARTY_LICENSES. Changes: package; reduced to the methods used by the vendored Argon2/BLAKE2b
 * code (littleEndianToInt, littleEndianToLong, intToLittleEndian, longToLittleEndian, longToLittleEndian_Low);
 * the method bodies are copied verbatim; class is package-private; redundant (long) casts in
 * littleEndianToLong(byte[], int) kept verbatim with @SuppressWarnings("cast"); class-level
 * @SuppressWarnings("UnnecessaryParentheses") (Error Prone style check).
 */
package de.mcaseserver.web.crypto.argon2;

/**
 * Utility methods for converting byte arrays into ints and longs, and back again.
 */
@SuppressWarnings("UnnecessaryParentheses") // parentheses kept verbatim from upstream
abstract class Pack
{
    public static void intToLittleEndian(int n, byte[] bs, int off)
    {
        bs[off] = (byte)(n);
        bs[++off] = (byte)(n >>> 8);
        bs[++off] = (byte)(n >>> 16);
        bs[++off] = (byte)(n >>> 24);
    }

    public static void intToLittleEndian(int[] ns, byte[] bs, int off)
    {
        for (int i = 0; i < ns.length; ++i)
        {
            intToLittleEndian(ns[i], bs, off);
            off += 4;
        }
    }

    public static int littleEndianToInt(byte[] bs, int off)
    {
        int n = bs[off] & 0xff;
        n |= (bs[++off] & 0xff) << 8;
        n |= (bs[++off] & 0xff) << 16;
        n |= bs[++off] << 24;
        return n;
    }

    @SuppressWarnings("cast")
    public static long littleEndianToLong(byte[] bs, int off)
    {
        int lo = littleEndianToInt(bs, off);
        int hi = littleEndianToInt(bs, off + 4);
        return ((long)(hi & 0xffffffffL) << 32) | (long)(lo & 0xffffffffL);
    }

    public static void littleEndianToLong(byte[] bs, int off, long[] ns)
    {
        for (int i = 0; i < ns.length; ++i)
        {
            ns[i] = littleEndianToLong(bs, off);
            off += 8;
        }
    }

    public static void longToLittleEndian(long n, byte[] bs, int off)
    {
        intToLittleEndian((int)(n & 0xffffffffL), bs, off);
        intToLittleEndian((int)(n >>> 32), bs, off + 4);
    }

    public static void longToLittleEndian(long[] ns, byte[] bs, int off)
    {
        for (int i = 0; i < ns.length; ++i)
        {
            longToLittleEndian(ns[i], bs, off);
            off += 8;
        }
    }

    public static void longToLittleEndian(long[] ns, int nsOff, int nsLen, byte[] bs, int bsOff)
    {
        for (int i = 0; i < nsLen; ++i)
        {
            longToLittleEndian(ns[nsOff + i], bs, bsOff);
            bsOff += 8;
        }
    }

    public static void longToLittleEndian_Low(long n, byte[] bs, int off, int len)
    {
//        assert 1 <= len && len <= 8;

        bs[off] = (byte)n;
        for (int i = 1; i < len; ++i)
        {
            n >>>= 8;
            bs[off + i] = (byte)n;
        }
    }
}
