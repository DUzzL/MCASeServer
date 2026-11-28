package de.mcaseserver.web.config;

/**
 * Audit log settings.
 *
 * @param retentionDays days audit files are kept, 1..3650
 */
public record AuditConfig(int retentionDays) {

	public static AuditConfig defaults() {
		return new AuditConfig(90);
	}
}
