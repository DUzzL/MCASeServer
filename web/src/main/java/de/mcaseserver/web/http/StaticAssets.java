package de.mcaseserver.web.http;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

/**
 * The bundled web panel, loaded once from the class path into memory. Only files listed in {@code asset-manifest.json}
 * (plus {@code index.html}) are served; there is no file system access and no directory traversal is possible.
 */
public final class StaticAssets {
	/** One file ready to serve. Arrays are shared and must not be modified. */
	@SuppressWarnings("ArrayRecordComponent")
	public record Asset(String contentType, byte[] body, byte[] gzipBody, String etag, boolean immutable) {
	}

	private static final Map<String, String> TYPES = Map.of(
			"html", "text/html; charset=utf-8",
			"js", "text/javascript; charset=utf-8",
			"css", "text/css; charset=utf-8",
			"svg", "image/svg+xml",
			"png", "image/png",
			"json", "application/json; charset=utf-8",
			"ico", "image/x-icon",
			"woff2", "font/woff2");
	private static final Set<String> COMPRESSIBLE = Set.of("html", "js", "css", "svg", "json");

	private final Map<String, Asset> assets;

	private StaticAssets(Map<String, Asset> assets) {
		this.assets = Map.copyOf(assets);
	}

	public static StaticAssets empty() {
		return new StaticAssets(Map.of());
	}

	/**
	 * Loads assets from {@code /web/} on the class path of {@code anchor}. Missing manifest yields an empty set (the
	 * caller logs it); malformed manifest entries are skipped.
	 */
	public static StaticAssets load(Class<?> anchor) throws IOException {
		byte[] manifestBytes = read(anchor, "/web/asset-manifest.json");
		if (manifestBytes == null) {
			return empty();
		}
		JsonObject files = JsonParser.parseString(new String(manifestBytes, StandardCharsets.UTF_8)).getAsJsonObject()
				.getAsJsonObject("files");
		Map<String, Asset> map = new HashMap<>();
		for (String name : files.keySet()) {
			if (!isSafeName(name)) {
				continue;
			}
			byte[] body = read(anchor, "/web/" + name);
			if (body == null) {
				continue;
			}
			String ext = name.substring(name.lastIndexOf('.') + 1);
			String type = TYPES.get(ext);
			if (type == null) {
				continue;
			}
			boolean hashed = name.startsWith("assets/");
			map.put("/" + name, new Asset(type, body, COMPRESSIBLE.contains(ext) ? gzip(body) : null, etag(body), hashed));
		}
		return new StaticAssets(map);
	}

	/** Asset for an exact request path, or null. */
	public Asset get(String path) {
		return assets.get(path);
	}

	public int size() {
		return assets.size();
	}

	private static boolean isSafeName(String name) {
		if (name.isEmpty() || name.length() > 200 || name.startsWith("/") || name.contains("..") || name.contains("\\")) {
			return false;
		}
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '/'
					|| c == '.' || c == '-' || c == '_';
			if (!ok) {
				return false;
			}
		}
		return true;
	}

	private static byte[] read(Class<?> anchor, String path) throws IOException {
		try (InputStream in = anchor.getResourceAsStream(path)) {
			return in == null ? null : in.readAllBytes();
		}
	}

	private static byte[] gzip(byte[] body) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream(body.length / 3 + 64);
		try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
			gz.write(body);
		}
		return out.toByteArray();
	}

	private static String etag(byte[] body) {
		try {
			byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(body);
			return "\"" + HexFormat.of().formatHex(hash, 0, 16) + "\"";
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
