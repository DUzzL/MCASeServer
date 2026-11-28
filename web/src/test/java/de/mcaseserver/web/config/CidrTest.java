package de.mcaseserver.web.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet4Address;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

class CidrTest {
	private static InetAddress ip(String literal) {
		return InetAddress.ofLiteral(literal);
	}

	@Test
	void ipv4Network() {
		Cidr c = Cidr.parse("10.0.0.0/8");
		assertEquals(8, c.prefixLength());
		assertTrue(c.contains(ip("10.0.0.0")));
		assertTrue(c.contains(ip("10.255.255.255")));
		assertTrue(c.contains(ip("10.1.2.3")));
		assertFalse(c.contains(ip("9.255.255.255")));
		assertFalse(c.contains(ip("11.0.0.0")));
	}

	@Test
	void hostBitsAreCleared() {
		assertEquals("10.0.0.0/8", Cidr.parse("10.1.2.3/8").toString());
		assertEquals(Cidr.parse("10.0.0.0/8"), Cidr.parse("10.9.9.9/8"));
		assertEquals("fd00:0:0:0:0:0:0:0/8", Cidr.parse("fdab::1/8").toString());
	}

	@Test
	void nonByteAlignedPrefix() {
		Cidr c = Cidr.parse("192.168.0.0/13");
		assertTrue(c.contains(ip("192.168.0.1")));
		assertTrue(c.contains(ip("192.175.255.255")));
		assertFalse(c.contains(ip("192.176.0.0")));
		assertFalse(c.contains(ip("192.167.255.255")));
		Cidr c1 = Cidr.parse("128.0.0.0/1");
		assertTrue(c1.contains(ip("255.255.255.255")));
		assertFalse(c1.contains(ip("127.255.255.255")));
		Cidr c7 = Cidr.parse("2.0.0.0/7");
		assertTrue(c7.contains(ip("3.255.255.255")));
		assertFalse(c7.contains(ip("4.0.0.0")));
	}

	@Test
	void ipv4EdgeMasks() {
		Cidr all = Cidr.parse("0.0.0.0/0");
		assertTrue(all.contains(ip("0.0.0.0")));
		assertTrue(all.contains(ip("255.255.255.255")));
		assertTrue(all.contains(ip("1.2.3.4")));
		assertFalse(all.contains(ip("::1")), "an IPv4 /0 never matches a genuine IPv6 address");

		Cidr host = Cidr.parse("192.0.2.1/32");
		assertTrue(host.contains(ip("192.0.2.1")));
		assertFalse(host.contains(ip("192.0.2.0")));
		assertFalse(host.contains(ip("192.0.2.2")));
		assertEquals(host, Cidr.parse("192.0.2.1"), "a bare address is a host route");
		assertEquals(32, Cidr.parse("192.0.2.1").prefixLength());
	}

	@Test
	void ipv6Network() {
		Cidr c = Cidr.parse("fd00::/8");
		assertTrue(c.contains(ip("fd00::1")));
		assertTrue(c.contains(ip("fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff")));
		assertFalse(c.contains(ip("fe00::")));
		assertFalse(c.contains(ip("fc00::")));
		Cidr doc = Cidr.parse("2001:db8::/32");
		assertTrue(doc.contains(ip("2001:db8:ffff::1")));
		assertFalse(doc.contains(ip("2001:db9::")));
		Cidr odd = Cidr.parse("2001:db8:8000::/33");
		assertTrue(odd.contains(ip("2001:db8:ffff::1")));
		assertFalse(odd.contains(ip("2001:db8:7fff::1")));
	}

	@Test
	void ipv6EdgeMasks() {
		Cidr all = Cidr.parse("::/0");
		assertTrue(all.contains(ip("::")));
		assertTrue(all.contains(ip("::1")));
		assertTrue(all.contains(ip("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff")));
		assertFalse(all.contains(ip("1.2.3.4")), "an IPv6 /0 never matches an IPv4 address");

		Cidr host = Cidr.parse("::1/128");
		assertTrue(host.contains(ip("::1")));
		assertFalse(host.contains(ip("::2")));
		assertFalse(host.contains(ip("::")));
		assertEquals(host, Cidr.parse("::1"));
		assertEquals(128, Cidr.parse("2001:db8::5").prefixLength());
	}

	@Test
	void jdkNormalizesIpv4MappedAddresses() {
		// Documented assumption: the JDK turns ::ffff:a.b.c.d into an Inet4Address everywhere.
		assertInstanceOf(Inet4Address.class, ip("::ffff:10.1.2.3"));
		assertInstanceOf(Inet4Address.class, ip("0:0:0:0:0:ffff:a01:203"));
	}

	@Test
	void ipv4MappedAddressesMatchIpv4RulesOnly() {
		InetAddress mapped = ip("::ffff:10.1.2.3");
		assertTrue(Cidr.parse("10.0.0.0/8").contains(mapped));
		assertTrue(Cidr.parse("10.1.2.3").contains(mapped));
		assertFalse(Cidr.parse("11.0.0.0/8").contains(mapped));
		assertFalse(Cidr.parse("::/0").contains(mapped), "mapped addresses are IPv4, not IPv6");
		assertFalse(Cidr.parse("::ffff:0:0/96").contains(ip("2001:db8::1")));
	}

	@Test
	void ipv4MappedNetworksAreInterpretedInIpv4Space() {
		assertEquals(Cidr.parse("10.0.0.0/8"), Cidr.parse("::ffff:10.0.0.0/104"));
		assertEquals(Cidr.parse("0.0.0.0/0"), Cidr.parse("::ffff:0:0/96"));
		assertEquals(Cidr.parse("1.2.3.4/32"), Cidr.parse("::ffff:1.2.3.4"));
		assertEquals(Cidr.parse("1.2.3.4/32"), Cidr.parse("::ffff:1.2.3.4/128"));
		assertTrue(Cidr.parse("::ffff:10.0.0.0/104").contains(ip("10.9.9.9")));
		// A mapped network shorter than /96 would cover more than IPv4 space and is ambiguous.
		assertThrows(IllegalArgumentException.class, () -> Cidr.parse("::ffff:10.0.0.0/64"));
		assertThrows(IllegalArgumentException.class, () -> Cidr.parse("::ffff:10.0.0.0/95"));
	}

	@Test
	void invalidInputIsRejected() {
		String[] invalid = {
			"", " ", "/", "/8", "1.2.3", "1.2.3.4.5", "256.1.1.1", "1.2.3.256", "01.2.3.4", "1.02.3.4", "127.1",
			"0x7f.0.0.1", "1.2.3.4/33", "1.2.3.4/-1", "1.2.3.4/", "1.2.3.4/8/8", "1.2.3.4/ 8", "1.2.3.4/abc",
			" 1.2.3.4", "1.2.3.4 ", "1.2.3.4/1000", "::1/129", "::/", "fe80::1%eth0", "g::1", "1:2:3:4:5:6:7:8:9",
			":::", "localhost", "example.com", "1.2.3.4.example.com", "[::1]", "::1/8x", "+1.2.3.4", "1.2.3.-4"
		};
		for (String text : invalid) {
			assertThrows(IllegalArgumentException.class, () -> Cidr.parse(text), "should reject '" + text + "'");
		}
		assertThrows(IllegalArgumentException.class, () -> Cidr.parse(null));
	}

	@Test
	void constructorValidatesPrefix() {
		assertThrows(IllegalArgumentException.class, () -> new Cidr(ip("1.2.3.4"), 33));
		assertThrows(IllegalArgumentException.class, () -> new Cidr(ip("::1"), 129));
		assertThrows(IllegalArgumentException.class, () -> new Cidr(ip("::1"), -1));
	}

	@Test
	void nullAddressIsNeverContained() {
		assertFalse(Cidr.parse("0.0.0.0/0").contains(null));
	}

	@Test
	void parseLiteralNeverResolvesNames() {
		assertThrows(IllegalArgumentException.class, () -> Cidr.parseLiteral("localhost"));
		assertThrows(IllegalArgumentException.class, () -> Cidr.parseLiteral(""));
		assertEquals(ip("127.0.0.1"), Cidr.parseLiteral("127.0.0.1"));
		assertEquals(ip("::1"), Cidr.parseLiteral("::1"));
	}
}
