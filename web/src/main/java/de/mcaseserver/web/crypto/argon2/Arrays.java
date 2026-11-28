/*
 * Vendored from Bouncy Castle r1rv86v2 (org.bouncycastle.util.Arrays), Bouncy Castle License (MIT-style);
 * see THIRD_PARTY_LICENSES. Changes: package; reduced to clone(byte[]), clear(byte[]), fill(byte[], byte)
 * and fill(long[], long) (bodies verbatim); removed the other imports and methods; class is package-private.
 */
package de.mcaseserver.web.crypto.argon2;

/**
 * General array utilities.
 */
final class Arrays
{
    private Arrays()
    {
        // static class, hide constructor
    }

    public static void fill(byte[] a, byte val)
    {
        java.util.Arrays.fill(a, val);
    }

    public static void fill(long[] a, long val)
    {
        java.util.Arrays.fill(a, val);
    }

    public static byte[] clone(byte[] data)
    {
        return null == data ? null : data.clone();
    }

    /**
     * Fill input array by zeros
     *
     * @param data input array
     */
    public static void clear(byte[] data)
    {
        if (null != data)
        {
            java.util.Arrays.fill(data, (byte)0x00);
        }
    }
}
