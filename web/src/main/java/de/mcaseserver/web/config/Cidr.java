package de.mcaseserver.web.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * An IPv4 or IPv6 network in CIDR notation ({@code 10.0.0.0/8}, {@code fd00::/8}) or a single host address.
 *
 * <p>Parsing never performs DNS lookups: only literal addresses are accepted. IPv4 literals must be strict
 * dotted-decimal quads without leading zeros (so {@code 010.0.0.1} and {@code 127.1} are rejected, because
 * their meaning differs between parsers). IPv6 literals must not carry a zone ({@code %eth0}).</p>
 *
 * <p><b>IPv4-mapped IPv6 addresses</b> ({@code ::ffff:a.b.c.d}) are normalised to plain IPv4 by the JDK, both when
 * parsing and for addresses passed to {@link #contains(InetAddress)}. Consequently a client that connects over a
 * dual-stack socket as {@code ::ffff:10.1.2.3} matches the IPv4 rule {@code 10.0.0.0/8}. A mapped CIDR is
 * interpreted in IPv4 space: {@code ::ffff:10.0.0.0/104} equals {@code 10.0.0.0/8}. A mapped network with a prefix
 * shorter than 96 is rejected as ambiguous. A mapped address never matches an IPv6 rule such as {@code ::/0},
 * and an IPv4 rule never matches a genuine IPv6 address.</p>
 *
 * @param network      network address with all host bits cleared
 * @param prefixLength number of leading bits that must match, 0..32 for IPv4 and 0..128 for IPv6
 */
public record Cidr(InetAddress network, int prefixLength) {
	private static final Pattern IPV4 = Pattern.compile(
		"(0|[1-9][0-9]{0,2})[.](0|[1-9][0-9]{0,2})[.](0|[1-9][0-9]{0,2})[.](0|[1-9][0-9]{0,2})");
	private static final Pattern IPV6_CHARS = Pattern.compile("[0-9a-fA-F:.]+");
	private static final Pattern PREFIX = Pattern.compile("[0-9]{1,3}");

	/**
	 * Creates a CIDR; host bits of {@code network} are cleared.
	 *
	 * @throws IllegalArgumentException if the prefix length does not fit the address family
	 */
	public Cidr {
		byte[] addr = network.getAddress();
		if (prefixLength < 0 || prefixLength > addr.length * 8) {
			throw new IllegalArgumentException("prefix length out of range: " + prefixLength);
		}
		byte[] masked = mask(addr, prefixLength);
		try {
			network = InetAddress.getByAddress(masked);
		} catch (UnknownHostException e) {
			throw new IllegalArgumentException("invalid address length", e);
		}
	}

	/**
	 * Parses {@code address} or {@code address/prefix}. A bare address means a host route (/32 or /128).
	 *
	 * @throws IllegalArgumentException if the text is not a valid literal address or CIDR
	 */
	public static Cidr parse(String text) {
		if (text == null) {
			throw new IllegalArgumentException("address is null");
		}
		String addressPart = text;
		Integer prefix = null;
		int slash = text.indexOf('/');
		if (slash >= 0) {
			addressPart = text.substring(0, slash);
			String prefixPart = text.substring(slash + 1);
			if (!PREFIX.matcher(prefixPart).matches()) {
				throw new IllegalArgumentException("invalid prefix length");
			}
			prefix = Integer.parseInt(prefixPart);
		}
		boolean literalV6 = addressPart.indexOf(':') >= 0;
		InetAddress address = parseLiteral(addressPart);
		boolean isV4 = address.getAddress().length == 4;
		int max = isV4 ? 32 : 128;
		int effective;
		if (prefix == null) {
			effective = max;
		} else if (isV4 && literalV6) {
			// IPv4-mapped IPv6 notation: the prefix is counted in IPv6 space.
			if (prefix < 96 || prefix > 128) {
				throw new IllegalArgumentException("prefix of an IPv4-mapped network must be 96..128");
			}
			effective = prefix - 96;
		} else {
			effective = prefix;
		}
		return new Cidr(address, effective);
	}

	/**
	 * Parses a literal IPv4 or IPv6 address without any name resolution.
	 *
	 * @throws IllegalArgumentException if the text is not a literal address
	 */
	public static InetAddress parseLiteral(String text) {
		if (text == null || text.isEmpty()) {
			throw new IllegalArgumentException("address is empty");
		}
		if (text.indexOf(':') >= 0) {
			if (!IPV6_CHARS.matcher(text).matches()) {
				throw new IllegalArgumentException("invalid IPv6 address");
			}
		} else if (!IPV4.matcher(text).matches()) {
			throw new IllegalArgumentException("invalid IPv4 address");
		}
		try {
			return InetAddress.ofLiteral(text);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("invalid IP address literal", e);
		}
	}

	/**
	 * Tests whether {@code address} lies inside this network. Addresses of a different family never match.
	 * See the class comment for IPv4-mapped IPv6 handling.
	 */
	public boolean contains(InetAddress address) {
		if (address == null) {
			return false;
		}
		byte[] candidate = address.getAddress();
		byte[] net = network.getAddress();
		if (candidate.length != net.length) {
			return false;
		}
		int fullBytes = prefixLength / 8;
		for (int i = 0; i < fullBytes; i++) {
			if (candidate[i] != net[i]) {
				return false;
			}
		}
		int remainder = prefixLength % 8;
		if (remainder == 0) {
			return true;
		}
		int maskBits = (0xFF00 >> remainder) & 0xFF;
		return (candidate[fullBytes] & maskBits) == (net[fullBytes] & maskBits);
	}

	@Override
	public String toString() {
		return network.getHostAddress() + "/" + prefixLength;
	}

	private static byte[] mask(byte[] addr, int prefixLength) {
		byte[] out = addr.clone();
		int fullBytes = prefixLength / 8;
		int remainder = prefixLength % 8;
		for (int i = fullBytes; i < out.length; i++) {
			if (i == fullBytes && remainder != 0) {
				out[i] = (byte) (out[i] & ((0xFF00 >> remainder) & 0xFF));
			} else {
				out[i] = 0;
			}
		}
		return out;
	}
}
