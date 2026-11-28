package de.mcaseserver.fabric;

import de.mcaseserver.web.auth.OpSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.ServerOpListEntry;

/**
 * Maintains the immutable operator snapshot read by web threads. The live operator list is not thread-safe, so it is
 * only read on the server thread: immediately when a mixin reports a change on the server thread, otherwise on the
 * next tick, and in any case once per second as a safety net.
 */
public final class OpSnapshotService {
	private static final int RESYNC_TICKS = 20;

	private final MinecraftServer server;
	private final Consumer<OpSnapshot> onChange;
	private volatile OpSnapshot current = OpSnapshot.EMPTY;
	private volatile boolean dirty = true;
	private int ticks;

	public OpSnapshotService(MinecraftServer server, Consumer<OpSnapshot> onChange) {
		this.server = server;
		this.onChange = onChange;
	}

	public OpSnapshot current() {
		return current;
	}

	/** Called from mixins (any thread). */
	public void markChanged() {
		dirty = true;
		if (server.isSameThread()) {
			refresh();
		}
	}

	/** Called every server tick. */
	public void tick() {
		if (dirty || ++ticks >= RESYNC_TICKS) {
			ticks = 0;
			refresh();
		}
	}

	/** Rebuilds the snapshot; must run on the server thread. */
	public void refresh() {
		dirty = false;
		List<OpSnapshot.Op> ops = new ArrayList<>();
		for (ServerOpListEntry entry : server.getPlayerList().getOps().getEntries()) {
			NameAndId user = entry.getUser();
			if (user != null && user.id() != null && user.name() != null) {
				ops.add(new OpSnapshot.Op(user.id(), user.name(), entry.permissions().level().id()));
			}
		}
		OpSnapshot next = OpSnapshot.of(ops);
		if (!next.equals(current)) {
			current = next;
			onChange.accept(next);
		}
	}
}
