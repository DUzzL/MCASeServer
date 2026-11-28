package de.mcaseserver.web.config;

/**
 * Authentication section of the panel configuration.
 *
 * @param minPermissionLevel          minimum Minecraft OP level (1..4) required for panel access
 * @param requireTotp                 refuse login for accounts without TOTP
 * @param allowIngameTokenLogin       allow {@code /mcaseserver login} one-time links
 * @param trustProxyForwardedIdentity accept an identity asserted by a trusted proxy (reserved, default off)
 * @param stepUpGraceMinutes          minutes (0..60) during which a successful step-up is reused; 0 = every time
 * @param argon2                      password hashing cost
 */
public record AuthConfig(int minPermissionLevel, boolean requireTotp, boolean allowIngameTokenLogin,
		boolean trustProxyForwardedIdentity, int stepUpGraceMinutes, Argon2Config argon2) {

	public static AuthConfig defaults() {
		return new AuthConfig(4, false, true, false, 0, Argon2Config.defaults());
	}
}
