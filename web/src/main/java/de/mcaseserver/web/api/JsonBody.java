package de.mcaseserver.web.api;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import de.mcaseserver.web.http.BadRequestException;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;

/** Strict access to a JSON request body. Unknown fields are ignored; missing or mistyped fields read as null. */
final class JsonBody {
	/** The body is not a JSON object. */
	static final class Malformed extends BadRequestException {
		private static final long serialVersionUID = 1L;

		Malformed() {
			super("malformed_json");
		}
	}

	private final JsonObject object;

	private JsonBody(JsonObject object) {
		this.object = object;
	}

	private static final TypeAdapter<JsonElement> ELEMENTS = new Gson().getAdapter(JsonElement.class);
	private static final int MAX_NESTING = 8;

	/** Parses strictly (RFC 8259, no comments or unquoted values), with a small nesting limit and no trailing data. */
	static JsonBody parse(byte[] body) throws Malformed {
		try (JsonReader reader = new JsonReader(new StringReader(new String(body, StandardCharsets.UTF_8)))) {
			reader.setStrictness(Strictness.STRICT);
			reader.setNestingLimit(MAX_NESTING);
			JsonElement element = ELEMENTS.read(reader);
			if (reader.peek() != JsonToken.END_DOCUMENT || element == null || !element.isJsonObject()) {
				throw new Malformed();
			}
			return new JsonBody(element.getAsJsonObject());
		} catch (IOException | RuntimeException e) {
			throw new Malformed();
		}
	}

	/**
	 * Strictly parses deeply nested JSON (typed NBT from the chunk editor), nesting up to 4096; malformed input throws
	 * an NbtJsonException-compatible error via {@link Malformed}.
	 */
	static JsonElement parseDeep(String text) throws Malformed {
		try (JsonReader reader = new JsonReader(new StringReader(text))) {
			reader.setStrictness(Strictness.STRICT);
			reader.setNestingLimit(4096);
			JsonElement element = ELEMENTS.read(reader);
			if (reader.peek() != JsonToken.END_DOCUMENT || element == null) {
				throw new Malformed();
			}
			return element;
		} catch (IOException | RuntimeException e) {
			throw new Malformed();
		}
	}

	/** String field, or null if missing, not a string, or longer than {@code maxLength} chars. */
	String string(String name, int maxLength) {
		JsonElement element = object.get(name);
		if (element instanceof JsonPrimitive primitive && primitive.isString()) {
			String value = primitive.getAsString();
			return value.length() <= maxLength ? value : null;
		}
		return null;
	}

	boolean bool(String name) {
		JsonElement element = object.get(name);
		return element instanceof JsonPrimitive primitive && primitive.isBoolean() && primitive.getAsBoolean();
	}

	/** Integer field within [min, max], or null if missing, not an integral number, or out of range. */
	Integer integer(String name, int min, int max) {
		JsonElement element = object.get(name);
		if (element instanceof JsonPrimitive primitive && primitive.isNumber()) {
			try {
				int value = new java.math.BigDecimal(primitive.getAsString()).intValueExact();
				return value >= min && value <= max ? value : null;
			} catch (ArithmeticException | NumberFormatException e) {
				return null;
			}
		}
		return null;
	}

	/** Integral number within [min, max] (up to 2^53, the exact range of JavaScript numbers), else null. */
	Long longValue(String name, long min, long max) {
		JsonElement element = object.get(name);
		if (element instanceof JsonPrimitive primitive && primitive.isNumber()) {
			try {
				long value = new java.math.BigDecimal(primitive.getAsString()).longValueExact();
				return value >= min && value <= max && value >= -(1L << 53) && value <= (1L << 53) ? value : null;
			} catch (ArithmeticException | NumberFormatException e) {
				return null;
			}
		}
		return null;
	}

	/** Object field, or null if missing or not an object. */
	JsonObject object(String name) {
		JsonElement element = object.get(name);
		return element instanceof JsonObject value ? value : null;
	}

	/** A copy of the whole body. */
	JsonObject json() {
		return object.deepCopy();
	}

	boolean has(String name) {
		return object.has(name) && !object.get(name).isJsonNull();
	}
}
