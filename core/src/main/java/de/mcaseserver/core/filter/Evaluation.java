package de.mcaseserver.core.filter;

import de.mcaseserver.core.chunk.ChunkAccessor;
import de.mcaseserver.core.chunk.ChunkAccessors;
import de.mcaseserver.core.chunk.ChunkData;
import java.util.Objects;

/**
 * State of evaluating a filter on one chunk. Filters that cannot decide because the DataVersion of the chunk does not
 * provide the data they need call {@link #markUnsupported()}; the chunk is then never a match, whatever the rest of
 * the filter tree says (a negated group must not turn "unknown" into "match").
 *
 * <p>Only filters that are actually evaluated can mark the chunk: a filter skipped by short-circuit evaluation does
 * not. Not thread-safe; create one per chunk.
 */
public final class Evaluation {
	private final ChunkData data;
	private final FilterContext context;
	private ChunkAccessor accessor;
	private boolean unsupported;

	public Evaluation(ChunkData data, FilterContext context) {
		this.data = Objects.requireNonNull(data, "data");
		this.context = Objects.requireNonNull(context, "context");
	}

	public ChunkData data() {
		return data;
	}

	public FilterContext context() {
		return context;
	}

	/**
	 * The version-aware accessor of the chunk. Decodes the region chunk (or the first part that exists) on first use
	 * to read the DataVersion.
	 */
	public ChunkAccessor accessor() {
		if (accessor == null) {
			accessor = ChunkAccessors.forChunk(data);
		}
		return accessor;
	}

	public void markUnsupported() {
		unsupported = true;
	}

	/** True if an evaluated filter could not handle the DataVersion of the chunk. */
	public boolean unsupported() {
		return unsupported;
	}
}
