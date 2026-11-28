package de.mcaseserver.web.security;

import static de.mcaseserver.web.security.ApiHarness.DIM;
import static de.mcaseserver.web.security.ApiHarness.chunks;
import static de.mcaseserver.web.security.ApiHarness.planBody;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import de.mcaseserver.core.txn.Transaction;
import de.mcaseserver.web.security.SecurityHarness.Event;
import de.mcaseserver.web.testsupport.ChunkRegions;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Messages of failed writes reach the panel and the audit log without absolute server paths. */
@Timeout(120)
class PathRedactionTest {
	private static final String MESSAGE = "cannot lock C:\\srv\\secret-mc\\world\\region\\r.0.0.mca and "
			+ "/home/operator/secret-mc/world/region/r.0.0.mca";

	@TempDir
	Path dir;
	ApiHarness a;

	@BeforeEach
	void setUp() throws IOException {
		a = new ApiHarness(dir, 1L << 30);
		ChunkRegions.write(a.dimDir, 0, 0, ChunkRegions.DV_26_3, 1000, 0, 1, 2, 3, 4, 5);
		a.h.bridge.hooks = new Transaction.Hooks() {
			@Override
			public void beforeCommit() throws IOException {
				throw new IOException(MESSAGE);
			}
		};
	}

	@AfterEach
	void tearDown() {
		a.close();
	}

	private void assertRedacted(String text) {
		assertTrue(text.contains("r.0.0.mca"), text);
		assertFalse(text.contains("secret-mc"), text);
		assertFalse(text.contains("operator"), text);
		assertFalse(text.contains("C:\\"), text);
		assertFalse(text.contains("/home"), text);
	}

	@Test
	void aFailedRegionWriteShowsNoServerPathInJobResultMessageOrAudit() {
		JsonObject body = planBody("change", DIM, chunks(0, 0, 1));
		body.addProperty("fields", "InhabitedTime = 5");
		JsonObject plan = a.plan(a.alice, body);

		JsonObject job = a.execute(plan.get("planId").getAsString());

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertRedacted(job.getAsJsonObject("result").get("detail").getAsString());
		assertRedacted(job.get("message").getAsString());
		assertRedacted(job.toString());
		Event done = a.h.events.ofType("ops.result").get(0);
		assertRedacted(done.details().get("detail"));
	}

	@Test
	void aFailedDeleteShowsNoServerPathInJobResultMessageOrAudit() {
		JsonObject plan = a.plan(a.alice, planBody("delete", DIM, chunks(0, 0, 1)));

		JsonObject job = a.execute(plan.get("planId").getAsString());

		assertEquals("failed", job.get("state").getAsString(), job.toString());
		assertRedacted(job.getAsJsonObject("result").get("detail").getAsString());
		assertRedacted(job.get("message").getAsString());
		assertRedacted(job.toString());
		assertRedacted(a.h.events.ofType("ops.result").get(0).details().get("detail"));
	}
}
