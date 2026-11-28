package de.mcaseserver.web.config;

/**
 * Argon2id cost parameters for new password hashes.
 *
 * @param memoryKiB   memory cost in KiB, 8192..1048576
 * @param iterations  time cost, 1..10
 * @param parallelism lanes, 1..4
 */
public record Argon2Config(int memoryKiB, int iterations, int parallelism) {

	public static Argon2Config defaults() {
		return new Argon2Config(65536, 3, 1);
	}
}
