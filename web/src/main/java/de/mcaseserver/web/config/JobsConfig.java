package de.mcaseserver.web.config;

/**
 * Job bookkeeping.
 *
 * @param retentionDays        days finished jobs stay listed, 1..3650
 * @param exportRetentionHours hours export downloads are kept, 1..87600
 */
public record JobsConfig(int retentionDays, int exportRetentionHours) {

	public static JobsConfig defaults() {
		return new JobsConfig(14, 24);
	}
}
