package de.mcaseserver.web.auth;

import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Immutable view of the server operator list. Built on the server thread and published to web threads; web threads
 * never read the live (non thread-safe) operator list.
 */
public final class OpSnapshot {
	public static final OpSnapshot EMPTY = new OpSnapshot(Map.of());

	/** One operator entry. */
	public record Op(UUID id, String name, int level) {
	}

	private final Map<UUID, Op> byId;
	private final Map<String, Op> byName;

	private OpSnapshot(Map<UUID, Op> byId) {
		this.byId = Map.copyOf(byId);
		Map<String, Op> names = new HashMap<>();
		for (Op op : byId.values()) {
			names.put(op.name().toLowerCase(Locale.ROOT), op);
		}
		this.byName = Map.copyOf(names);
	}

	public static OpSnapshot of(Collection<Op> ops) {
		Map<UUID, Op> map = new HashMap<>();
		for (Op op : ops) {
			map.put(op.id(), op);
		}
		return new OpSnapshot(map);
	}

	/** The operator with this id, or {@code null}. */
	public Op get(UUID id) {
		return id == null ? null : byId.get(id);
	}

	/** Case-insensitive lookup by current name, or {@code null}. */
	public Op byName(String name) {
		return name == null ? null : byName.get(name.toLowerCase(Locale.ROOT));
	}

	/** True if the id is an operator with at least the given level. */
	public boolean isAuthorized(UUID id, int minLevel) {
		Op op = get(id);
		return op != null && op.level() >= minLevel;
	}

	public Collection<Op> all() {
		return byId.values();
	}

	public int size() {
		return byId.size();
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof OpSnapshot other && byId.equals(other.byId);
	}

	@Override
	public int hashCode() {
		return byId.hashCode();
	}
}
