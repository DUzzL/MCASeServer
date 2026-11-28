package de.mcaseserver.web.auth;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Persistent store of panel accounts ({@code accounts.json}). All mutations are written atomically (temp file, fsync,
 * atomic move) before they become visible. Thread-safe.
 */
public final class AccountStore {
	private static final int FORMAT_VERSION = 1;
	private static final long MAX_FILE_BYTES = 4L << 20;

	private final Path file;
	private final Map<UUID, Account> accounts = new HashMap<>();

	private AccountStore(Path file) {
		this.file = file;
	}

	/** Loads the store; a missing file means no accounts. A corrupt file is an error (never silently reset). */
	public static AccountStore load(Path file) throws IOException {
		AccountStore store = new AccountStore(file);
		if (Files.exists(file)) {
			if (Files.size(file) > MAX_FILE_BYTES) {
				throw new IOException("accounts file is too large: " + file);
			}
			String json = Files.readString(file, StandardCharsets.UTF_8);
			try {
				JsonObject root = JsonParser.parseString(json).getAsJsonObject();
				if (root.get("version").getAsInt() != FORMAT_VERSION) {
					throw new IOException("unsupported accounts file version");
				}
				for (JsonElement element : root.getAsJsonArray("accounts")) {
					Account account = fromJson(element.getAsJsonObject());
					store.accounts.put(account.id(), account);
				}
			} catch (RuntimeException e) {
				throw new IOException("accounts file is corrupt: " + file + " (" + e.getClass().getSimpleName() + ")", e);
			}
		}
		return store;
	}

	public synchronized Account get(UUID id) {
		return accounts.get(id);
	}

	public synchronized int size() {
		return accounts.size();
	}

	/**
	 * Atomically replaces an account: the change is persisted first and only then becomes visible. The updater receives
	 * the current account or {@code null}, and returns the new account or {@code null} to remove it.
	 */
	public synchronized Account update(UUID id, UnaryOperator<Account> updater) throws IOException {
		Account before = accounts.get(id);
		Account after = updater.apply(before);
		Map<UUID, Account> next = new HashMap<>(accounts);
		if (after == null) {
			next.remove(id);
		} else {
			if (!after.id().equals(id)) {
				throw new IllegalArgumentException("account id must not change");
			}
			next.put(id, after);
		}
		persist(next);
		accounts.clear();
		accounts.putAll(next);
		return after;
	}

	private void persist(Map<UUID, Account> snapshot) throws IOException {
		JsonObject root = new JsonObject();
		root.addProperty("version", FORMAT_VERSION);
		root.addProperty("_doc", "MCASeServer panel accounts. Contains password hashes and TOTP secrets: keep private.");
		JsonArray list = new JsonArray();
		snapshot.values().stream().sorted((a, b) -> a.id().compareTo(b.id())).forEach(a -> list.add(toJson(a)));
		root.add("accounts", list);
		Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
		byte[] bytes = gson.toJson(root).getBytes(StandardCharsets.UTF_8);

		Path dir = file.toAbsolutePath().getParent();
		Files.createDirectories(dir);
		Path tmp = dir.resolve(file.getFileName() + ".tmp");
		try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING)) {
			restrictPermissions(tmp);
			ByteBuffer buffer = ByteBuffer.wrap(bytes);
			while (buffer.hasRemaining()) {
				channel.write(buffer);
			}
			channel.force(true);
		}
		try {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static void restrictPermissions(Path path) {
		try {
			Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
		} catch (UnsupportedOperationException | IOException e) {
			// Not a POSIX file system (e.g. Windows); rely on the server directory's ACLs.
		}
	}

	private static JsonObject toJson(Account a) {
		JsonObject o = new JsonObject();
		o.addProperty("id", a.id().toString());
		o.addProperty("name", a.lastKnownName());
		if (a.passwordHash() != null) {
			o.addProperty("password", a.passwordHash());
		}
		if (a.totpSecret() != null) {
			o.addProperty("totpSecret", a.totpSecret());
		}
		o.addProperty("totpLastStep", a.totpLastStep());
		o.addProperty("credentialVersion", a.credentialVersion());
		o.addProperty("createdAt", a.createdAt());
		o.addProperty("updatedAt", a.updatedAt());
		return o;
	}

	private static Account fromJson(JsonObject o) {
		JsonElement password = o.get("password");
		JsonElement totp = o.get("totpSecret");
		return new Account(UUID.fromString(o.get("id").getAsString()), o.get("name").getAsString(),
				password == null ? null : password.getAsString(), totp == null ? null : totp.getAsString(),
				o.get("totpLastStep").getAsLong(), o.get("credentialVersion").getAsLong(),
				o.get("createdAt").getAsLong(), o.get("updatedAt").getAsLong());
	}
}
