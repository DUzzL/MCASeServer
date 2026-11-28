package de.mcaseserver.fabric;

/**
 * Bridge from operator-list mixins to the snapshot service. Mixins only signal "changed"; the service rebuilds the
 * snapshot itself on the server thread.
 */
public final class OpHooks {
	private static volatile Runnable listener = () -> {
	};

	private OpHooks() {
	}

	public static void setListener(Runnable runnable) {
		listener = runnable;
	}

	/** Called by mixins after any change to the operator list. */
	public static void changed() {
		listener.run();
	}
}
