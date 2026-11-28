package de.mcaseserver.web.config;

/**
 * TLS section of the panel configuration. File names are relative to the server directory unless absolute.
 *
 * @param enabled          terminate TLS inside the panel
 * @param certFile         PEM certificate chain
 * @param keyFile          PEM private key
 * @param keystoreFile     PKCS#12 keystore (alternative to certFile/keyFile)
 * @param keystorePassword password of the keystore; never logged, see {@link #toString()}
 * @param hsts             send {@code Strict-Transport-Security} on secure responses
 */
public record TlsConfig(boolean enabled, String certFile, String keyFile, String keystoreFile,
		String keystorePassword, boolean hsts) {

	public static TlsConfig defaults() {
		return new TlsConfig(false, "", "", "", "", true);
	}

	/** Never includes the keystore password. */
	@Override
	public String toString() {
		return "TlsConfig[enabled=" + enabled + ", certFile=" + certFile + ", keyFile=" + keyFile
			+ ", keystoreFile=" + keystoreFile + ", keystorePassword=" + (keystorePassword.isEmpty() ? "" : "***")
			+ ", hsts=" + hsts + "]";
	}
}
