package de.mcaseserver.web.http;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** A response to be written by the transport. */
public final class Response {
	private final int status;
	private final String contentType;
	private final byte[] body;
	private final Map<String, String> headers = new LinkedHashMap<>();
	private boolean close;
	private java.nio.file.Path file;

	public Response(int status, String contentType, byte[] body) {
		this.status = status;
		this.contentType = contentType;
		this.body = body;
	}

	public static Response json(int status, JsonObject json) {
		return new Response(status, "application/json; charset=utf-8", json.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** {@code {"error": code}} with the given status. */
	public static Response error(int status, String code) {
		JsonObject json = new JsonObject();
		json.addProperty("error", code);
		return json(status, json);
	}

	/** A response whose body is streamed from a file (downloads); the file must not change while it is sent. */
	public static Response file(String contentType, java.nio.file.Path file) {
		Response response = new Response(200, contentType, new byte[0]);
		response.file = file;
		return response;
	}

	public java.nio.file.Path file() {
		return file;
	}

	public static Response noContent() {
		return new Response(204, null, new byte[0]);
	}

	public static Response text(int status, String text) {
		return new Response(status, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
	}

	public int status() {
		return status;
	}

	public String contentType() {
		return contentType;
	}

	public byte[] body() {
		return body;
	}

	public Map<String, String> headers() {
		return headers;
	}

	public Response header(String name, String value) {
		headers.put(name, value);
		return this;
	}

	public boolean close() {
		return close;
	}

	/** Close the connection after this response (errors at transport/policy level). */
	public Response closeConnection() {
		close = true;
		return this;
	}
}
