package de.mcaseserver.web.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.NoSuchFileException;
import org.junit.jupiter.api.Test;

/** {@link Messages#redactPaths}: absolute server paths never reach the panel. */
class MessagesTest {
	@Test
	void nullBecomesAnEmptyString() {
		assertEquals("", Messages.redactPaths(null));
		assertEquals("", Messages.redactPaths(""));
	}

	@Test
	void messagesWithoutPathsAreUnchanged() {
		assertEquals("chunk is corrupt", Messages.redactPaths("chunk is corrupt"));
		assertEquals("Region r.1.2.mca ist defekt", Messages.redactPaths("Region r.1.2.mca ist defekt"));
	}

	@Test
	void aWindowsPathIsReplacedByItsLastSegment() {
		assertEquals("cannot read r.0.0.mca",
				Messages.redactPaths("cannot read C:\\Users\\admin\\server\\world\\region\\r.0.0.mca"));
		assertEquals("cannot read r.0.0.mca", Messages.redactPaths("cannot read D:/srv/mc/world/region/r.0.0.mca"));
		assertEquals("x", Messages.redactPaths("c:\\x"));
	}

	@Test
	void aPosixPathIsReplacedByItsLastSegment() {
		assertEquals("cannot read r.0.0.mca",
				Messages.redactPaths("cannot read /home/mc/server/world/region/r.0.0.mca"));
		assertEquals("world", Messages.redactPaths("/srv/minecraft/world/"));
		assertEquals("world", Messages.redactPaths("C:\\srv\\minecraft\\world\\"));
	}

	@Test
	void everyPathInOneMessageIsReplaced() {
		assertEquals("move r.0.0.mca.tmp to r.0.0.mca failed",
				Messages.redactPaths("move /a/b/r.0.0.mca.tmp to C:\\x\\y\\r.0.0.mca failed"));
	}

	@Test
	void textAfterAQuotedPathIsKept() {
		assertEquals("file 'r.0.0.mca' is locked", Messages.redactPaths("file '/data/w/r.0.0.mca' is locked"));
		assertEquals("file \"r.0.0.mca\" is locked",
				Messages.redactPaths("file \"C:\\data\\w\\r.0.0.mca\" is locked"));
	}

	@Test
	void theMessageOfARealIoExceptionLosesItsDirectories() {
		String message = new NoSuchFileException("C:\\Users\\admin\\secret-server\\world\\region\\r.5.5.mca")
				.getMessage();
		String redacted = Messages.redactPaths("r.5.5.mca: " + message);
		assertFalse(redacted.contains("secret-server"), redacted);
		assertFalse(redacted.contains("admin"), redacted);
		assertEquals("r.5.5.mca: r.5.5.mca", redacted);
	}

	@Test
	void backslashesAndSlashesMixedInOnePathAreHandled() {
		assertEquals("end.mca", Messages.redactPaths("C:\\a/b\\c/end.mca"));
	}

	@Test
	void redactingTwiceChangesNothing() {
		String once = Messages.redactPaths("cannot read /home/mc/server/world/region/r.0.0.mca");
		assertEquals(once, Messages.redactPaths(once));
	}

	// BUG: the pattern has no boundary before the slash, so any "a/b" in a message is cut to "b" and joined to "a".
	// Reproduction: Messages.redactPaths("nbt tag Foo/Bar missing") returns "nbt tag FooBar missing".
	@Test
	void relativeTextWithASlashIsNotMangled() {
		assertEquals("nbt tag Foo/Bar missing", Messages.redactPaths("nbt tag Foo/Bar missing"));
		assertEquals("this and/or that", Messages.redactPaths("this and/or that"));
	}
}
