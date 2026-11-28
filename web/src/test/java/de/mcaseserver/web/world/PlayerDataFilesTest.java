package de.mcaseserver.web.world;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.mcaseserver.core.filter.FilterContext.PlayerPoint;
import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.ListTag;
import de.mcaseserver.core.nbt.NamedTag;
import de.mcaseserver.core.nbt.NbtLimits;
import de.mcaseserver.core.nbt.NbtWriter;
import de.mcaseserver.core.nbt.Tag;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Saved player positions and respawn points from {@code players/data}; damaged files must only drop that player. */
class PlayerDataFilesTest {
	private static final String NETHER = "minecraft:the_nether";
	private static final String OVERWORLD = "minecraft:overworld";
	private static final UUID A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
	private static final UUID B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
	private static final UUID C = UUID.fromString("00000000-0000-0000-0000-00000000000c");

	@TempDir
	Path dir;

	private static byte[] gzip(byte[] data) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
			gz.write(data);
		}
		return out.toByteArray();
	}

	private static byte[] nbt(CompoundTag root) {
		return NbtWriter.toBytes(new NamedTag("", root), NbtLimits.DEFAULT);
	}

	private Path put(String fileName, byte[] bytes) throws IOException {
		Path file = dir.resolve(fileName);
		Files.write(file, bytes);
		return file;
	}

	private void putPlayer(UUID id, CompoundTag root) throws IOException {
		put(id + ".dat", gzip(nbt(root)));
	}

	private static ListTag doubles(double... values) {
		ListTag list = new ListTag();
		for (double v : values) {
			list.add(new Tag.DoubleTag(v));
		}
		return list;
	}

	private static CompoundTag respawn(String dimension, int... pos) {
		CompoundTag respawn = new CompoundTag();
		respawn.putString("dimension", dimension);
		respawn.putIntArray("pos", pos);
		return respawn;
	}

	// ------------------------------------------------------------------ happy paths

	@Test
	void readsPositionAndDimensionAsChunkCoordinates() throws IOException {
		CompoundTag root = new CompoundTag();
		root.put("Pos", doubles(100.5, 64.0, -20.2));
		root.putString("Dimension", NETHER);
		putPlayer(A, root);

		PlayerDataFiles.Players players = PlayerDataFiles.read(dir);

		assertEquals(Map.of(A, new PlayerPoint(NETHER, 6, -2)), players.locations(), "floor(100.5)>>4 and floor(-20.2)>>4");
		assertTrue(players.spawns().isEmpty());
	}

	@Test
	void aMissingDimensionMeansTheOverworld() throws IOException {
		CompoundTag root = new CompoundTag();
		root.put("Pos", doubles(0, 70, 0));
		putPlayer(A, root);
		assertEquals(new PlayerPoint(OVERWORLD, 0, 0), PlayerDataFiles.read(dir).locations().get(A));
	}

	@Test
	void readsThe26xRespawnCompound() throws IOException {
		CompoundTag root = new CompoundTag();
		root.put("respawn", respawn(NETHER, 32, 70, -1));
		putPlayer(A, root);

		PlayerDataFiles.Players players = PlayerDataFiles.read(dir);

		assertEquals(Map.of(A, new PlayerPoint(NETHER, 2, -1)), players.spawns());
		assertTrue(players.locations().isEmpty(), "no Pos tag");
	}

	@Test
	void readsTheLegacySpawnFields() throws IOException {
		CompoundTag root = new CompoundTag();
		root.putInt("SpawnX", -17);
		root.putInt("SpawnY", 64);
		root.putInt("SpawnZ", 48);
		root.putString("SpawnDimension", "minecraft:the_end");
		putPlayer(A, root);

		assertEquals(Map.of(A, new PlayerPoint("minecraft:the_end", -2, 3)), PlayerDataFiles.read(dir).spawns());
	}

	@Test
	void legacySpawnWithoutDimensionIsTheOverworld() throws IOException {
		CompoundTag root = new CompoundTag();
		root.putInt("SpawnX", 16);
		root.putInt("SpawnZ", 16);
		putPlayer(A, root);
		assertEquals(new PlayerPoint(OVERWORLD, 1, 1), PlayerDataFiles.read(dir).spawns().get(A));
	}

	@Test
	void aMalformedRespawnCompoundDoesNotFallBackToLegacyFields() throws IOException {
		CompoundTag root = new CompoundTag();
		root.put("respawn", respawn(OVERWORLD, 1, 2));
		root.putInt("SpawnX", 160);
		root.putInt("SpawnZ", 160);
		putPlayer(A, root);
		assertTrue(PlayerDataFiles.read(dir).spawns().isEmpty());
	}

	@Test
	void coordinatesAtTheLimitAreAcceptedAndBeyondAreNot() throws IOException {
		CompoundTag edge = new CompoundTag();
		edge.put("Pos", doubles(3.0e7, 0, -3.0e7));
		putPlayer(A, edge);
		CompoundTag beyond = new CompoundTag();
		beyond.put("Pos", doubles(3.0e7 + 1, 0, 0));
		putPlayer(B, beyond);

		Map<UUID, PlayerPoint> locations = PlayerDataFiles.read(dir).locations();
		assertEquals(new PlayerPoint(OVERWORLD, 1_875_000, -1_875_000), locations.get(A));
		assertFalse(locations.containsKey(B));
	}

	@Test
	void aMissingOrEmptyFolderGivesNoPlayers() throws IOException {
		assertTrue(PlayerDataFiles.read(dir.resolve("absent")).locations().isEmpty());
		assertTrue(PlayerDataFiles.read(dir).spawns().isEmpty());
		Path file = put("plain-file", new byte[] {1});
		PlayerDataFiles.Players onFile = PlayerDataFiles.read(file);
		assertTrue(onFile.locations().isEmpty() && onFile.spawns().isEmpty());
	}

	// ------------------------------------------------------------------ damaged input

	@Test
	void damagedFilesAreSkippedAndOthersStillLoad() throws IOException {
		CompoundTag good = new CompoundTag();
		good.put("Pos", doubles(16, 0, 16));
		putPlayer(A, good);

		byte[] valid = gzip(nbt(good));
		put(B + ".dat", Arrays.copyOf(valid, valid.length / 2));
		put(C + ".dat", "this is not gzip".getBytes(StandardCharsets.UTF_8));

		PlayerDataFiles.Players players = assertDoesNotThrow(() -> PlayerDataFiles.read(dir));
		assertEquals(Map.of(A, new PlayerPoint(OVERWORLD, 1, 1)), players.locations());
	}

	@Test
	void anEmptyFileAndGzipOfGarbageAreSkipped() throws IOException {
		put(A + ".dat", new byte[0]);
		put(B + ".dat", gzip(new byte[] {1, 2, 3, 4, 5}));
		put(C + ".dat", gzip(new byte[0]));
		PlayerDataFiles.Players players = assertDoesNotThrow(() -> PlayerDataFiles.read(dir));
		assertTrue(players.locations().isEmpty() && players.spawns().isEmpty());
	}

	@Test
	void aRootThatIsNotACompoundIsSkipped() throws IOException {
		// TAG_List (9) as the root tag, with an empty name and an empty end-typed list.
		put(A + ".dat", gzip(new byte[] {9, 0, 0, 0, 0, 0, 0, 0, 0}));
		PlayerDataFiles.Players players = assertDoesNotThrow(() -> PlayerDataFiles.read(dir));
		assertTrue(players.locations().isEmpty());
	}

	@Test
	void anOversizedFileIsSkippedWithoutReadingIt() throws IOException {
		CompoundTag good = new CompoundTag();
		good.put("Pos", doubles(0, 0, 0));
		byte[] valid = gzip(nbt(good));
		byte[] oversized = new byte[(4 << 20) + 1];
		System.arraycopy(valid, 0, oversized, 0, valid.length);
		put(A + ".dat", oversized);
		assertTrue(PlayerDataFiles.read(dir).locations().isEmpty());
	}

	@Test
	void aGzipBombIsSkipped() throws IOException {
		put(A + ".dat", gzip(new byte[20 << 20]));
		assertTrue(Files.size(dir.resolve(A + ".dat")) < (4 << 20), "the bomb itself is small");
		PlayerDataFiles.Players players = assertDoesNotThrow(() -> PlayerDataFiles.read(dir));
		assertTrue(players.locations().isEmpty());
	}

	@Test
	void fileNamesThatAreNotLowerCaseUuidsAreIgnored() throws IOException {
		CompoundTag good = new CompoundTag();
		good.put("Pos", doubles(0, 0, 0));
		byte[] bytes = gzip(nbt(good));
		put("not-a-uuid.dat", bytes);
		put("0000000000000000000000000000000a.dat", bytes);
		put("00000000-0000-0000-0000-00000000000A.dat", bytes);
		put("00000000-0000-0000-0000-00000000000b.dat_old", bytes);
		put("00000000-0000-0000-0000-00000000000b.dat.tmp", bytes);
		put(C + ".dat", bytes);
		Files.createDirectory(dir.resolve("00000000-0000-0000-0000-00000000000d.dat"));

		Map<UUID, PlayerPoint> locations = PlayerDataFiles.read(dir).locations();
		assertEquals(Map.of(C, new PlayerPoint(OVERWORLD, 0, 0)), locations, "only the lower-case UUID file counts");
	}

	@Test
	void nonFiniteAndHugeCoordinatesAreSkipped() throws IOException {
		double[][] bad = {{Double.NaN, 0, 0}, {0, 0, Double.NaN}, {Double.POSITIVE_INFINITY, 0, 0},
				{0, 0, Double.NEGATIVE_INFINITY}, {1e308, 0, 0}, {0, 0, -1e300}, {-3.0000001e7, 0, 0}};
		for (int i = 0; i < bad.length; i++) {
			CompoundTag root = new CompoundTag();
			root.put("Pos", doubles(bad[i]));
			putPlayer(new UUID(0, i + 1), root);
		}
		CompoundTag spawn = new CompoundTag();
		spawn.putDouble("SpawnX", Double.NaN);
		spawn.putDouble("SpawnZ", 0);
		putPlayer(new UUID(0, 100), spawn);
		CompoundTag spawnHuge = new CompoundTag();
		spawnHuge.putDouble("SpawnX", 5e9);
		spawnHuge.putDouble("SpawnZ", 0);
		putPlayer(new UUID(0, 101), spawnHuge);

		PlayerDataFiles.Players players = assertDoesNotThrow(() -> PlayerDataFiles.read(dir));
		assertTrue(players.locations().isEmpty(), players.locations().toString());
		assertTrue(players.spawns().isEmpty(), players.spawns().toString());
	}

	@Test
	void malformedPositionAndSpawnTagsAreIgnored() throws IOException {
		CompoundTag twoValues = new CompoundTag();
		twoValues.put("Pos", doubles(1, 2));
		putPlayer(A, twoValues);
		CompoundTag strings = new CompoundTag();
		ListTag list = new ListTag();
		list.add(new Tag.StringTag("1"));
		list.add(new Tag.StringTag("2"));
		list.add(new Tag.StringTag("3"));
		strings.put("Pos", list);
		putPlayer(B, strings);
		CompoundTag badDimension = new CompoundTag();
		badDimension.put("Pos", doubles(0, 0, 0));
		badDimension.putString("Dimension", "../../etc");
		putPlayer(C, badDimension);
		CompoundTag respawnShort = new CompoundTag();
		respawnShort.put("respawn", respawn(OVERWORLD, 1, 2));
		putPlayer(new UUID(0, 9), respawnShort);

		PlayerDataFiles.Players players = assertDoesNotThrow(() -> PlayerDataFiles.read(dir));
		assertTrue(players.locations().isEmpty(), players.locations().toString());
		assertTrue(players.spawns().isEmpty());
	}

	@Test
	void locationAndSpawnHelpersReturnNullForEmptyCompounds() {
		assertNull(PlayerDataFiles.location(new CompoundTag()));
		assertNull(PlayerDataFiles.spawn(new CompoundTag()));
	}

	// ------------------------------------------------------------------ merge

	@Test
	void livePositionsWinOverSavedOnesForTheSamePlayer() {
		PlayerPoint savedA = new PlayerPoint(OVERWORLD, 1, 1);
		PlayerPoint liveA = new PlayerPoint(OVERWORLD, 50, 50);
		PlayerPoint savedB = new PlayerPoint(NETHER, 2, 2);
		PlayerPoint liveC = new PlayerPoint(OVERWORLD, 3, 3);

		List<PlayerPoint> merged = PlayerDataFiles.merge(Map.of(A, savedA, B, savedB), Map.of(A, liveA, C, liveC));

		assertEquals(3, merged.size());
		assertTrue(merged.contains(liveA));
		assertFalse(merged.contains(savedA), "the stale saved position of an online player is dropped");
		assertTrue(merged.contains(savedB));
		assertTrue(merged.contains(liveC));
	}

	@Test
	void mergingNothingGivesNothing() {
		assertTrue(PlayerDataFiles.merge(Map.of(), Map.of()).isEmpty());
	}
}
