package de.mcaseserver.core.nbt;

import java.util.Objects;

/** Root tag of a binary NBT document together with its (usually empty) name. */
public record NamedTag(String name, Tag tag) {
	public NamedTag {
		Objects.requireNonNull(name, "name");
		Objects.requireNonNull(tag, "tag");
	}
}
