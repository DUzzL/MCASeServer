package de.mcaseserver.web.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;

/** The connection limit counts IPv6 clients per /64 and IPv4 clients per address. */
class PanelHttpServerLimitKeyTest {
	private static InetAddress ip(String literal) {
		return InetAddress.ofLiteral(literal);
	}

	@Test
	void ipv4AddressesAreTheirOwnKey() {
		InetAddress a = ip("203.0.113.7");
		assertSame(a, PanelHttpServer.limitKey(a));
		assertNotEquals(PanelHttpServer.limitKey(ip("203.0.113.7")), PanelHttpServer.limitKey(ip("203.0.113.8")));
		assertEquals(PanelHttpServer.limitKey(ip("203.0.113.7")), PanelHttpServer.limitKey(ip("203.0.113.7")));
	}

	@Test
	void addressesInTheSameSlash64ShareAKey() {
		InetAddress first = PanelHttpServer.limitKey(ip("2001:db8:1:2::1"));
		assertEquals(first, PanelHttpServer.limitKey(ip("2001:db8:1:2::2")));
		assertEquals(first, PanelHttpServer.limitKey(ip("2001:db8:1:2:ffff:ffff:ffff:ffff")));
		assertEquals(first, PanelHttpServer.limitKey(ip("2001:db8:1:2:abcd:1234:5678:9abc")));
		assertEquals(first, PanelHttpServer.limitKey(ip("2001:db8:1:2::")));
	}

	@Test
	void addressesInDifferentSlash64sHaveDifferentKeys() {
		InetAddress base = PanelHttpServer.limitKey(ip("2001:db8:1:2::1"));
		assertNotEquals(base, PanelHttpServer.limitKey(ip("2001:db8:1:3::1")), "last bit of the /64 prefix");
		assertNotEquals(base, PanelHttpServer.limitKey(ip("2001:db8:1:12::1")));
		assertNotEquals(base, PanelHttpServer.limitKey(ip("2001:db8:2:2::1")));
		assertNotEquals(base, PanelHttpServer.limitKey(ip("2001:db9:1:2::1")));
		assertNotEquals(base, PanelHttpServer.limitKey(ip("3001:db8:1:2::1")));
	}

	@Test
	void theKeyIsThePrefixWithAZeroInterfaceId() {
		InetAddress key = PanelHttpServer.limitKey(ip("2001:db8:aaaa:bbbb:1:2:3:4"));
		assertEquals(ip("2001:db8:aaaa:bbbb::"), key);
		byte[] bytes = key.getAddress();
		for (int i = 8; i < 16; i++) {
			assertEquals(0, bytes[i], "byte " + i);
		}
	}

	@Test
	void theArgumentIsNotModified() {
		InetAddress original = ip("2001:db8:1:2:3:4:5:6");
		byte[] before = original.getAddress();
		PanelHttpServer.limitKey(original);
		assertArrayEquals(before, original.getAddress());
	}

	@Test
	void loopbackV6FallsIntoTheAllZeroPrefixKey() {
		InetAddress key = PanelHttpServer.limitKey(ip("::1"));
		assertEquals(ip("::"), key);
		assertEquals(key, PanelHttpServer.limitKey(ip("::2")));
	}
}
