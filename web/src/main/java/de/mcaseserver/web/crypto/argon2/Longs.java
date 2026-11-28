/*
 * Vendored from Bouncy Castle r1rv86v2 (org.bouncycastle.util.Longs), Bouncy Castle License (MIT-style);
 * see THIRD_PARTY_LICENSES. Changes: package; reduced to compareUnsigned and rotateRight (bodies verbatim);
 * removed the org.bouncycastle.math.raw.Nat import and all other methods; class is package-private.
 */
package de.mcaseserver.web.crypto.argon2;

/**
 * Utility methods and constants for longs.
 */
class Longs
{
    public static int compareUnsigned(long x, long y)
    {
        return Long.compareUnsigned(x, y);
    }

    public static long rotateRight(long i, int distance)
    {
        return Long.rotateRight(i, distance);
    }
}
