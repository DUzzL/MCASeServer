package de.mcaseserver.core.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LazyResourceTest {
	private static final String EXISTING = "/mcaseserver/mapping/color_properties.json";

	@Test
	void missingResourceNamesThePath() {
		LazyResource<String> resource = new LazyResource<>("/mcaseserver/mapping/nope.json", LazyResourceTest.class,
				reader -> "never");
		ColorMappingLoadException first = assertThrows(ColorMappingLoadException.class, resource::get);
		assertTrue(first.getMessage().contains("/mcaseserver/mapping/nope.json"), first.getMessage());
		// every later access fails the same way, never with a different error
		ColorMappingLoadException second = assertThrows(ColorMappingLoadException.class, resource::get);
		assertEquals(first.getMessage(), second.getMessage());
	}

	@Test
	void invalidContentIsReportedWithThePathAndTheCause() {
		LazyResource<ColorTable> resource = new LazyResource<>(EXISTING, LazyResourceTest.class, ColorTable::parse);
		ColorMappingLoadException e = assertThrows(ColorMappingLoadException.class, resource::get);
		assertTrue(e.getMessage().contains(EXISTING), e.getMessage());
		assertInstanceOf(IOException.class, e.getCause());
	}

	@Test
	void parserFailuresAreWrapped() {
		LazyResource<String> resource = new LazyResource<>(EXISTING, LazyResourceTest.class, reader -> {
			throw new IllegalStateException("bad data");
		});
		ColorMappingLoadException e = assertThrows(ColorMappingLoadException.class, resource::get);
		assertTrue(e.getMessage().contains("bad data"), e.getMessage());
		assertTrue(e.getMessage().contains(EXISTING), e.getMessage());
	}

	@Test
	void loadsOnceUnderConcurrentAccess() throws Exception {
		AtomicInteger parses = new AtomicInteger();
		LazyResource<Object> resource = new LazyResource<>(EXISTING, LazyResourceTest.class, reader -> {
			parses.incrementAndGet();
			return new Object();
		});
		int threads = 16;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			List<Future<Object>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				Callable<Object> task = () -> {
					start.await();
					return resource.get();
				};
				futures.add(pool.submit(task));
			}
			start.countDown();
			Object first = futures.get(0).get();
			for (Future<Object> future : futures) {
				assertSame(first, future.get());
			}
		} finally {
			pool.shutdownNow();
		}
		assertEquals(1, parses.get());
	}

	@Test
	void concurrentFailureIsReportedToEveryThread() throws Exception {
		LazyResource<Object> resource = new LazyResource<>("/mcaseserver/mapping/nope.json", LazyResourceTest.class,
				reader -> "never");
		ExecutorService pool = Executors.newFixedThreadPool(8);
		try {
			List<Future<Object>> futures = new ArrayList<>();
			for (int i = 0; i < 8; i++) {
				futures.add(pool.submit(resource::get));
			}
			for (Future<Object> future : futures) {
				Exception e = assertThrows(java.util.concurrent.ExecutionException.class, future::get);
				assertInstanceOf(ColorMappingLoadException.class, e.getCause());
			}
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void invalidJsonStructureIsRejected() {
		for (String json : List.of("", "[]", "{}", "{\"states\":{},\"colors\":{},\"tints\":{}}",
				"{\"states\":{\"waterlogged\":{\"true\":1}},\"colors\":{\"a\":\"zz\"},\"tints\":{}}", "not json")) {
			assertThrows(IOException.class, () -> ColorTable.parse(new java.io.StringReader(json)), json);
		}
	}
}
