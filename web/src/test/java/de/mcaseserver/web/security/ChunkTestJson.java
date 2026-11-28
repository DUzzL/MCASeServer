package de.mcaseserver.web.security;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.TypeAdapter;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.NbtJson;
import java.io.IOException;
import java.io.StringReader;

/** Helpers for the chunk editor tests: deeply nested typed JSON in and out, and NBT built from it. */
final class ChunkTestJson {
	private static final TypeAdapter<JsonElement> ELEMENTS = new Gson().getAdapter(JsonElement.class);

	private ChunkTestJson() {
	}

	/** Parses JSON with a nesting limit of 4096 (the default of 255 is too low for typed NBT). */
	static JsonObject parseDeep(String text) {
		try (JsonReader reader = new JsonReader(new StringReader(text))) {
			reader.setStrictness(Strictness.STRICT);
			reader.setNestingLimit(4096);
			return ELEMENTS.read(reader).getAsJsonObject();
		} catch (IOException e) {
			throw new AssertionError(e);
		}
	}

	/** The compound a part's {@code nbt} member decodes to. */
	static CompoundTag compound(JsonObject nbt) {
		try {
			return NbtJson.compoundFromJson(nbt, NbtJson.Limits.DEFAULT);
		} catch (de.mcaseserver.core.nbt.NbtJsonException e) {
			throw new AssertionError(e);
		}
	}

	/** Nested compounds {@code a -> a -> ... } of the given depth, with an int leaf. */
	static CompoundTag chain(int depth) {
		CompoundTag leaf = new CompoundTag();
		leaf.putInt("leaf", 7);
		CompoundTag current = leaf;
		for (int i = 1; i < depth; i++) {
			CompoundTag parent = new CompoundTag();
			parent.put("a", current);
			current = parent;
		}
		return current;
	}

	/** Depth of a compound chain built by {@link #chain}: root counts as 1. */
	static int chainDepth(CompoundTag root) {
		int depth = 1;
		CompoundTag current = root;
		while (current.get("a") instanceof CompoundTag next) {
			current = next;
			depth++;
		}
		return depth;
	}
}
