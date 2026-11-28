package de.mcaseserver.core.txn;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/** One file-level change of a transaction. */
public sealed interface FileChange {

	Path target();

	/** Checks a written file (temp file before commit, target after commit); throws if it is not as expected. */
	@FunctionalInterface
	interface Verifier {
		void verify(Path written) throws IOException;

		Verifier NONE = written -> {
		};
	}

	/**
	 * Replace or create {@code target} with {@code content}. The verifier runs in addition to the content hash check.
	 */
	// The array is owned by the transaction once passed in; callers must not modify it afterwards.
	@SuppressWarnings("ArrayRecordComponent")
	record Write(Path target, byte[] content, Verifier verifier) implements FileChange {
		public Write {
			Objects.requireNonNull(target, "target");
			Objects.requireNonNull(content, "content");
			Objects.requireNonNull(verifier, "verifier");
		}
	}

	/** Remove {@code target} (no-op if it does not exist when the transaction runs). */
	record Delete(Path target) implements FileChange {
		public Delete {
			Objects.requireNonNull(target, "target");
		}
	}
}
