package de.mcaseserver.core.version;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Immutable map from the minimum DataVersion an implementation applies to onto that implementation. A lookup returns
 * the implementation registered for the highest minimum version that is not above the requested one ("floor lookup"),
 * like MCA Selector's {@code VersionHandler}.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.VersionHandler), MIT License.
 *
 * @param <T> implementation type
 */
public final class VersionRegistry<T> {
	private final int[] versions;
	private final List<T> implementations;

	private VersionRegistry(int[] versions, List<T> implementations) {
		this.versions = versions;
		this.implementations = implementations;
	}

	/** Creates a registry from a map of minimum DataVersion to implementation. */
	public static <T> VersionRegistry<T> of(Map<Integer, ? extends T> entries) {
		TreeMap<Integer, T> sorted = new TreeMap<>();
		for (Map.Entry<Integer, ? extends T> entry : entries.entrySet()) {
			sorted.put(Objects.requireNonNull(entry.getKey(), "version"),
					Objects.requireNonNull(entry.getValue(), "implementation"));
		}
		int[] versions = new int[sorted.size()];
		int i = 0;
		for (Integer version : sorted.keySet()) {
			versions[i++] = version;
		}
		return new VersionRegistry<>(versions, List.copyOf(sorted.values()));
	}

	public static <T> Builder<T> builder() {
		return new Builder<>();
	}

	/**
	 * Returns the implementation for a DataVersion, or {@code null} if the DataVersion is below the lowest registered
	 * minimum version.
	 */
	public T get(int dataVersion) {
		int pos = Arrays.binarySearch(versions, dataVersion);
		if (pos < 0) {
			pos = -pos - 2;
		}
		return pos < 0 ? null : implementations.get(pos);
	}

	public int size() {
		return versions.length;
	}

	/** Registered minimum versions in ascending order. */
	public int[] minVersions() {
		return versions.clone();
	}

	/** All implementations in ascending order of their minimum version. */
	public List<T> implementations() {
		return implementations;
	}

	/** Returns a registry with the same minimum versions and every implementation transformed. */
	public <R> VersionRegistry<R> map(Function<? super T, ? extends R> mapper) {
		List<R> mapped = implementations.stream().<R>map(mapper).toList();
		for (R value : mapped) {
			Objects.requireNonNull(value, "mapped implementation");
		}
		return new VersionRegistry<>(versions, mapped);
	}

	/** Collects registrations; each minimum version may be registered once. */
	public static final class Builder<T> {
		private final TreeMap<Integer, T> entries = new TreeMap<>();

		private Builder() {
		}

		public Builder<T> register(int minDataVersion, T implementation) {
			Objects.requireNonNull(implementation, "implementation");
			if (entries.putIfAbsent(minDataVersion, implementation) != null) {
				throw new IllegalArgumentException("DataVersion " + minDataVersion + " registered twice");
			}
			return this;
		}

		public VersionRegistry<T> build() {
			return of(entries);
		}
	}
}
