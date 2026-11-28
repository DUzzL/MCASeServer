package de.mcaseserver.core.txn;

import java.io.IOException;

/** A transaction did not complete. {@link #worldUnchanged()} tells whether the original files are guaranteed intact. */
public final class TransactionException extends IOException {
	private static final long serialVersionUID = 1L;

	private final boolean worldUnchanged;

	public TransactionException(String message, boolean worldUnchanged, Throwable cause) {
		super(message, cause);
		this.worldUnchanged = worldUnchanged;
	}

	/**
	 * True if the transaction was rolled back before any target file was touched. False means the commit had started
	 * and a journal manifest was left for recovery (which completes the commit).
	 */
	public boolean worldUnchanged() {
		return worldUnchanged;
	}
}
