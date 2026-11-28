package de.mcaseserver.core.chunk;

import de.mcaseserver.core.nbt.CompoundTag;
import de.mcaseserver.core.nbt.Snbt;

/**
 * What a block is replaced with: a block id or a full block state, optionally with block entity data.
 *
 * <p>The block entity data is stored for every replaced block with its position ({@code x}, {@code y}, {@code z})
 * filled in. A replacement without block entity data removes the block entity at the position.
 *
 * <p>Ported from MCA Selector (net.querz.mcaselector.version.ChunkFilter.BlockReplaceData), MIT License.
 *
 * @param name  the block id (for example {@code minecraft:stone}); {@code null} if {@code state} is given
 * @param state a block state compound ({@code Name}/{@code Properties} or {@code id}/{@code properties}); the keys of
 *              both spellings are accepted and converted to the spelling of the chunk; {@code null} if {@code name}
 *              is given
 * @param tile  block entity data without position, or {@code null}
 */
public record BlockReplacement(String name, CompoundTag state, CompoundTag tile) {

	public BlockReplacement {
		if ((name == null) == (state == null)) {
			throw new IllegalArgumentException("exactly one of name and state is required");
		}
		if (name != null && name.isEmpty()) {
			throw new IllegalArgumentException("empty block name");
		}
		if (state != null) {
			// validates the state
			BlockState.of(state);
			state = state.copy();
		}
		if (tile != null) {
			tile = tile.copy();
		}
	}

	public static BlockReplacement ofName(String name, CompoundTag tile) {
		return new BlockReplacement(name, null, tile);
	}

	public static BlockReplacement ofState(CompoundTag state, CompoundTag tile) {
		return new BlockReplacement(null, state, tile);
	}

	/** The block state to place. */
	public BlockState resolve() {
		return state != null ? BlockState.of(state) : BlockState.plain(name);
	}

	/** Text as accepted by the {@code ReplaceBlocks} field: {@code id}, {@code 'custom:id'} or SNBT, then {@code ;tile}. */
	public String toText() {
		StringBuilder sb = new StringBuilder();
		if (name != null) {
			sb.append(name.startsWith("minecraft:") ? name : "'" + name + "'");
		} else {
			sb.append(Snbt.write(state));
		}
		if (tile != null) {
			sb.append(';').append(Snbt.write(tile));
		}
		return sb.toString();
	}
}
