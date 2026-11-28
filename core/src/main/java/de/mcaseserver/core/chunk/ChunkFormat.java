package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.StringTag;

/**
 * The chunk layout of one DataVersion as far as it matters for writing: where the fields live and how names are
 * spelled. Only DataVersions from {@value #MIN_WRITE_VERSION} (1.18 snapshot 21w37a) to {@value #MAX_WRITE_VERSION}
 * (26.3) can be written; {@link #of(int)} refuses everything else.
 *
 * <p>Version breakpoints (floor lookup, like the version handler of MCA Selector):
 * <ul>
 *   <li>2834: fields inside {@code Level}, sections as {@code Level.Sections} with {@code block_states}/{@code biomes}</li>
 *   <li>2844: flat chunk without {@code Level}, {@code sections}, {@code block_entities}, {@code yPos}</li>
 *   <li>3207: status stored as {@code minecraft:full}</li>
 *   <li>5009: block palette entries are strings or compounds with {@code ""}/{@code id} and {@code properties}</li>
 * </ul>
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.*), MIT License.
 *
 * @param dataVersion      the DataVersion
 * @param levelWrapped     fields are inside a {@code Level} compound (before 2844)
 * @param statusNamespaced the generation status is written with the {@code minecraft:} prefix (3207 and above)
 * @param compactPalettes  block palette entries use the compact form (5009 and above)
 */
public record ChunkFormat(int dataVersion, boolean levelWrapped, boolean statusNamespaced, boolean compactPalettes) {
	/** First writable DataVersion: 1.18 snapshot 21w37a, the first with paletted section containers. */
	public static final int MIN_WRITE_VERSION = 2834;
	/** Last writable DataVersion: the newest version this library was tested against (Minecraft 26.3). */
	public static final int MAX_WRITE_VERSION = 5023;

	/** True if chunks of this DataVersion may be modified. */
	public static boolean isWritable(int dataVersion) {
		return dataVersion >= MIN_WRITE_VERSION && dataVersion <= MAX_WRITE_VERSION;
	}

	/**
	 * The format of a DataVersion.
	 *
	 * @throws UnsupportedVersionException if the version is not writable
	 */
	public static ChunkFormat of(int dataVersion) {
		if (!isWritable(dataVersion)) {
			throw new UnsupportedVersionException(dataVersion);
		}
		return new ChunkFormat(dataVersion, dataVersion < 2844, dataVersion >= 3207, dataVersion >= 5009);
	}

	public String sectionsKey() {
		return levelWrapped ? "Sections" : "sections";
	}

	public String blockEntitiesKey() {
		return levelWrapped ? "TileEntities" : "block_entities";
	}

	public String blockTicksKey() {
		return levelWrapped ? "TileTicks" : "block_ticks";
	}

	public String fluidTicksKey() {
		return levelWrapped ? "LiquidTicks" : "fluid_ticks";
	}

	public String structuresKey() {
		return levelWrapped ? "Structures" : "structures";
	}

	public String structureStartsKey() {
		return levelWrapped ? "Starts" : "starts";
	}

	/** Key of the proto-chunk entity list inside the chunk body. */
	public String protoEntitiesKey() {
		return levelWrapped ? "Entities" : "entities";
	}

	/** The compound that holds the chunk fields: {@code Level} or the root; {@code null} if {@code Level} is absent. */
	public CompoundTag body(CompoundTag root) {
		return levelWrapped ? root.getCompound("Level") : root;
	}

	/** The id of a block palette entry, or {@code null} if it has none. */
	public String blockId(Tag entry) {
		if (compactPalettes) {
			if (entry instanceof StringTag s) {
				return s.value();
			}
			if (entry instanceof CompoundTag c) {
				String id = c.getString("");
				return id != null ? id : c.getString("id");
			}
			return null;
		}
		return entry instanceof CompoundTag c ? c.getString("Name") : null;
	}

	/** A palette entry for a block without properties, in the compound form of this format. */
	public CompoundTag plainBlock(String id) {
		CompoundTag c = new CompoundTag();
		if (compactPalettes) {
			c.putString("", id);
		} else {
			c.putString("Name", id);
		}
		return c;
	}

	/** A generation status as stored in this format: with {@code minecraft:} from 3207, without before. */
	public String statusText(String bareName) {
		return statusNamespaced ? "minecraft:" + bareName : bareName;
	}

	/** The status without namespace prefix, for comparisons (both spellings are accepted in every version). */
	public static String bareStatus(String stored) {
		return stored != null && stored.startsWith("minecraft:") ? stored.substring("minecraft:".length()) : stored;
	}
}
