package de.mcaseserver.web.ops;

import de.mcaseserver.core.ops.RegionFolders;
import de.mcaseserver.core.region.RegionReadLimits;
import de.mcaseserver.core.selection.ChunkCoord;
import de.mcaseserver.core.selection.RegionCoord;
import de.mcaseserver.core.selection.Selection;
import de.mcaseserver.web.testsupport.RegionFiles;
import de.mcaseserver.web.testsupport.TestProgress;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * A temporary dimension with region, entities and poi files:
 *
 * <pre>
 * r.0.0  region 0..9, entities 0..4, poi 0..9 + 40
 * r.1.0  region 0..2, entities 0..1
 * r.2.0  region 0..1                              (never selected)
 * </pre>
 */
final class OpsWorld {
	static final String DIMENSION = "minecraft:overworld";

	final Path root;
	final RegionFolders folders;
	final Path journal;

	private OpsWorld(Path root) throws IOException {
		this.root = root.toAbsolutePath().normalize();
		this.folders = new RegionFolders(Files.createDirectories(this.root.resolve("region")),
				Files.createDirectories(this.root.resolve("entities")), Files.createDirectories(this.root.resolve("poi")));
		this.journal = this.root.resolve("journal");
	}

	static OpsWorld create(Path tmp) {
		try {
			OpsWorld world = new OpsWorld(tmp);
			RegionFiles.write(world.folders.region(), 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9);
			RegionFiles.write(world.folders.entities(), 0, 0, 0, 1, 2, 3, 4);
			RegionFiles.write(world.folders.poi(), 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 40);
			RegionFiles.write(world.folders.region(), 1, 0, 0, 1, 2);
			RegionFiles.write(world.folders.entities(), 1, 0, 0, 1);
			RegionFiles.write(world.folders.region(), 2, 0, 0, 1);
			return world;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	Path region(int x, int z) {
		return folders.region().resolve("r." + x + "." + z + ".mca");
	}

	Path entities(int x, int z) {
		return folders.entities().resolve("r." + x + "." + z + ".mca");
	}

	Path poi(int x, int z) {
		return folders.poi().resolve("r." + x + "." + z + ".mca");
	}

	/** Chunks 0..3 of region 0.0 and all of region 1.0. */
	static Selection selection() {
		Selection selection = new Selection();
		for (int x = 0; x < 4; x++) {
			selection.addChunk(new ChunkCoord(x, 0));
		}
		selection.addRegion(new RegionCoord(1, 0));
		return selection;
	}

	static Set<RegionCoord> existing(RegionCoord... regions) {
		return Set.of(regions);
	}

	static Set<RegionCoord> existing() {
		return existing(new RegionCoord(0, 0), new RegionCoord(1, 0), new RegionCoord(2, 0));
	}

	DeletePlan plan(Selection selection) throws Exception {
		return DeletePlan.compute(DIMENSION, folders, selection, existing(), RegionReadLimits.DEFAULT,
				new TestProgress(), () -> 0.0, 50.0);
	}

	/** A write context over this world's journal directory. */
	WorldWrite.Context context(de.mcaseserver.core.txn.Transaction.Hooks hooks) {
		return new WorldWrite.Context() {
			@Override
			public de.mcaseserver.core.txn.Transaction.Hooks hooks() {
				return hooks;
			}

			@Override
			public Path journalDir() {
				return journal;
			}

			@Override
			public void progress(long done, long total, String message) {
			}

			@Override
			public boolean cancelled() {
				return false;
			}
		};
	}
}
