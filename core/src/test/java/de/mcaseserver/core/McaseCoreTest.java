package de.mcaseserver.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class McaseCoreTest {
	@Test
	void versionTagMatchesDataVersion() {
		assertEquals("dv5023", McaseCore.VERSION_TAG);
	}

	// Smoke test that the jqwik engine runs on this JUnit platform version.
	@Property(tries = 50)
	boolean propertyEngineRuns(@ForAll @IntRange(min = 0, max = 1000) int value) {
		return value >= 0;
	}
}
