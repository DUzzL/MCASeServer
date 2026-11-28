package de.mcaseserver.web.ops;

import de.mcaseserver.web.auth.SecureTokens;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Confirmed-able write plans. A plan belongs to the session that requested it, expires after a short time and can be
 * executed once: {@link #take} removes it.
 */
public final class PlanStore {
	/** A plan of a large selection can hold tens of MB; keep few. */
	public static final int DEFAULT_PER_ACCOUNT = 2;
	public static final int DEFAULT_TOTAL = 8;

	private record Entry(Object plan, UUID account, String sessionTag, Instant created) {
	}

	private final Clock clock;
	private final Duration ttl;
	private final int maxPerAccount;
	private final int maxTotal;
	private final Map<String, Entry> plans = new LinkedHashMap<>();

	public PlanStore(Clock clock, Duration ttl) {
		this(clock, ttl, DEFAULT_PER_ACCOUNT, DEFAULT_TOTAL);
	}

	public PlanStore(Clock clock, Duration ttl, int maxPerAccount, int maxTotal) {
		this.clock = clock;
		this.ttl = ttl;
		this.maxPerAccount = maxPerAccount;
		this.maxTotal = maxTotal;
	}

	public Duration ttl() {
		return ttl;
	}

	/** Stores a plan; the oldest plans of the account (and globally) are dropped beyond the limits. */
	public synchronized String put(DeletePlan plan, UUID account, String sessionTag) {
		return putAny(plan, account, sessionTag);
	}

	/** Stores a plan of another write operation (same limits and rules). */
	public synchronized String put(WritePlan plan, UUID account, String sessionTag) {
		return putAny(plan, account, sessionTag);
	}

	private String putAny(Object plan, UUID account, String sessionTag) {
		purge();
		long own = plans.values().stream().filter(entry -> entry.account().equals(account)).count();
		for (Iterator<Entry> it = plans.values().iterator(); it.hasNext() && own >= maxPerAccount;) {
			if (it.next().account().equals(account)) {
				it.remove();
				own--;
			}
		}
		for (Iterator<Entry> it = plans.values().iterator(); it.hasNext() && plans.size() >= maxTotal;) {
			it.next();
			it.remove();
		}
		String id = SecureTokens.newToken();
		plans.put(id, new Entry(plan, account, sessionTag, clock.instant()));
		return id;
	}

	/** Returns the plan if it exists, has not expired and belongs to this session, without removing it. */
	public synchronized DeletePlan peek(String id, UUID account, String sessionTag) {
		return peekAny(id, account, sessionTag) instanceof DeletePlan plan ? plan : null;
	}

	/** Like {@link #peek} for any plan type ({@link DeletePlan} or {@link WritePlan}). */
	public synchronized Object peekAny(String id, UUID account, String sessionTag) {
		purge();
		Entry entry = id == null ? null : plans.get(id);
		return entry != null && entry.account().equals(account) && entry.sessionTag().equals(sessionTag) ? entry.plan()
				: null;
	}

	/** Like {@link #peek} but removes the plan: a plan can be executed only once. */
	public synchronized DeletePlan take(String id, UUID account, String sessionTag) {
		return peekAny(id, account, sessionTag) instanceof DeletePlan ? (DeletePlan) takeAny(id, account, sessionTag)
				: null;
	}

	/** Like {@link #take} for any plan type. */
	public synchronized Object takeAny(String id, UUID account, String sessionTag) {
		Object plan = peekAny(id, account, sessionTag);
		if (plan != null) {
			plans.remove(id);
		}
		return plan;
	}

	/** Drops every plan of an account (e.g. when its sessions end). */
	public synchronized void dropAccount(UUID account) {
		plans.values().removeIf(entry -> entry.account().equals(account));
	}

	private void purge() {
		Instant cutoff = clock.instant().minus(ttl);
		plans.values().removeIf(entry -> entry.created().isBefore(cutoff));
	}
}
