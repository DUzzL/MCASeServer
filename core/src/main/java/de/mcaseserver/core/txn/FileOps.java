package de.mcaseserver.core.txn;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Durable file primitives used by the transaction layer. */
final class FileOps {
	private FileOps() {
	}

	/** Writes a new file (must not exist), forces it to disk. */
	static void writeNew(Path file, byte[] content) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
			ByteBuffer buffer = ByteBuffer.wrap(content);
			while (buffer.hasRemaining()) {
				channel.write(buffer);
			}
			channel.force(true);
		}
	}

	/** Writes {@code file} atomically: temp file next to it, fsync, atomic rename, directory fsync. */
	static void writeAtomically(Path file, byte[] content) throws IOException {
		Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
		Files.deleteIfExists(tmp);
		writeNew(tmp, content);
		Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		syncDirectory(file.toAbsolutePath().getParent());
	}

	/** Atomic rename inside one directory. Never falls back to copy+delete. */
	static void move(Path from, Path to) throws IOException {
		Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
	}

	/** Forces directory metadata to disk where the platform supports it (POSIX); a no-op on Windows. */
	static void syncDirectory(Path dir) {
		try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
			channel.force(true);
		} catch (IOException | UnsupportedOperationException e) {
			// Windows cannot open directories as channels; NTFS journals metadata itself.
		}
	}

	/** SHA-256 of a regular file (no symlinks), or {@code null} if it does not exist. */
	static String sha256(Path file) throws IOException {
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
			return null;
		}
		if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("not a regular file: " + file.getFileName());
		}
		MessageDigest digest = newDigest();
		try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
			byte[] buffer = new byte[64 * 1024];
			int read;
			while ((read = in.read(buffer)) >= 0) {
				digest.update(buffer, 0, read);
			}
		} catch (NoSuchFileException e) {
			return null;
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	static String sha256(byte[] content) {
		return HexFormat.of().formatHex(newDigest().digest(content));
	}

	private static MessageDigest newDigest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
