package de.mcaseserver.core.change;

import static org.junit.jupiter.api.Assertions.assertEquals;

import de.mcaseserver.core.chunk.BlockReplacement;
import de.mcaseserver.core.chunk.SectionRange;
import de.mcaseserver.core.filter.NameRegistries;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.region.CompressionType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Random changes: the canonical text parses back to the same changes; random text never fails unexpectedly. */
class ChangeRoundTripTest {
	private static final NameRegistries REGISTRIES = NameRegistries.bundled();
	private static final String[] BLOCKS = {"minecraft:stone", "minecraft:dirt", "minecraft:oak_log",
		"minecraft:deepslate", "minecraft:chest"};
	private static final String[] CUSTOM_BLOCKS = {"mod:thing", "my_pack:a/b", "x.y:z-1"};
	private static final String[] BIOMES = {"minecraft:plains", "minecraft:desert", "minecraft:dark_forest"};
	private static final String[] STATUSES = {"full", "empty", "features", "structure_starts", "light"};
	private static final String[] STRUCTURES = {"village", "minecraft:mineshaft", "Village", "igloo"};

	private static <T> T pick(Random rnd, T[] values) {
		return values[rnd.nextInt(values.length)];
	}

	private static Field randomField(Random rnd) {
		return switch (rnd.nextInt(18)) {
			case 0 -> new Field.DataVersion(2834 + rnd.nextInt(5023 - 2834 + 1));
			case 1 -> new Field.InhabitedTime(rnd.nextLong() >> rnd.nextInt(64));
			case 2 -> new Field.Timestamp(rnd.nextInt());
			case 3 -> new Field.Compression(pick(rnd, new CompressionType[] {CompressionType.GZIP, CompressionType.ZLIB,
				CompressionType.NONE, CompressionType.LZ4}));
			case 4 -> new Field.LastUpdate(rnd.nextLong() >> rnd.nextInt(64));
			case 5 -> rnd.nextInt(4) == 0 ? new Field.Status("my_mod:" + pick(rnd, STATUSES), true)
					: new Field.Status(pick(rnd, STATUSES), false);
			case 6 -> rnd.nextInt(4) == 0 ? new Field.Biome(pick(rnd, CUSTOM_BLOCKS), true)
					: new Field.Biome(pick(rnd, BIOMES), false);
			case 7 -> randomReplaceBlocks(rnd);
			case 8 -> new Field.DeleteEntities();
			case 9 -> new Field.DeleteSections(randomRanges(rnd));
			case 10 -> new Field.FixStatus();
			case 11 -> new Field.FixHeightmaps();
			case 12 -> new Field.DeleteStructureReference(randomStructures(rnd));
			case 13 -> new Field.PreventRetrogen();
			case 14 -> new Field.ForceBlend();
			case 15 -> new Field.RemoveLightingInfo();
			case 16 -> new Field.LightPopulated((byte) rnd.nextInt(2));
			default -> new Field.FixStructureReferences();
		};
	}

	private static List<SectionRange> randomRanges(Random rnd) {
		if (rnd.nextInt(5) == 0) {
			return List.of(SectionRange.ALL);
		}
		List<SectionRange> ranges = new ArrayList<>();
		int count = 1 + rnd.nextInt(4);
		for (int i = 0; i < count; i++) {
			int from = rnd.nextInt(60) - 30;
			switch (rnd.nextInt(4)) {
				case 0 -> ranges.add(new SectionRange(from, from));
				case 1 -> ranges.add(new SectionRange(from, Integer.MAX_VALUE));
				case 2 -> ranges.add(new SectionRange(Integer.MIN_VALUE, from));
				default -> ranges.add(new SectionRange(from, from + rnd.nextInt(30)));
			}
		}
		return ranges;
	}

	private static List<String> randomStructures(Random rnd) {
		List<String> names = new ArrayList<>();
		int count = 1 + rnd.nextInt(3);
		for (int i = 0; i < count; i++) {
			names.add(rnd.nextInt(4) == 0 ? "'" + pick(rnd, CUSTOM_BLOCKS) + "'" : pick(rnd, STRUCTURES));
		}
		return names;
	}

	private static Field randomReplaceBlocks(Random rnd) {
		Map<String, BlockReplacement> map = new LinkedHashMap<>();
		int count = 1 + rnd.nextInt(3);
		for (int i = 0; i < count; i++) {
			String from = rnd.nextInt(4) == 0 ? pick(rnd, CUSTOM_BLOCKS) : pick(rnd, BLOCKS);
			CompoundTag tile = rnd.nextBoolean() ? null : tile(rnd);
			BlockReplacement to;
			switch (rnd.nextInt(3)) {
				case 0 -> to = BlockReplacement.ofName(pick(rnd, BLOCKS), tile);
				case 1 -> to = BlockReplacement.ofName(pick(rnd, CUSTOM_BLOCKS), tile);
				default -> {
					CompoundTag state = new CompoundTag();
					state.putString("Name", pick(rnd, BLOCKS));
					if (rnd.nextBoolean()) {
						CompoundTag props = new CompoundTag();
						props.putString("axis", "x");
						props.putString("waterlogged", "false");
						state.put("Properties", props);
					}
					to = BlockReplacement.ofState(state, tile);
				}
			}
			map.put(from, to);
		}
		return new Field.ReplaceBlocks(map);
	}

	private static CompoundTag tile(Random rnd) {
		CompoundTag tile = new CompoundTag();
		tile.putString("id", "minecraft:chest");
		tile.putString("CustomName", "quote \" and \\ and ; and , and = ' done");
		tile.putInt("n", rnd.nextInt());
		tile.putByte("b", (byte) rnd.nextInt());
		tile.putLong("l", rnd.nextLong());
		tile.putDouble("d", rnd.nextInt(1000) / 8.0);
		tile.putIntArray("pos", new int[] {1, 2, 3});
		tile.put("empty", new CompoundTag());
		return tile;
	}

	@Test
	void canonicalTextParsesBackToTheSameChanges() throws ChangeParseException {
		Random rnd = new Random(2024);
		for (int round = 0; round < 1500; round++) {
			List<Field> fields = new ArrayList<>();
			int count = 1 + rnd.nextInt(5);
			for (int i = 0; i < count; i++) {
				fields.add(randomField(rnd));
			}
			Changes changes = new Changes(fields);
			String text = changes.toString();
			Changes parsed = ChangeParser.parse(text, REGISTRIES);
			assertEquals(changes, parsed, text);
			assertEquals(text, parsed.toString());
		}
	}

	@Test
	void randomTextEitherParsesOrReportsAParseException() {
		Random rnd = new Random(77);
		String[] pieces = {"Status", "=", " ", ",", "\"", "'", "full", "ReplaceBlocks", "stone", "{", "}", ";", "[", "]",
			"DeleteSections", "1:5", ":", "-", "true", "\\", "Biome", "plains", "DataVersion", "3000", "Custom",
			"InhabitedTime", "99999999999999999999", "ä", "\n"};
		for (int round = 0; round < 4000; round++) {
			StringBuilder sb = new StringBuilder();
			int length = rnd.nextInt(14);
			for (int i = 0; i < length; i++) {
				sb.append(pieces[rnd.nextInt(pieces.length)]);
			}
			String text = sb.toString();
			try {
				Changes parsed = ChangeParser.parse(text, REGISTRIES);
				assertEquals(parsed, ChangeParser.parse(parsed.toString(), REGISTRIES), text);
			} catch (ChangeParseException expected) {
				assertEquals(true, expected.position() >= 0 && expected.position() <= text.length(), text);
			}
		}
	}
}
