package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.Tag;
import de.mcaseserver.core.nbt.Tag.ByteTag;
import de.mcaseserver.core.nbt.Tag.DoubleTag;
import de.mcaseserver.core.nbt.Tag.IntArrayTag;
import de.mcaseserver.core.nbt.Tag.IntTag;
import de.mcaseserver.core.nbt.Tag.LongArrayTag;
import de.mcaseserver.core.nbt.Tag.LongTag;
import de.mcaseserver.core.nbt.Tag.ShortTag;
import de.mcaseserver.core.nbt.TagType;
import de.mcaseserver.core.version.DataVersions;
import java.util.Map;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;

/**
 * Moves chunk data to another position: horizontally by whole chunks and vertically by whole sections. Works on the
 * three parts of a chunk (region chunk, entities chunk, point-of-interest chunk) and mutates the given root in place;
 * callers work on a freshly decoded copy.
 *
 * <p>Changed by a relocation (offset in blocks = offset in chunks/sections times 16):
 * <ul>
 *   <li>region chunk: {@code xPos}/{@code zPos}; block entities (position, plus the positions inside them such as
 *       bee nest flower positions, end gateway exit portals, structure block positions, and the entities stored in
 *       bee nests and spawners); scheduled block and fluid ticks; structure starts (chunk, bounding boxes, child
 *       positions, junctions) and structure references; {@code PostProcessing} (and {@code Lights},
 *       {@code ToBeTicked}, {@code LiquidsToBeTicked} of the {@code Level} layout) shifted by the section offset; the
 *       sections themselves (their {@code Y}); proto-chunk entities</li>
 *   <li>entities chunk: {@code Position}; every entity: {@code Pos}, leash, sleeping position, projectile tile
 *       position, positions of specific entity types, passengers, and compass lodestone positions in carried items</li>
 *   <li>poi chunk: the section keys and the {@code pos} of every record</li>
 * </ul>
 *
 * <p>{@code yPos} is not changed: it is the lowest section of the dimension, not of the data. Sections whose old or
 * new index lies outside the range of the chunk are dropped, like the original does. Sections are only touched if the
 * section offset is not zero.
 *
 * <p>Entity UUIDs are renewed from the given random source (an import creates copies of entities and Minecraft does
 * not tolerate duplicates); with {@link #keepingUuids()} they stay as they are, which makes a relocation there and
 * back the identity.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.*.Relocate / RelocateEntities / RelocatePOI), MIT
 * License. Differences: UUID renewal is optional; the POI relocation keeps negative section keys and keys above 15
 * (the original keeps only 0 to 15); the entity relocation of every version includes the additions of later versions
 * (sniffer, happy ghast, cushion, item components) instead of losing them at 5001; no section is touched without a
 * vertical offset.
 */
public final class ChunkRelocator {
	private static final Pattern SECTION_KEY = Pattern.compile("^-?\\d{1,3}$");

	private record Offset(int x, int y, int z) {
	}

	private final RandomGenerator uuidSource;

	/** @param uuidSource random source for new entity UUIDs; {@code null} keeps the UUIDs */
	public ChunkRelocator(RandomGenerator uuidSource) {
		this.uuidSource = uuidSource;
	}

	/** A relocator that does not touch entity UUIDs. */
	public static ChunkRelocator keepingUuids() {
		return new ChunkRelocator(null);
	}

	private static Offset blocks(int chunkDx, int sectionDy, int chunkDz) {
		return new Offset(Math.multiplyExact(chunkDx, 16), Math.multiplyExact(sectionDy, 16),
				Math.multiplyExact(chunkDz, 16));
	}

	// ---- region chunk ----

	/**
	 * Relocates a region chunk.
	 *
	 * @return false if the chunk lacks the position fields (it is then unchanged and cannot be relocated)
	 * @throws UnsupportedVersionException if the DataVersion is not writable
	 */
	public boolean relocateRegionChunk(CompoundTag root, int chunkDx, int chunkDz, int sectionDy) {
		ChunkFormat format = ChunkFormat.of(DataVersions.of(root));
		CompoundTag body = format.body(root);
		if (body == null || body.getNumber("xPos") == null || body.getNumber("zPos") == null) {
			return false;
		}
		Offset off = blocks(chunkDx, sectionDy, chunkDz);

		body.putInt("xPos", Math.addExact(body.getInt("xPos", 0), chunkDx));
		body.putInt("zPos", Math.addExact(body.getInt("zPos", 0), chunkDz));

		forEachCompound(body.getList(format.blockEntitiesKey()), tile -> tileEntity(tile, off, format));
		forEachCompound(body.getList(format.blockTicksKey()), tick -> xyz(tick, "x", "y", "z", off));
		forEachCompound(body.getList(format.fluidTicksKey()), tick -> xyz(tick, "x", "y", "z", off));
		forEachCompound(body.getList(format.protoEntitiesKey()), entity -> entity(entity, off, format));

		CompoundTag structures = body.getCompound(format.structuresKey());
		if (structures != null) {
			structures(structures, format, chunkDx, chunkDz, off);
		}

		if (sectionDy != 0) {
			shiftSectionLists(body, "PostProcessing", sectionDy);
			if (format.levelWrapped()) {
				shiftSectionLists(body, "Lights", sectionDy);
				shiftSectionLists(body, "LiquidsToBeTicked", sectionDy);
				shiftSectionLists(body, "ToBeTicked", sectionDy);
			}
			shiftSections(body, format, sectionDy);
		}
		return true;
	}

	private static void shiftSections(CompoundTag body, ChunkFormat format, int sectionDy) {
		ListTag sections = body.getList(format.sectionsKey());
		if (sections == null) {
			return;
		}
		SectionRange found = Heightmaps.findSectionRange(body, sections);
		SectionRange range = found != null ? found : SectionRange.STORABLE;
		ListTag result = new ListTag();
		for (Tag tag : sections.elements()) {
			if (!(tag instanceof CompoundTag section)) {
				continue;
			}
			if (section.getNumber("Y") != null) {
				int y = section.getInt("Y", 0);
				int moved = y + sectionDy;
				if (!range.contains(y) || !range.contains(moved)) {
					continue;
				}
				section.putByte("Y", (byte) moved);
			}
			result.add(section);
		}
		body.put(format.sectionsKey(), result);
	}

	/** Shifts a list of per-section lists (index = section index relative to the lowest section). */
	private static void shiftSectionLists(CompoundTag body, String key, int sectionDy) {
		ListTag list = body.getList(key);
		if (list == null || list.elementType() != TagType.LIST) {
			return;
		}
		ListTag result = new ListTag();
		int size = list.size();
		for (int i = 0; i < size; i++) {
			result.add(new ListTag());
		}
		for (int i = 0; i < size; i++) {
			int target = i + sectionDy;
			if (target >= 0 && target < size) {
				result.set(target, list.get(i));
			}
		}
		body.put(key, result);
	}

	private static void structures(CompoundTag structures, ChunkFormat format, int chunkDx, int chunkDz,
			Offset off) {
		CompoundTag references = structures.getCompound("References");
		if (references != null) {
			for (Map.Entry<String, Tag> entry : references.entrySet()) {
				if (entry.getValue() instanceof LongArrayTag array) {
					long[] values = array.value();
					for (int i = 0; i < values.length; i++) {
						int x = (int) values[i];
						int z = (int) (values[i] >> 32);
						values[i] = (((long) (z + chunkDz) & 0xFFFFFFFFL) << 32) | ((long) (x + chunkDx) & 0xFFFFFFFFL);
					}
				}
			}
		}
		CompoundTag starts = structures.getCompound(format.structureStartsKey());
		if (starts == null) {
			return;
		}
		for (Map.Entry<String, Tag> entry : starts.entrySet()) {
			if (!(entry.getValue() instanceof CompoundTag structure) || "INVALID".equals(structure.getString("id"))) {
				continue;
			}
			addInt(structure, "ChunkX", chunkDx);
			addInt(structure, "ChunkZ", chunkDz);
			boundingBox(structure.getIntArray("BB"), off);
			forEachCompound(structure.getList("Processed"), processed -> {
				addInt(processed, "X", chunkDx);
				addInt(processed, "Z", chunkDz);
			});
			forEachCompound(structure.getList("Children"), child -> {
				xyz(child, "TPX", "TPY", "TPZ", off);
				xyz(child, "PosX", "PosY", "PosZ", off);
				boundingBox(child.getIntArray("BB"), off);
				ListTag entrances = child.getList("Entrances");
				if (entrances != null) {
					for (Tag entrance : entrances.elements()) {
						if (entrance instanceof IntArrayTag box) {
							boundingBox(box.value(), off);
						}
					}
				}
				forEachCompound(child.getList("junctions"), junction ->
						xyz(junction, "source_x", "source_y", "source_z", off));
			});
		}
	}

	private static void boundingBox(int[] box, Offset off) {
		if (box == null || box.length != 6) {
			return;
		}
		box[0] += off.x();
		box[1] += off.y();
		box[2] += off.z();
		box[3] += off.x();
		box[4] += off.y();
		box[5] += off.z();
	}

	// ---- block entities ----

	private void tileEntity(CompoundTag tile, Offset off, ChunkFormat format) {
		xyz(tile, "x", "y", "z", off);
		String id = tile.getString("id", "");
		switch (id) {
			case "minecraft:bee_nest", "minecraft:beehive" -> {
				xyz(tile.getCompound("FlowerPos"), "X", "Y", "Z", off);
				intArrayPos(tile.get("flower_pos"), off);
				forEachCompound(tile.getList("Bees"), bee -> {
					entity(bee.getCompound("EntityData"), off, format);
					entity(bee.getCompound("entity_data"), off, format);
				});
				forEachCompound(tile.getList("bees"), bee -> {
					entity(bee.getCompound("EntityData"), off, format);
					entity(bee.getCompound("entity_data"), off, format);
				});
			}
			case "minecraft:end_gateway" -> {
				xyz(tile.getCompound("ExitPortal"), "X", "Y", "Z", off);
				intArrayPos(tile.get("exit_portal"), off);
			}
			case "minecraft:structure_block" -> xyz(tile, "posX", "posY", "posZ", off);
			case "minecraft:mob_spawner" -> forEachCompound(tile.getList("SpawnPotentials"), potential -> {
				entity(potential.getCompound("Entity"), off, format);
				CompoundTag data = potential.getCompound("data");
				if (data != null) {
					entity(data.getCompound("entity"), off, format);
				}
			});
			default -> {
			}
		}
	}

	// ---- entities ----

	/**
	 * Relocates an entities chunk.
	 *
	 * @return false if the chunk has no {@code Position} (it is then unchanged and cannot be relocated)
	 * @throws UnsupportedVersionException if the DataVersion is not writable
	 */
	public boolean relocateEntitiesChunk(CompoundTag root, int chunkDx, int chunkDz, int sectionDy) {
		ChunkFormat format = ChunkFormat.of(DataVersions.of(root));
		int[] position = root.getIntArray("Position");
		if (position == null || position.length != 2) {
			return false;
		}
		Offset off = blocks(chunkDx, sectionDy, chunkDz);
		position[0] = Math.addExact(position[0], chunkDx);
		position[1] = Math.addExact(position[1], chunkDz);
		forEachCompound(root.getList("Entities"), entity -> entity(entity, off, format));
		return true;
	}

	private void entity(CompoundTag entity, Offset off, ChunkFormat format) {
		if (entity == null) {
			return;
		}
		ListTag pos = entity.getList("Pos");
		if (pos != null && pos.size() == 3 && pos.elementType() == TagType.DOUBLE) {
			double[] values = new double[3];
			for (int i = 0; i < 3; i++) {
				values[i] = ((DoubleTag) pos.get(i)).value();
			}
			pos.set(0, new DoubleTag(values[0] + off.x()));
			pos.set(1, new DoubleTag(values[1] + off.y()));
			pos.set(2, new DoubleTag(values[2] + off.z()));
		}

		Tag leash = entity.get("Leash");
		if (leash instanceof CompoundTag c) {
			xyz(c, "X", "Y", "Z", off);
		} else {
			intArrayPos(leash, off);
		}
		xyz(entity, "xTile", "yTile", "zTile", off);
		xyz(entity, "SleepingX", "SleepingY", "SleepingZ", off);
		intArrayPos(entity.get("sleeping_pos"), off);

		switch (entity.getString("id", "")) {
			case "minecraft:dolphin" -> xyz(entity, "TreasurePosX", "TreasurePosY", "TreasurePosZ", off);
			case "minecraft:phantom" -> xyz(entity, "AX", "AY", "AZ", off);
			case "minecraft:shulker" -> xyz(entity, "APX", "APY", "APZ", off);
			case "minecraft:turtle" -> {
				xyz(entity, "HomePosX", "HomePosY", "HomePosZ", off);
				xyz(entity, "TravelPosX", "TravelPosY", "TravelPosZ", off);
			}
			case "minecraft:vex" -> xyz(entity, "BoundX", "BoundY", "BoundZ", off);
			case "minecraft:wandering_trader" -> xyz(entity.getCompound("WanderTarget"), "X", "Y", "Z", off);
			case "minecraft:shulker_bullet" -> {
				xyz(entity.getCompound("Owner"), "X", "Y", "Z", off);
				xyz(entity.getCompound("Target"), "X", "Y", "Z", off);
			}
			case "minecraft:end_crystal" -> {
				xyz(entity.getCompound("BeamTarget"), "X", "Y", "Z", off);
				intArrayPos(entity.get("beam_target"), off);
			}
			case "minecraft:item_frame", "minecraft:glow_item_frame", "minecraft:painting", "minecraft:leash_knot" -> {
				xyz(entity, "TileX", "TileY", "TileZ", off);
				intArrayPos(entity.get("block_pos"), off);
			}
			case "minecraft:villager" -> {
				CompoundTag memories = child(entity.getCompound("Brain"), "memories");
				if (memories != null && !memories.isEmpty()) {
					villagerMemory(memories.getCompound("minecraft:meeting_point"), off);
					villagerMemory(memories.getCompound("minecraft:home"), off);
					villagerMemory(memories.getCompound("minecraft:job_site"), off);
				}
			}
			case "minecraft:pillager", "minecraft:witch", "minecraft:vindicator", "minecraft:ravager",
					"minecraft:illusioner", "minecraft:evoker" ->
				xyz(entity.getCompound("PatrolTarget"), "X", "Y", "Z", off);
			case "minecraft:falling_block" -> {
				CompoundTag data = entity.getCompound("TileEntityData");
				if (data != null) {
					tileEntity(data, off, format);
				}
			}
			case "minecraft:sniffer" -> {
				CompoundTag memories = child(entity.getCompound("Brain"), "memories");
				ListTag value = memories == null ? null : listIn(memories.getCompound("minecraft:sniffer_explored_positions"),
						"value");
				if (value != null && value.elementType() == TagType.COMPOUND) {
					for (Tag element : value.elements()) {
						if (element instanceof CompoundTag explored) {
							intArrayPos(explored.get("pos"), off);
						}
					}
				}
			}
			case "minecraft:happy_ghast" -> intArrayPos(entity.get("home_pos"), off);
			case "minecraft:cushion" -> intArrayPos(entity.get("block_pos"), off);
			default -> {
			}
		}

		forEachCompound(entity.getList("Passengers"), passenger -> entity(passenger, off, format));

		item(entity.getCompound("Item"), off, format);
		forEachCompound(entity.getList("Items"), item -> item(item, off, format));
		forEachCompound(entity.getList("HandItems"), item -> item(item, off, format));
		forEachCompound(entity.getList("ArmorItems"), item -> item(item, off, format));
		CompoundTag equipment = entity.getCompound("equipment");
		if (equipment != null) {
			for (Map.Entry<String, Tag> slot : equipment.entrySet()) {
				if (slot.getValue() instanceof CompoundTag item) {
					item(item, off, format);
				}
			}
		}

		if (uuidSource != null) {
			renewUuid(entity);
		}
	}

	private static CompoundTag child(CompoundTag parent, String key) {
		return parent == null ? null : parent.getCompound(key);
	}

	private static ListTag listIn(CompoundTag parent, String key) {
		return parent == null ? null : parent.getList(key);
	}

	private static void villagerMemory(CompoundTag memory, Offset off) {
		if (memory == null) {
			return;
		}
		Tag pos = memory.get("pos");
		if (pos instanceof IntArrayTag) {
			intArrayPos(pos, off);
		} else if (pos instanceof ListTag list && list.size() == 3 && list.elementType() == TagType.INT) {
			for (int i = 0; i < 3; i++) {
				int delta = i == 0 ? off.x() : i == 1 ? off.y() : off.z();
				list.set(i, new IntTag(((IntTag) list.get(i)).value() + delta));
			}
		}
	}

	/** Items: compass lodestone positions and the items of containers inside items. */
	private void item(CompoundTag item, Offset off, ChunkFormat format) {
		if (item == null) {
			return;
		}
		int version = format.dataVersion();
		if (version >= 3819) {
			CompoundTag components = item.getCompound("components");
			if (components == null) {
				return;
			}
			if ("minecraft:compass".equals(item.getString("id", ""))) {
				if (version >= 3821) {
					CompoundTag tracker = components.getCompound("minecraft:lodestone_tracker");
					CompoundTag target = tracker == null ? null : tracker.getCompound("target");
					if (target != null) {
						intArrayPos(target.get("pos"), off);
					}
				} else {
					CompoundTag target = components.getCompound("minecraft:lodestone_target");
					if (target != null) {
						intArrayPos(target.get("pos"), off);
					}
				}
			}
			ListTag container = components.getList("minecraft:container");
			if (container != null && container.elementType() == TagType.COMPOUND) {
				forEachCompound(container, slot -> item(slot.getCompound("item"), off, format));
			}
			return;
		}
		CompoundTag tag = item.getCompound("tag");
		if (tag == null) {
			return;
		}
		if ("minecraft:compass".equals(item.getString("id", ""))) {
			xyz(tag.getCompound("LodestonePos"), "X", "Y", "Z", off);
		}
		CompoundTag blockEntityTag = tag.getCompound("BlockEntityTag");
		if (blockEntityTag != null) {
			forEachCompound(blockEntityTag.getList("Items"), inner -> item(inner, off, format));
		}
	}

	private void renewUuid(CompoundTag entity) {
		if (entity.containsKey("UUIDMost")) {
			entity.putLong("UUIDMost", uuidSource.nextLong());
		}
		if (entity.containsKey("UUIDLeast")) {
			entity.putLong("UUIDLeast", uuidSource.nextLong());
		}
		int[] uuid = entity.getIntArray("UUID");
		if (uuid != null && uuid.length == 4) {
			for (int i = 0; i < 4; i++) {
				uuid[i] = uuidSource.nextInt();
			}
		}
	}

	// ---- poi ----

	/**
	 * Relocates a point-of-interest chunk.
	 *
	 * @return false if the chunk has no {@code Sections} compound (it is then unchanged and cannot be relocated)
	 * @throws UnsupportedVersionException if the DataVersion is not writable
	 */
	public boolean relocatePoiChunk(CompoundTag root, int chunkDx, int chunkDz, int sectionDy) {
		ChunkFormat.of(DataVersions.of(root));
		CompoundTag sections = root.getCompound("Sections");
		if (sections == null) {
			return false;
		}
		Offset off = blocks(chunkDx, sectionDy, chunkDz);
		CompoundTag result = new CompoundTag();
		for (Map.Entry<String, Tag> entry : sections.entrySet()) {
			if (!(entry.getValue() instanceof CompoundTag section)) {
				continue;
			}
			forEachCompound(section.getList("Records"), record -> intArrayPos(record.get("pos"), off));
			if (sectionDy == 0) {
				result.put(entry.getKey(), section);
			} else if (SECTION_KEY.matcher(entry.getKey()).matches()) {
				int y = Integer.parseInt(entry.getKey()) + sectionDy;
				if (SectionRange.STORABLE.contains(y)) {
					result.put(Integer.toString(y), section);
				}
			}
		}
		root.put("Sections", result);
		return true;
	}

	// ---- helpers ----

	private interface CompoundAction {
		void accept(CompoundTag tag);
	}

	private static void forEachCompound(ListTag list, CompoundAction action) {
		if (list == null) {
			return;
		}
		for (Tag tag : list.elements()) {
			if (tag instanceof CompoundTag compound) {
				action.accept(compound);
			}
		}
	}

	/** Adds the offsets to three integer fields of a compound, keeping the tag types. */
	private static void xyz(CompoundTag tag, String kx, String ky, String kz, Offset off) {
		if (tag != null) {
			addInt(tag, kx, off.x());
			addInt(tag, ky, off.y());
			addInt(tag, kz, off.z());
		}
	}

	private static void addInt(CompoundTag tag, String key, int delta) {
		Tag value = tag.get(key);
		switch (value) {
			case IntTag i -> tag.putInt(key, i.value() + delta);
			case ShortTag s -> tag.putShort(key, (short) (s.value() + delta));
			case ByteTag b -> tag.putByte(key, (byte) (b.value() + delta));
			case LongTag l -> tag.putLong(key, l.value() + delta);
			case null, default -> {
			}
		}
	}

	private static void intArrayPos(Tag tag, Offset off) {
		if (tag instanceof IntArrayTag array && array.value().length == 3) {
			int[] pos = array.value();
			pos[0] += off.x();
			pos[1] += off.y();
			pos[2] += off.z();
		}
	}
}
