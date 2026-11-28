package de.mcaseserver.core.nbt;

import java.io.IOException;

/** Malformed or limit-exceeding NBT. The message never contains decoded payload content. */
public final class NbtException extends IOException {
	private static final long serialVersionUID = 1L;

	public NbtException(String message) {
		super(message);
	}
}
