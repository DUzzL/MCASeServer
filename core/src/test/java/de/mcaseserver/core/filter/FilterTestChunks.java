package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.SimpleChunkData;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.StringTag;
import java.util.ArrayList;
import java.util.List;

/** Hand-built chunks of different layouts for filter tests. */
final class FilterTestChunks {
	static final int DV_1_12 = 1343;
	static final int DV_1_13 = 1628;
	static final int DV_1_17_ENTITIES = 2730;
	static final int DV_21W37A = 2834;
	static final int DV_1_18 = 2860;
	static final int DV_1_21 = 4189;
	static final int DV_26_3 = 5023;

	private FilterTestChunks() {
	}

	/** How block palette entries are written. */
	enum PaletteStyle {
		/** Compound with {@code Name} (before 26.3 snapshot 7). */
		NAME,
		/** Plain string for entries without properties (26.3). */
		STRING,
		/** Compound with an empty-string key for the id (26.3, entries with properties). */
		EMPTY_KEY,
		/** Compound with {@code id}. */
		ID
	}

	/** Describes the content of a chunk; the layout follows from the DataVersion. */
	static final class Spec {
		int dataVersion;
		int x;
		int z;
		String status = "minecraft:full";
		long inhabitedTime = 100;
		long lastUpdate = 200;
		byte light = 1;
		boolean hasDataVersion = true;
		PaletteStyle style = PaletteStyle.NAME;
		List<String> blocks = new ArrayList<>(List.of("minecraft:stone", "minecraft:air"));
		List<String> biomes = new ArrayList<>(List.of("minecraft:plains"));
		List<String> structureReferences = new ArrayList<>();
		List<String> structureStarts = new ArrayList<>();
		List<String> entities = new ArrayList<>();
		int blockEntities;
		int protoEntities;
		int yPos = -4;

		Spec(int dataVersion, int x, int z) {
			this.dataVersion = dataVersion;
			this.x = x;
			this.z = z;
		}

		Spec status(String value) {
			this.status = value;
			return this;
		}

		Spec style(PaletteStyle value) {
			this.style = value;
			return this;
		}

		Spec blocks(String... values) {
			this.blocks = new ArrayList<>(List.of(values));
			return this;
		}

		Spec biomes(String... values) {
			this.biomes = new ArrayList<>(List.of(values));
			return this;
		}

		Spec references(String... values) {
			this.structureReferences = new ArrayList<>(List.of(values));
			return this;
		}

		Spec starts(String... values) {
			this.structureStarts = new ArrayList<>(List.of(values));
			return this;
		}

		Spec entities(String... values) {
			this.entities = new ArrayList<>(List.of(values));
			return this;
		}

		Spec blockEntities(int value) {
			this.blockEntities = value;
			return this;
		}

		Spec protoEntities(int value) {
			this.protoEntities = value;
			return this;
		}

		Spec inhabitedTime(long value) {
			this.inhabitedTime = value;
			return this;
		}

		Spec lastUpdate(long value) {
			this.lastUpdate = value;
			return this;
		}

		Spec light(int value) {
			this.light = (byte) value;
			return this;
		}

		Spec withoutDataVersion() {
			this.hasDataVersion = false;
			return this;
		}

		Spec yPos(int value) {
			this.yPos = value;
			return this;
		}

		boolean levelWrapped() {
			return dataVersion < 2844;
		}

		boolean entitiesFile() {
			return dataVersion >= 2681;
		}

		/** The region chunk root. */
		CompoundTag region() {
			CompoundTag root = new CompoundTag();
			if (hasDataVersion) {
				root.putInt("DataVersion", dataVersion);
			}
			CompoundTag body = levelWrapped() ? new CompoundTag() : root;
			if (levelWrapped()) {
				root.put("Level", body);
			}
			body.putInt("xPos", x);
			body.putInt("zPos", z);
			if (!levelWrapped()) {
				body.putInt("yPos", yPos);
			}
			if (dataVersion >= 1466) {
				body.putString("Status", status);
			}
			body.putLong("InhabitedTime", inhabitedTime);
			body.putLong("LastUpdate", lastUpdate);
			if (dataVersion < 1466) {
				body.putByte("LightPopulated", light);
			} else if (dataVersion >= 1921) {
				body.putByte("isLightOn", light);
			}
			if (dataVersion >= 2834) {
				body.put(levelWrapped() ? "Sections" : "sections", sections());
			} else {
				ListTag sections = new ListTag();
				CompoundTag section = new CompoundTag();
				section.putByte("Y", (byte) 0);
				section.putByteArray("Blocks", new byte[4096]);
				sections.add(section);
				body.put("Sections", sections);
			}
			ListTag blockEntityList = new ListTag();
			for (int i = 0; i < blockEntities; i++) {
				CompoundTag tile = new CompoundTag();
				tile.putString("id", "minecraft:chest");
				blockEntityList.add(tile);
			}
			body.put(levelWrapped() ? "TileEntities" : "block_entities", blockEntityList);
			if (!entitiesFile()) {
				body.put("Entities", entityList());
			}
			if (!levelWrapped()) {
				ListTag proto = new ListTag();
				for (int i = 0; i < protoEntities; i++) {
					proto.add(new CompoundTag());
				}
				body.put("entities", proto);
			}
			body.put(levelWrapped() ? "Structures" : "structures", structures());
			return root;
		}

		/** The entities chunk root, for layouts that store entities separately. */
		CompoundTag entitiesRoot() {
			CompoundTag root = new CompoundTag();
			root.putInt("DataVersion", dataVersion);
			root.put("Entities", entityList());
			return root;
		}

		private ListTag entityList() {
			ListTag list = new ListTag();
			for (String id : entities) {
				CompoundTag entity = new CompoundTag();
				entity.putString("id", id);
				list.add(entity);
			}
			return list;
		}

		private CompoundTag structures() {
			CompoundTag structures = new CompoundTag();
			CompoundTag references = new CompoundTag();
			for (String id : structureReferences) {
				references.putLongArray(id, new long[] {1L, 2L});
			}
			// a structure that is listed but has no references must not count
			references.putLongArray("minecraft:empty_reference", new long[0]);
			structures.put("References", references);
			CompoundTag starts = new CompoundTag();
			for (String id : structureStarts) {
				CompoundTag start = new CompoundTag();
				start.putString("id", id);
				starts.put(id, start);
			}
			CompoundTag invalid = new CompoundTag();
			invalid.putString("id", "INVALID");
			starts.put("minecraft:invalid_start", invalid);
			structures.put(levelWrapped() ? "Starts" : "starts", starts);
			return structures;
		}

		private ListTag sections() {
			ListTag sections = new ListTag();
			CompoundTag first = new CompoundTag();
			CompoundTag second = new CompoundTag();
			first.putByte("Y", (byte) -4);
			second.putByte("Y", (byte) -3);
			ListTag firstPalette = new ListTag();
			ListTag secondPalette = new ListTag();
			for (int i = 0; i < blocks.size(); i++) {
				(i % 2 == 0 ? firstPalette : secondPalette).add(paletteEntry(blocks.get(i), i));
			}
			if (secondPalette.isEmpty()) {
				secondPalette.add(paletteEntry("minecraft:air", 0));
			}
			CompoundTag firstStates = new CompoundTag();
			firstStates.put("palette", firstPalette);
			first.put("block_states", firstStates);
			CompoundTag secondStates = new CompoundTag();
			secondStates.put("palette", secondPalette);
			second.put("block_states", secondStates);
			ListTag firstBiomes = new ListTag();
			ListTag secondBiomes = new ListTag();
			for (int i = 0; i < biomes.size(); i++) {
				(i % 2 == 0 ? firstBiomes : secondBiomes).add(new StringTag(biomes.get(i)));
			}
			CompoundTag biomeA = new CompoundTag();
			biomeA.put("palette", firstBiomes);
			first.put("biomes", biomeA);
			CompoundTag biomeB = new CompoundTag();
			biomeB.put("palette", secondBiomes);
			second.put("biomes", biomeB);
			sections.add(first);
			sections.add(second);
			return sections;
		}

		private Tag paletteEntry(String id, int index) {
			return switch (style) {
				case STRING -> {
					// entries without properties are plain strings; give every other entry properties
					if (index % 2 == 0) {
						yield new StringTag(id);
					}
					CompoundTag withProperties = new CompoundTag();
					withProperties.putString("", id);
					withProperties.put("properties", new CompoundTag());
					yield withProperties;
				}
				case EMPTY_KEY -> {
					CompoundTag c = new CompoundTag();
					c.putString("", id);
					yield c;
				}
				case ID -> {
					CompoundTag c = new CompoundTag();
					c.putString("id", id);
					yield c;
				}
				case NAME -> {
					CompoundTag c = new CompoundTag();
					c.putString("Name", id);
					yield c;
				}
			};
		}

		/** Chunk data with the region chunk and, if the layout has one, the entities chunk. */
		SimpleChunkData.Builder data() {
			SimpleChunkData.Builder builder = SimpleChunkData.at(x, z).region(region());
			if (entitiesFile()) {
				builder.entities(entitiesRoot());
			}
			return builder;
		}
	}

	static Spec spec(int dataVersion, int x, int z) {
		Spec spec = new Spec(dataVersion, x, z);
		if (dataVersion >= 5009) {
			spec.style = PaletteStyle.STRING;
		}
		return spec;
	}
}
