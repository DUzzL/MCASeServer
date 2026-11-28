package de.mcaseserver.web.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** Number accessors of {@link JsonBody}: integral values only, range checks, JavaScript-safe long range. */
class JsonBodyTest {
	private static JsonBody body(String json) throws JsonBody.Malformed {
		return JsonBody.parse(json.getBytes(StandardCharsets.UTF_8));
	}

	@Test
	void integerAcceptsIntegralNumbersInRange() throws Exception {
		JsonBody b = body("{\"a\":5,\"b\":-7,\"c\":5.0,\"d\":1e2,\"e\":0,\"f\":-0,\"g\":2147483647,\"h\":-2147483648}");
		assertEquals(5, b.integer("a", -10, 10));
		assertEquals(-7, b.integer("b", -10, 10));
		assertEquals(5, b.integer("c", -10, 10), "5.0 is integral");
		assertEquals(100, b.integer("d", 0, 1000), "an exponent form of an integral value");
		assertEquals(0, b.integer("e", -1, 1));
		assertEquals(0, b.integer("f", -1, 1));
		assertEquals(Integer.MAX_VALUE, b.integer("g", Integer.MIN_VALUE, Integer.MAX_VALUE));
		assertEquals(Integer.MIN_VALUE, b.integer("h", Integer.MIN_VALUE, Integer.MAX_VALUE));
	}

	@Test
	void integerRefusesNonIntegralOutOfRangeAndWrongTypes() throws Exception {
		JsonBody b = body("{\"frac\":5.5,\"tiny\":0.0000001,\"big\":2147483648,\"neg\":-2147483649,"
				+ "\"huge\":1e400,\"str\":\"5\",\"bool\":true,\"nul\":null,\"arr\":[5],\"obj\":{\"x\":5},\"high\":11,\"low\":-11}");
		for (String name : new String[] {"frac", "tiny", "big", "neg", "huge", "str", "bool", "nul", "arr", "obj", "high",
				"low", "missing"}) {
			assertNull(b.integer(name, -10, 10), name);
		}
		assertNull(b.integer("big", Integer.MIN_VALUE, Integer.MAX_VALUE));
		assertNull(b.integer("neg", Integer.MIN_VALUE, Integer.MAX_VALUE));
	}

	@Test
	void integerBoundsAreInclusive() throws Exception {
		JsonBody b = body("{\"lo\":-10,\"hi\":10}");
		assertEquals(-10, b.integer("lo", -10, 10));
		assertEquals(10, b.integer("hi", -10, 10));
		assertNull(b.integer("lo", -9, 10));
		assertNull(b.integer("hi", -10, 9));
	}

	@Test
	void anAbsurdExponentIsRefusedWithoutHanging() throws Exception {
		JsonBody b = body("{\"a\":1e999999999,\"b\":-1e999999999,\"c\":1e-999999999}");
		assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
			assertNull(b.integer("a", Integer.MIN_VALUE, Integer.MAX_VALUE));
			assertNull(b.integer("b", Integer.MIN_VALUE, Integer.MAX_VALUE));
			assertNull(b.integer("c", Integer.MIN_VALUE, Integer.MAX_VALUE));
			assertNull(b.longValue("a", 0, Long.MAX_VALUE));
			assertNull(b.longValue("c", 0, Long.MAX_VALUE));
		});
	}

	@Test
	void longValueAcceptsIntegralNumbersUpToTwoToThe53() throws Exception {
		long limit = 1L << 53;
		JsonBody b = body("{\"a\":1,\"b\":" + limit + ",\"c\":" + -limit + ",\"d\":3e3,\"e\":12.0}");
		assertEquals(1L, b.longValue("a", 1, Long.MAX_VALUE));
		assertEquals(limit, b.longValue("b", 0, Long.MAX_VALUE));
		assertEquals(-limit, b.longValue("c", -limit, 0));
		assertEquals(3000L, b.longValue("d", 0, Long.MAX_VALUE));
		assertEquals(12L, b.longValue("e", 0, Long.MAX_VALUE));
	}

	@Test
	void longValueRefusesAboveTwoToThe53AndNonIntegral() throws Exception {
		long limit = 1L << 53;
		JsonBody b = body("{\"over\":" + (limit + 1) + ",\"under\":" + (-limit - 1) + ",\"max\":" + Long.MAX_VALUE
				+ ",\"beyond\":9223372036854775808,\"frac\":1.5,\"str\":\"7\",\"bool\":false,\"nul\":null}");
		for (String name : new String[] {"over", "under", "max", "beyond", "frac", "str", "bool", "nul", "missing"}) {
			assertNull(b.longValue(name, Long.MIN_VALUE + 1, Long.MAX_VALUE), name);
		}
	}

	@Test
	void longValueChecksTheRequestedRange() throws Exception {
		JsonBody b = body("{\"zero\":0,\"one\":1,\"neg\":-1}");
		assertNull(b.longValue("zero", 1, 100), "an upload size of 0 is not accepted");
		assertEquals(1L, b.longValue("one", 1, 100));
		assertNull(b.longValue("neg", 0, 100));
		assertNull(b.longValue("one", 2, 100));
	}

	@Test
	void longValueRefusesLongMinValue() throws Exception {
		JsonBody b = body("{\"n\":-9223372036854775808}");
		assertNull(b.longValue("n", Long.MIN_VALUE, Long.MAX_VALUE));
	}

	@Test
	void stringAndBooleanAccessorsAreStrict() throws Exception {
		JsonBody b = body("{\"s\":\"abc\",\"n\":5,\"t\":true,\"f\":false,\"q\":\"true\"}");
		assertEquals("abc", b.string("s", 3));
		assertNull(b.string("s", 2), "too long");
		assertNull(b.string("n", 10), "a number is not a string");
		assertTrue(b.bool("t"));
		assertFalse(b.bool("f"));
		assertFalse(b.bool("q"), "the string \"true\" is not a boolean");
		assertFalse(b.bool("missing"));
		assertTrue(b.has("s"));
		assertFalse(b.has("missing"));
	}

	@Test
	void malformedBodiesAreRefused() {
		for (String json : new String[] {"", "[]", "5", "null", "{\"a\":}", "{\"a\":1} x", "{'a':1}", "{a:1}",
				"{\"a\":[[[[[[[[[[1]]]]]]]]]]}"}) {
			assertThrows(JsonBody.Malformed.class, () -> body(json), json);
		}
	}
}
