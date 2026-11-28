package de.mcaseserver.web.testsupport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds ZIP archives for upload tests. */
public final class Zips {
	private Zips() {
	}

	/** Deterministic bytes that differ per seed. */
	public static byte[] bytes(int size, long seed) {
		byte[] data = new byte[size];
		new Random(seed).nextBytes(data);
		return data;
	}

	/** Archive with the entries in map order; names are used verbatim (also unsafe ones). */
	public static byte[] zip(Map<String, byte[]> entries) {
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (ZipOutputStream zip = new ZipOutputStream(out)) {
				for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
					zip.putNextEntry(new ZipEntry(entry.getKey()));
					zip.write(entry.getValue());
					zip.closeEntry();
				}
			}
			return out.toByteArray();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Archive of the files below the given folders of {@code root} (for example region, entities, poi). */
	public static byte[] zipFolders(Path root, String prefix, String... folders) {
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (ZipOutputStream zip = new ZipOutputStream(out)) {
				for (String folder : folders) {
					Path base = root.resolve(folder);
					if (!Files.isDirectory(base)) {
						continue;
					}
					try (Stream<Path> files = Files.list(base)) {
						for (Path file : files.sorted().toList()) {
							zip.putNextEntry(new ZipEntry(prefix + folder + "/" + file.getFileName()));
							zip.write(Files.readAllBytes(file));
							zip.closeEntry();
						}
					}
				}
			}
			return out.toByteArray();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Archive with one entry of {@code size} zero bytes (compresses to about a thousandth of that). */
	public static byte[] zeros(String name, long size, Map<String, byte[]> before) {
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			try (ZipOutputStream zip = new ZipOutputStream(out)) {
				zip.setLevel(Deflater.BEST_SPEED);
				for (Map.Entry<String, byte[]> entry : before.entrySet()) {
					zip.putNextEntry(new ZipEntry(entry.getKey()));
					zip.write(entry.getValue());
					zip.closeEntry();
				}
				zip.putNextEntry(new ZipEntry(name));
				byte[] block = new byte[1 << 20];
				long left = size;
				while (left > 0) {
					int n = (int) Math.min(block.length, left);
					zip.write(block, 0, n);
					left -= n;
				}
				zip.closeEntry();
			}
			return out.toByteArray();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Archive of {@code count} empty directory entries plus the given entries first. */
	public static byte[] manyDirectories(int count, Map<String, byte[]> first) {
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream(count * 100);
			try (ZipOutputStream zip = new ZipOutputStream(out)) {
				for (Map.Entry<String, byte[]> entry : first.entrySet()) {
					zip.putNextEntry(new ZipEntry(entry.getKey()));
					zip.write(entry.getValue());
					zip.closeEntry();
				}
				for (int i = 0; i < count; i++) {
					ZipEntry entry = new ZipEntry("d" + i + "/");
					entry.setMethod(ZipEntry.STORED);
					entry.setSize(0);
					entry.setCompressedSize(0);
					entry.setCrc(0);
					zip.putNextEntry(entry);
					zip.closeEntry();
				}
			}
			return out.toByteArray();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
