package de.mcaseserver.core.selection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.StringReader;
import org.junit.jupiter.api.Test;

class SelectionCsvRegionLimitTest {

	@Test
	void distinctRegionsAreCapped() throws Exception {
		SelectionCsv.Limits limits = new SelectionCsv.Limits(1000, 128, 3);
		assertEquals(3, SelectionCsv.read(new StringReader("0;0;0;0\n1;0;32;0\n2;0;64;0\n0;0;1;0\n"), limits)
				.storedRegionCount());
		SelectionFormatException ex = assertThrows(SelectionFormatException.class,
				() -> SelectionCsv.read(new StringReader("0;0\n1;0\n2;0\n3;0\n"), limits));
		assertEquals(4, ex.lineNumber());
	}

	@Test
	void defaultRegionCap() {
		assertEquals(100_000, SelectionCsv.Limits.DEFAULT.maxRegions());
		assertEquals(100_000, new SelectionCsv.Limits(10, 10).maxRegions());
		assertThrows(IllegalArgumentException.class, () -> new SelectionCsv.Limits(10, 10, 0));
	}
}
