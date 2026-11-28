package de.mcaseserver.web.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import de.mcaseserver.web.testsupport.WorldFixtures.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PlanStoreTest {
	private static final Duration TTL = Duration.ofMinutes(10);
	private static final UUID ALICE = new UUID(1, 1);
	private static final UUID BOB = new UUID(2, 2);
	private static final String TAG = "aaaaaaaa";
	private static final String OTHER_TAG = "bbbbbbbb";

	final MutableClock clock = new MutableClock(Instant.parse("2026-10-26T12:00:00Z"));
	// Explicit limits so the eviction logic is exercised with room; defaults are checked separately.
	final PlanStore store = new PlanStore(clock, TTL, 4, 32);

	private static DeletePlan plan(String name) {
		return new DeletePlan(name, List.of(), new DeletePlan.Summary(0, 0, 0, 0, 0, 0, 0, List.of()));
	}

	@Test
	void ttlIsExposed() {
		assertEquals(TTL, store.ttl());
	}

	@Test
	void aStoredPlanIsFoundByItsOwnerAndTag() {
		DeletePlan plan = plan("a");
		String id = store.put(plan, ALICE, TAG);
		assertNotNull(id);
		assertNotEquals("", id);
		assertSame(plan, store.peek(id, ALICE, TAG));
	}

	@Test
	void idsAreUnique() {
		assertNotEquals(store.put(plan("a"), ALICE, TAG), store.put(plan("a"), ALICE, TAG));
	}

	@Test
	void aPlanExpiresAfterTheTtl() {
		String id = store.put(plan("a"), ALICE, TAG);
		clock.advance(TTL.minusSeconds(1));
		assertNotNull(store.peek(id, ALICE, TAG));
		clock.advance(Duration.ofSeconds(1));
		assertNotNull(store.peek(id, ALICE, TAG), "at exactly the ttl the plan is still valid");
		clock.advance(Duration.ofNanos(1));
		assertNull(store.peek(id, ALICE, TAG));
		assertNull(store.take(id, ALICE, TAG));
	}

	@Test
	void takeOfAnExpiredPlanReturnsNull() {
		String id = store.put(plan("a"), ALICE, TAG);
		clock.advance(TTL.plusMinutes(1));
		assertNull(store.take(id, ALICE, TAG));
	}

	@Test
	void aPlanIsBoundToAccountAndSession() {
		String id = store.put(plan("a"), ALICE, TAG);
		assertNull(store.peek(id, BOB, TAG), "other account");
		assertNull(store.peek(id, ALICE, OTHER_TAG), "other session of the same account");
		assertNull(store.peek(id, BOB, OTHER_TAG));
		assertNull(store.take(id, BOB, TAG));
		assertNull(store.take(id, ALICE, OTHER_TAG));
		assertNotNull(store.peek(id, ALICE, TAG), "a failed take by someone else must not consume the plan");
	}

	@Test
	void unknownAndNullIdsAreNotFound() {
		store.put(plan("a"), ALICE, TAG);
		assertNull(store.peek("nope", ALICE, TAG));
		assertNull(store.peek("", ALICE, TAG));
		assertNull(store.peek(null, ALICE, TAG));
		assertNull(store.take(null, ALICE, TAG));
	}

	@Test
	void takeIsSingleUse() {
		DeletePlan plan = plan("a");
		String id = store.put(plan, ALICE, TAG);
		assertSame(plan, store.take(id, ALICE, TAG));
		assertNull(store.take(id, ALICE, TAG));
		assertNull(store.peek(id, ALICE, TAG));
	}

	@Test
	void peekDoesNotConsume() {
		String id = store.put(plan("a"), ALICE, TAG);
		for (int i = 0; i < 3; i++) {
			assertNotNull(store.peek(id, ALICE, TAG));
		}
		assertNotNull(store.take(id, ALICE, TAG));
	}

	@Test
	void peekDoesNotExtendTheLifetime() {
		String id = store.put(plan("a"), ALICE, TAG);
		clock.advance(TTL.minusMinutes(1));
		assertNotNull(store.peek(id, ALICE, TAG));
		clock.advance(Duration.ofMinutes(2));
		assertNull(store.peek(id, ALICE, TAG));
	}

	@Test
	void anAccountKeepsAtMostFourPlansAndTheOldestIsEvicted() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			ids.add(store.put(plan("p" + i), ALICE, TAG));
			clock.advance(Duration.ofSeconds(1));
		}
		assertNull(store.peek(ids.get(0), ALICE, TAG));
		assertNull(store.peek(ids.get(1), ALICE, TAG));
		for (int i = 2; i < 6; i++) {
			assertNotNull(store.peek(ids.get(i), ALICE, TAG), "plan " + i);
		}
	}

	@Test
	void theAccountLimitCountsAllSessionsOfTheAccountButNotOtherAccounts() {
		String bob = store.put(plan("bob"), BOB, TAG);
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			ids.add(store.put(plan("p" + i), ALICE, i % 2 == 0 ? TAG : OTHER_TAG));
		}
		assertNull(store.peek(ids.get(0), ALICE, TAG));
		assertNotNull(store.peek(ids.get(1), ALICE, OTHER_TAG));
		assertNotNull(store.peek(bob, BOB, TAG), "another account's plan is never evicted by Alice");
	}

	@Test
	void expiredPlansDoNotCountTowardsTheAccountLimit() {
		List<String> old = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			old.add(store.put(plan("old" + i), ALICE, TAG));
		}
		clock.advance(TTL.plusSeconds(1));
		String fresh = store.put(plan("fresh"), ALICE, TAG);
		assertNotNull(store.peek(fresh, ALICE, TAG));
		old.forEach(id -> assertNull(store.peek(id, ALICE, TAG)));
	}

	@Test
	void theStoreHoldsAtMostThirtyTwoPlansAndEvictsTheOldestFirst() {
		List<String> ids = new ArrayList<>();
		List<UUID> accounts = new ArrayList<>();
		// Eight accounts with four plans each reach the global limit without hitting the per-account limit.
		for (int a = 0; a < 8; a++) {
			accounts.add(new UUID(100, a));
		}
		for (int round = 0; round < 4; round++) {
			for (UUID account : accounts) {
				ids.add(store.put(plan("p"), account, TAG));
				clock.advance(Duration.ofMillis(10));
			}
		}
		assertEquals(32, ids.size());
		for (int i = 0; i < 32; i++) {
			assertNotNull(store.peek(ids.get(i), accounts.get(i % 8), TAG), "plan " + i);
		}
		String newest = store.put(plan("new"), new UUID(100, 99), TAG);
		assertNull(store.peek(ids.get(0), accounts.get(0), TAG), "the oldest plan of all is evicted");
		assertNotNull(store.peek(ids.get(1), accounts.get(1), TAG));
		assertNotNull(store.peek(newest, new UUID(100, 99), TAG));
		int alive = 0;
		for (int i = 0; i < 32; i++) {
			if (store.peek(ids.get(i), accounts.get(i % 8), TAG) != null) {
				alive++;
			}
		}
		assertEquals(31, alive);
	}

	@Test
	void manyDistinctAccountsNeverExceedTheGlobalLimit() {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 100; i++) {
			ids.add(store.put(plan("p"), new UUID(7, i), TAG));
		}
		int alive = 0;
		for (int i = 0; i < 100; i++) {
			if (store.peek(ids.get(i), new UUID(7, i), TAG) != null) {
				alive++;
			}
		}
		assertEquals(32, alive);
		assertEquals(32, new HashSet<>(ids.subList(68, 100)).size());
		for (int i = 68; i < 100; i++) {
			assertNotNull(store.peek(ids.get(i), new UUID(7, i), TAG), "the newest 32 survive: " + i);
		}
	}

	@Test
	void dropAccountRemovesOnlyThatAccountsPlans() {
		String a1 = store.put(plan("a1"), ALICE, TAG);
		String a2 = store.put(plan("a2"), ALICE, OTHER_TAG);
		String b1 = store.put(plan("b1"), BOB, TAG);
		store.dropAccount(ALICE);
		assertNull(store.peek(a1, ALICE, TAG));
		assertNull(store.peek(a2, ALICE, OTHER_TAG));
		assertNotNull(store.peek(b1, BOB, TAG));
		store.dropAccount(new UUID(9, 9));
		assertNotNull(store.peek(b1, BOB, TAG));
	}

	@Test
	void defaultLimitsAreTwoPerAccountAndEightInTotal() {
		PlanStore small = new PlanStore(clock, TTL);
		List<String> own = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			own.add(small.put(plan("p" + i), ALICE, TAG));
		}
		assertNull(small.peek(own.get(0), ALICE, TAG));
		assertNotNull(small.peek(own.get(2), ALICE, TAG));
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			ids.add(small.put(plan("q"), new UUID(9, i), TAG));
		}
		int alive = 0;
		for (int i = 0; i < 10; i++) {
			if (small.peek(ids.get(i), new UUID(9, i), TAG) != null) {
				alive++;
			}
		}
		assertEquals(8, alive);
	}
}
