package de.mcaseserver.web.http;

import de.mcaseserver.web.config.TlsConfig;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.util.Enumeration;
import java.util.HexFormat;
import javax.net.ssl.KeyManagerFactory;

/** Builds the server TLS context from PEM files or a PKCS#12 keystore (JDK provider, TLS 1.2/1.3 only). */
public final class TlsContexts {
	/** A built context plus the SHA-256 fingerprint of the leaf certificate (shown to admins for self-signed setups). */
	public record Loaded(SslContext context, String fingerprint) {
	}

	private TlsContexts() {
	}

	public static Loaded load(TlsConfig config, Path baseDir) throws IOException, GeneralSecurityException {
		SslContextBuilder builder;
		Certificate leaf;
		if (config.keystoreFile() != null && !config.keystoreFile().isEmpty()) {
			char[] password = config.keystorePassword() == null ? new char[0] : config.keystorePassword().toCharArray();
			KeyStore store = KeyStore.getInstance("PKCS12");
			try (InputStream in = Files.newInputStream(baseDir.resolve(config.keystoreFile()))) {
				store.load(in, password);
			}
			leaf = firstCertificate(store);
			KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
			kmf.init(store, password);
			builder = SslContextBuilder.forServer(kmf);
		} else {
			Path cert = baseDir.resolve(config.certFile());
			Path key = baseDir.resolve(config.keyFile());
			builder = SslContextBuilder.forServer(cert.toFile(), key.toFile());
			try (InputStream in = Files.newInputStream(cert)) {
				leaf = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in);
			}
		}
		SslContext context = builder.sslProvider(SslProvider.JDK).protocols("TLSv1.3", "TLSv1.2").build();
		return new Loaded(context, fingerprint(leaf));
	}

	private static Certificate firstCertificate(KeyStore store) throws GeneralSecurityException {
		Enumeration<String> aliases = store.aliases();
		while (aliases.hasMoreElements()) {
			String alias = aliases.nextElement();
			if (store.isKeyEntry(alias)) {
				Certificate certificate = store.getCertificate(alias);
				if (certificate != null) {
					return certificate;
				}
			}
		}
		throw new GeneralSecurityException("keystore contains no private key entry");
	}

	private static String fingerprint(Certificate certificate) throws GeneralSecurityException {
		byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
		return HexFormat.ofDelimiter(":").withUpperCase().formatHex(digest);
	}
}
