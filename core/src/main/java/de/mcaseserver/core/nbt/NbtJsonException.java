package de.mcaseserver.core.nbt;

import java.util.Objects;

/**
 * The typed JSON form of an NBT tree is malformed or exceeds a limit. {@link #path()} locates the offending tag
 * (for example {@code sections[3].block_states.palette[0].Name}; empty for the root), {@link #detail()} says what is
 * wrong. The message never contains more than a short excerpt of the offending value.
 */
public final class NbtJsonException extends Exception {
	private static final long serialVersionUID = 1L;

	private final String path;
	private final String detail;

	public NbtJsonException(String path, String detail) {
		super((Objects.requireNonNull(path, "path").isEmpty() ? "(root)" : path) + ": " + Objects.requireNonNull(detail, "detail"));
		this.path = path;
		this.detail = detail;
	}

	/** Location of the offending tag; empty for the root. */
	public String path() {
		return path;
	}

	/** What is wrong at {@link #path()}. */
	public String detail() {
		return detail;
	}
}
