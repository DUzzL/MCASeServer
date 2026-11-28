package de.mcaseserver.core.change;

import de.mcaseserver.core.chunk.ChunkParts;
import de.mcaseserver.core.selection.ChunkCoord;
import java.util.List;
import java.util.StringJoiner;

/**
 * An ordered list of field assignments. Immutable; equal changes have equal canonical text ({@link #toString()}), and
 * parsing that text gives equal changes.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.changer), MIT License.
 */
public record Changes(List<Field> fields) {

	public Changes {
		fields = List.copyOf(fields);
	}

	public boolean isEmpty() {
		return fields.isEmpty();
	}

	/**
	 * Applies all fields in order to a chunk.
	 *
	 * @param force create tags that do not exist ("force" mode) instead of changing existing ones only
	 * @throws de.mcaseserver.core.chunk.UnsupportedVersionException if the chunk may not be written
	 * @throws de.mcaseserver.core.chunk.ChunkFormatException        if the chunk data is malformed
	 */
	public void apply(ChunkParts parts, boolean force) {
		apply(parts, force, null);
	}

	/**
	 * Applies all fields in order to a chunk whose coordinate is known (scripts can read it).
	 *
	 * @param coord absolute chunk coordinate, or {@code null} if unknown
	 */
	public void apply(ChunkParts parts, boolean force, ChunkCoord coord) {
		for (Field field : fields) {
			field.apply(parts, force, coord);
		}
	}

	/** True if a field runs a script, that is arbitrary code. */
	public boolean usesScripts() {
		for (Field field : fields) {
			if (field.usesScripts()) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Start-of-job hook: runs the {@code before()} function of script fields. The caller has to call it once before
	 * the first chunk of a job and {@link #after()} once at the end; the operations that apply the changes do not.
	 *
	 * @throws de.mcaseserver.core.script.ScriptExecutionException if a script fails
	 */
	public void before() {
		for (Field field : fields) {
			field.before();
		}
	}

	/** End-of-job hook, see {@link #before()}. */
	public void after() {
		for (Field field : fields) {
			field.after();
		}
	}

	/** Canonical text, for example {@code Status = "minecraft:full", InhabitedTime = 0}. */
	@Override
	public String toString() {
		StringJoiner joiner = new StringJoiner(", ");
		for (Field field : fields) {
			joiner.add(field.toText());
		}
		return joiner.toString();
	}
}
