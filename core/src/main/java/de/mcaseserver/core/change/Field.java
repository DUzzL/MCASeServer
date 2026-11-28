package de.mcaseserver.core.change;

import de.mcaseserver.core.chunk.BlockReplacement;
import de.mcaseserver.core.chunk.ChunkEdits;
import de.mcaseserver.core.chunk.ChunkParts;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.script.CompiledScript;
import de.mcaseserver.core.script.ScriptChunk;
import de.mcaseserver.core.script.ScriptSession;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.region.CompressionType;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * One parsed assignment of a change text. A field is an immutable value; {@link #apply} edits the parts of a chunk.
 *
 * <p>Two modes (parameter {@code force}), exactly as in the original: in <em>change</em> mode the fields
 * {@code DataVersion}, {@code InhabitedTime}, {@code LastUpdate}, {@code LightPopulated}, {@code Status} and
 * {@code Biome} only set tags that already exist; in <em>force</em> mode they are created. All other fields behave
 * the same in both modes.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.changer.fields.*), MIT License.
 */
public sealed interface Field {

	FieldType type();

	/** The value as canonical unquoted text; {@link ChangeText#render} quotes it where needed. */
	String valueText();

	/**
	 * Applies the field to a chunk.
	 *
	 * @throws de.mcaseserver.core.chunk.UnsupportedVersionException if the chunk may not be written
	 * @throws de.mcaseserver.core.chunk.ChunkFormatException        if the chunk data is malformed
	 */
	void apply(ChunkParts parts, boolean force);

	/**
	 * Applies the field to a chunk whose coordinate is known. Only script fields use the coordinate.
	 *
	 * @param coord absolute chunk coordinate, or {@code null} if unknown
	 */
	default void apply(ChunkParts parts, boolean force, ChunkCoord coord) {
		apply(parts, force);
	}

	/** True for the fields that run a script, that is arbitrary code. */
	default boolean usesScripts() {
		return false;
	}

	/** Start-of-job hook ({@code before()} of a script field); see {@link Changes#before()}. */
	default void before() {
	}

	/** End-of-job hook ({@code after()} of a script field); see {@link Changes#after()}. */
	default void after() {
	}

	/** Canonical text {@code Name = value}. */
	default String toText() {
		return type().fieldName() + " = " + ChangeText.render(valueText());
	}

	/** {@code DataVersion}: sets the DataVersion of all parts; only versions from 2834 to 5023 are accepted. */
	record DataVersion(int value) implements Field {
		@Override
		public FieldType type() {
			return FieldType.DATA_VERSION;
		}

		@Override
		public String valueText() {
			return Integer.toString(value);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setDataVersion(parts, value, force);
		}
	}

	/** {@code InhabitedTime}: sets the time players spent in the chunk, in ticks. */
	record InhabitedTime(long value) implements Field {
		@Override
		public FieldType type() {
			return FieldType.INHABITED_TIME;
		}

		@Override
		public String valueText() {
			return Long.toString(value);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setInhabitedTime(parts, value, force);
		}
	}

	/** {@code Timestamp}: sets the region header timestamp (epoch seconds) of all parts. */
	record Timestamp(int value) implements Field {
		@Override
		public FieldType type() {
			return FieldType.TIMESTAMP;
		}

		@Override
		public String valueText() {
			return Integer.toString(value);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setTimestamp(parts, value);
		}
	}

	/** {@code Compression}: sets the compression of all parts of the chunk. */
	record Compression(CompressionType value) implements Field {
		public Compression {
			if (value == CompressionType.CUSTOM) {
				throw new IllegalArgumentException("custom compression cannot be written");
			}
		}

		@Override
		public FieldType type() {
			return FieldType.COMPRESSION;
		}

		@Override
		public String valueText() {
			return value.name().toLowerCase(java.util.Locale.ROOT);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setCompression(parts, value);
		}
	}

	/** {@code LastUpdate}: sets the tick of the last update of the chunk. */
	record LastUpdate(long value) implements Field {
		@Override
		public FieldType type() {
			return FieldType.LAST_UPDATE;
		}

		@Override
		public String valueText() {
			return Long.toString(value);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setLastUpdate(parts, value, force);
		}
	}

	/**
	 * {@code Status}: sets the generation status.
	 *
	 * @param name   the status without namespace; for a custom status exactly as stored
	 * @param custom true for a status written in quotes ({@code 'name'}), which is stored as given
	 */
	record Status(String name, boolean custom) implements Field {
		@Override
		public FieldType type() {
			return FieldType.STATUS;
		}

		@Override
		public String valueText() {
			return custom ? "'" + name + "'" : name;
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setStatus(parts, name, custom, force);
		}
	}

	/**
	 * {@code Biome}: sets every biome of the chunk to one biome.
	 *
	 * @param name the biome id with namespace
	 * @param custom true if the name is not in the vanilla registry (written in quotes)
	 */
	record Biome(String name, boolean custom) implements Field {
		@Override
		public FieldType type() {
			return FieldType.BIOME;
		}

		@Override
		public String valueText() {
			return custom ? "'" + name + "'" : name;
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setBiome(parts, name, force);
		}
	}

	/**
	 * {@code ReplaceBlocks}: replaces blocks by id, optionally with block entity data. Recomputes the heightmaps and
	 * removes the lighting of changed chunks.
	 */
	record ReplaceBlocks(Map<String, BlockReplacement> replacements) implements Field {
		public ReplaceBlocks {
			if (replacements.isEmpty()) {
				throw new IllegalArgumentException("no replacements");
			}
			replacements = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(replacements));
		}

		@Override
		public FieldType type() {
			return FieldType.REPLACE_BLOCKS;
		}

		@Override
		public String valueText() {
			StringJoiner joiner = new StringJoiner(", ");
			for (Map.Entry<String, BlockReplacement> entry : replacements.entrySet()) {
				String from = entry.getKey();
				joiner.add((from.startsWith("minecraft:") ? from : "'" + from + "'") + "=" + entry.getValue().toText());
			}
			return joiner.toString();
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.replaceBlocks(parts, replacements);
		}
	}

	/** {@code DeleteEntities}: deletes all entities (entities chunk and proto-chunk entities). */
	record DeleteEntities() implements Field {
		@Override
		public FieldType type() {
			return FieldType.DELETE_ENTITIES;
		}

		@Override
		public String valueText() {
			return "true";
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.deleteEntities(parts, null);
		}
	}

	/**
	 * {@code DeleteSections}: empties the blocks of sections, deletes the entities in them and recomputes the
	 * heightmaps. See {@link ChunkEdits#deleteSections} for the status rule.
	 */
	record DeleteSections(List<SectionRange> ranges) implements Field {
		public DeleteSections {
			if (ranges.isEmpty()) {
				throw new IllegalArgumentException("no ranges");
			}
			ranges = List.copyOf(ranges);
		}

		@Override
		public FieldType type() {
			return FieldType.DELETE_SECTIONS;
		}

		@Override
		public String valueText() {
			return SectionRange.toText(ranges);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			boolean processed = ChunkEdits.deleteSections(parts, ranges);
			ChunkEdits.deleteEntities(parts, ranges);
			if (processed) {
				ChunkEdits.fixHeightmaps(parts);
			}
		}
	}

	/** {@code FixStatus}: a chunk with status {@code empty} that has sections gets the status {@code full}. */
	record FixStatus() implements Field {
		@Override
		public FieldType type() {
			return FieldType.FIX_STATUS;
		}

		@Override
		public String valueText() {
			return "true";
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.fixStatus(parts);
		}
	}

	/** {@code FixHeightmaps}: recomputes the heightmaps. */
	record FixHeightmaps() implements Field {
		@Override
		public FieldType type() {
			return FieldType.FIX_HEIGHTMAPS;
		}

		@Override
		public String valueText() {
			return "true";
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.fixHeightmaps(parts);
		}
	}

	/**
	 * {@code DeleteStructureReference}: removes references to and starts of structures.
	 *
	 * @param names structure names as written (with or without namespace; custom names in quotes)
	 */
	record DeleteStructureReference(List<String> names) implements Field {
		public DeleteStructureReference {
			if (names.isEmpty()) {
				throw new IllegalArgumentException("no structures");
			}
			names = List.copyOf(names);
		}

		@Override
		public FieldType type() {
			return FieldType.DELETE_STRUCTURE_REFERENCE;
		}

		@Override
		public String valueText() {
			return String.join(", ", names);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			List<String> plain = names.stream()
					.map(name -> name.startsWith("'") ? name.substring(1, name.length() - 1) : name).toList();
			ChunkEdits.deleteStructureReferences(parts, plain);
		}
	}

	/** {@code PreventRetrogen}: removes {@code below_zero_retrogen} and sets the status to {@code full}. */
	record PreventRetrogen() implements Field {
		@Override
		public FieldType type() {
			return FieldType.PREVENT_RETROGEN;
		}

		@Override
		public String valueText() {
			return "true";
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.preventRetrogen(parts);
		}
	}

	/** {@code ForceBlend}: makes the server blend the chunk with its neighbours, see {@link ChunkEdits#forceBlend}. */
	record ForceBlend() implements Field {
		@Override
		public FieldType type() {
			return FieldType.FORCE_BLEND;
		}

		@Override
		public String valueText() {
			return "true";
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.forceBlend(parts);
		}
	}

	/** {@code RemoveLightingInfo}: removes block and sky light and marks the chunk as not lit. */
	record RemoveLightingInfo() implements Field {
		@Override
		public FieldType type() {
			return FieldType.REMOVE_LIGHTING_INFO;
		}

		@Override
		public String valueText() {
			return "true";
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.removeLightingInfo(parts);
		}
	}

	/** {@code LightPopulated}: sets the flag that says the chunk has been lit ({@code isLightOn}), 0 or 1. */
	record LightPopulated(byte value) implements Field {
		public LightPopulated {
			if (value != 0 && value != 1) {
				throw new IllegalArgumentException("LightPopulated must be 0 or 1");
			}
		}

		@Override
		public FieldType type() {
			return FieldType.LIGHT_POPULATED;
		}

		@Override
		public String valueText() {
			return Byte.toString(value);
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.setLightPopulated(parts, value, force);
		}
	}

	/** {@code FixStructureReferences}: resets structure references that point far away to the chunk itself. */
	record FixStructureReferences() implements Field {
		@Override
		public FieldType type() {
			return FieldType.FIX_STRUCTURE_REFERENCES;
		}

		@Override
		public String valueText() {
			return "true";
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			ChunkEdits.fixStructureReferences(parts);
		}
	}

	/**
	 * {@code Custom}: a Groovy one-liner that is run for every chunk and edits it. The text is the body of a script;
	 * variables: {@code chunk}, {@code region}, {@code entities}, {@code poi} (the roots being edited, {@code null} for
	 * a missing part), {@code chunkX}, {@code chunkZ}, {@code dataVersion}, {@code timestamp}, see {@link ScriptChunk}.
	 * The result of the script is ignored and the {@code force} mode makes no difference.
	 *
	 * <p>Only exists if scripts are enabled; runs arbitrary code, see {@link de.mcaseserver.core.script.ScriptEngine}.
	 * A script that fails keeps the region from being changed. Equality is by script text.
	 *
	 * <p>Ported from MCA Selector (net.querz.mcaselector.changer.fields.CustomField), MIT License.
	 */
	final class Custom implements Field {
		private final CompiledScript script;

		public Custom(CompiledScript script) {
			this.script = java.util.Objects.requireNonNull(script, "script");
		}

		public String code() {
			return script.text();
		}

		@Override
		public FieldType type() {
			return FieldType.CUSTOM;
		}

		@Override
		public String valueText() {
			return script.text();
		}

		@Override
		public boolean usesScripts() {
			return true;
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			apply(parts, force, null);
		}

		@Override
		public void apply(ChunkParts parts, boolean force, ChunkCoord coord) {
			script.evaluate(ScriptChunk.of(parts, coord).variables());
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof Custom other && script.text().equals(other.script.text());
		}

		@Override
		public int hashCode() {
			return script.text().hashCode();
		}

		@Override
		public String toString() {
			return toText();
		}
	}

	/**
	 * {@code Script}: a Groovy script that defines the function {@code apply(chunk)} (required), which edits the chunk
	 * (see {@link ScriptChunk}), and optionally {@code before()} and {@code after()}, called by {@link Changes#before()}
	 * and {@link Changes#after()}. State shared between the calls lives in variables assigned without {@code def}, see
	 * {@link ScriptSession}. The {@code force} mode makes no difference.
	 *
	 * <p>Only exists if scripts are enabled; runs arbitrary code, see {@link de.mcaseserver.core.script.ScriptEngine}.
	 * A script that fails keeps the region from being changed. Equality is by script text; every field has its own
	 * session.
	 *
	 * <p>Ported from MCA Selector (net.querz.mcaselector.changer.fields.ScriptField), MIT License. Not ported:
	 * {@code matchesRegion}, and the script is the text itself, not a file path.
	 */
	final class Script implements Field {
		private final CompiledScript script;
		private final ScriptSession session;

		public Script(CompiledScript script) {
			this.script = java.util.Objects.requireNonNull(script, "script");
			if (!script.defines("apply", 1)) {
				throw new IllegalArgumentException("script must define the function apply(chunk)");
			}
			this.session = script.newSession();
		}

		public String code() {
			return script.text();
		}

		@Override
		public FieldType type() {
			return FieldType.SCRIPT;
		}

		@Override
		public String valueText() {
			return script.text();
		}

		@Override
		public boolean usesScripts() {
			return true;
		}

		@Override
		public void apply(ChunkParts parts, boolean force) {
			apply(parts, force, null);
		}

		@Override
		public void apply(ChunkParts parts, boolean force, ChunkCoord coord) {
			session.call("apply", ScriptChunk.of(parts, coord));
		}

		@Override
		public void before() {
			session.callIfDefined("before");
		}

		@Override
		public void after() {
			session.callIfDefined("after");
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof Script other && script.text().equals(other.script.text());
		}

		@Override
		public int hashCode() {
			return script.text().hashCode();
		}

		@Override
		public String toString() {
			return toText();
		}
	}
}
