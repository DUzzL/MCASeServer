package de.mcaseserver.core.txn;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Write-ahead journal entry of one transaction, persisted atomically as JSON. */
final class Manifest {
	enum State {
		PREPARED, COMMITTING, COMMITTED
	}

	enum Op {
		WRITE, DELETE
	}

	/**
	 * One file of the transaction.
	 *
	 * @param target absolute target path
	 * @param op     write or delete
	 * @param oldSha hash of the original file, or null if it did not exist
	 * @param newSha hash of the new content (write), or null (delete)
	 */
	record Entry(Path target, Op op, String oldSha, String newSha) {
	}

	private static final int FORMAT = 1;

	final String txId;
	State state;
	final List<Entry> entries;

	Manifest(String txId, State state, List<Entry> entries) {
		this.txId = txId;
		this.state = state;
		this.entries = List.copyOf(entries);
	}

	static Path tmpPath(Path target, String txId) {
		return target.resolveSibling(target.getFileName() + ".mcase-tmp-" + txId);
	}

	static Path undoPath(Path target, String txId) {
		return target.resolveSibling(target.getFileName() + ".mcase-undo-" + txId);
	}

	static Path file(Path journalDir, String txId) {
		return journalDir.resolve(txId + ".json");
	}

	void save(Path journalDir) throws IOException {
		JsonObject root = new JsonObject();
		root.addProperty("format", FORMAT);
		root.addProperty("txId", txId);
		root.addProperty("state", state.name());
		JsonArray list = new JsonArray();
		for (Entry e : entries) {
			JsonObject o = new JsonObject();
			o.addProperty("target", e.target().toString());
			o.addProperty("op", e.op().name());
			if (e.oldSha() != null) {
				o.addProperty("oldSha", e.oldSha());
			}
			if (e.newSha() != null) {
				o.addProperty("newSha", e.newSha());
			}
			list.add(o);
		}
		root.add("entries", list);
		byte[] bytes = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root)
				.getBytes(StandardCharsets.UTF_8);
		FileOps.writeAtomically(file(journalDir, txId), bytes);
	}

	static Manifest load(Path file) throws IOException {
		try {
			JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
			if (root.get("format").getAsInt() != FORMAT) {
				throw new IOException("unsupported manifest format");
			}
			List<Entry> entries = new ArrayList<>();
			for (JsonElement element : root.getAsJsonArray("entries")) {
				JsonObject o = element.getAsJsonObject();
				JsonElement oldSha = o.get("oldSha");
				JsonElement newSha = o.get("newSha");
				entries.add(new Entry(Path.of(o.get("target").getAsString()), Op.valueOf(o.get("op").getAsString()),
						oldSha == null ? null : oldSha.getAsString(), newSha == null ? null : newSha.getAsString()));
			}
			String txId = root.get("txId").getAsString();
			// The id names the temp, undo and manifest files; it must be well-formed and match the file name.
			if (!Transaction.TX_ID.matcher(txId).matches() || !file.getFileName().toString().equals(txId + ".json")) {
				throw new IOException("invalid transaction id in manifest " + file.getFileName());
			}
			return new Manifest(txId, State.valueOf(root.get("state").getAsString()), entries);
		} catch (RuntimeException e) {
			throw new IOException("corrupt manifest " + file.getFileName(), e);
		}
	}
}
