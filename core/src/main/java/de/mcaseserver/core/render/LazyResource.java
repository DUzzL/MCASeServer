package de.mcaseserver.core.render;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;

/**
 * A class path resource that is parsed on first use. Loading is thread-safe and happens at most once; a failure is
 * remembered and rethrown as {@link ColorMappingLoadException} naming the resource, so it never turns into a
 * {@code NoClassDefFoundError} or a {@code NullPointerException} later.
 */
final class LazyResource<T> {

	@FunctionalInterface
	interface Parser<T> {
		T parse(Reader reader) throws IOException;
	}

	private final String path;
	private final Class<?> anchor;
	private final Parser<T> parser;
	private volatile T value;
	private ColorMappingLoadException failure;

	/**
	 * @param path   absolute class path location, e.g. {@code /mcaseserver/mapping/color_properties.json}
	 * @param anchor class whose class loader is used to find the resource
	 */
	LazyResource(String path, Class<?> anchor, Parser<T> parser) {
		this.path = path;
		this.anchor = anchor;
		this.parser = parser;
	}

	String path() {
		return path;
	}

	T get() {
		T current = value;
		if (current != null) {
			return current;
		}
		synchronized (this) {
			if (value != null) {
				return value;
			}
			if (failure != null) {
				throw new ColorMappingLoadException(failure.getMessage(), failure);
			}
			try {
				value = load();
			} catch (ColorMappingLoadException e) {
				failure = e;
				throw e;
			}
			return value;
		}
	}

	private T load() {
		try (InputStream in = anchor.getResourceAsStream(path)) {
			if (in == null) {
				throw new ColorMappingLoadException("colour table resource is missing: " + path);
			}
			try (Reader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
				T parsed = parser.parse(reader);
				if (parsed == null) {
					throw new ColorMappingLoadException("colour table resource is empty: " + path);
				}
				return parsed;
			}
		} catch (IOException | RuntimeException | LinkageError e) {
			if (e instanceof ColorMappingLoadException load) {
				throw load;
			}
			throw new ColorMappingLoadException("cannot load colour table resource " + path + ": " + e, e);
		}
	}
}
