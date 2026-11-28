package de.mcaseserver.core.version;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import de.mcaseserver.core.nbt.CompoundTag;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VersionRegistryTest {

	private static VersionRegistry<String> registry() {
		// registered out of order on purpose
		return VersionRegistry.<String>builder().register(2844, "b").register(2834, "a").register(5009, "c").build();
	}

	@Test
	void floorLookup() {
		VersionRegistry<String> registry = registry();
		assertNull(registry.get(0));
		assertNull(registry.get(2833));
		assertEquals("a", registry.get(2834));
		assertEquals("a", registry.get(2843));
		assertEquals("b", registry.get(2844));
		assertEquals("b", registry.get(5008));
		assertEquals("c", registry.get(5009));
		assertEquals("c", registry.get(5023));
		assertEquals("c", registry.get(Integer.MAX_VALUE));
		assertNull(registry.get(Integer.MIN_VALUE));
	}

	@Test
	void emptyRegistryAlwaysReturnsNull() {
		VersionRegistry<String> empty = VersionRegistry.<String>builder().build();
		assertNull(empty.get(5000));
		assertEquals(0, empty.size());
	}

	@Test
	void singleEntryRegistry() {
		VersionRegistry<String> single = VersionRegistry.of(Map.of(100, "x"));
		assertNull(single.get(99));
		assertEquals("x", single.get(100));
		assertEquals("x", single.get(101));
	}

	@Test
	void ofCopiesTheMap() {
		Map<Integer, String> source = new HashMap<>();
		source.put(10, "a");
		VersionRegistry<String> registry = VersionRegistry.of(source);
		source.put(5, "z");
		source.put(10, "changed");
		assertEquals("a", registry.get(10));
		assertNull(registry.get(5));
	}

	@Test
	void duplicateAndNullRegistrationsAreRejected() {
		VersionRegistry.Builder<String> builder = VersionRegistry.<String>builder().register(1, "a");
		assertThrows(IllegalArgumentException.class, () -> builder.register(1, "b"));
		assertThrows(NullPointerException.class, () -> builder.register(2, null));
	}

	@Test
	void exposesSortedVersionsAndIsImmutable() {
		VersionRegistry<String> registry = registry();
		assertEquals(List.of("a", "b", "c"), registry.implementations());
		assertEquals(3, registry.size());
		int[] versions = registry.minVersions();
		assertEquals(2834, versions[0]);
		assertEquals(5009, versions[2]);
		versions[0] = 0;
		assertEquals(2834, registry.minVersions()[0]);
		List<String> implementations = registry.implementations();
		assertThrows(UnsupportedOperationException.class, () -> implementations.add("d"));
	}

	@Test
	void mapKeepsTheVersions() {
		VersionRegistry<Integer> lengths = registry().map(s -> s.length() + 10);
		assertEquals(11, lengths.get(2900));
		assertNull(lengths.get(1));
		assertEquals(3, lengths.size());
	}

	@Test
	void dataVersionIsReadFromRootThenLevelThenDefault() {
		CompoundTag root = new CompoundTag();
		assertEquals(DataVersions.UNKNOWN, DataVersions.of(root));
		assertEquals(100, DataVersions.of(null));

		CompoundTag level = new CompoundTag();
		level.putInt("DataVersion", 1343);
		root.put("Level", level);
		assertEquals(1343, DataVersions.of(root));

		root.putInt("DataVersion", 2975);
		assertEquals(2975, DataVersions.of(root));

		CompoundTag levelWithoutVersion = new CompoundTag();
		levelWithoutVersion.put("Level", new CompoundTag());
		assertEquals(100, DataVersions.of(levelWithoutVersion));

		CompoundTag wrongType = new CompoundTag();
		wrongType.putString("DataVersion", "2975");
		assertEquals(100, DataVersions.of(wrongType));
		assertEquals(100, DataVersions.MIN_RENDER_DATA_VERSION);
	}
}
