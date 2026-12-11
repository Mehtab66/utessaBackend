package com.crm.crm_backend.crm.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts third-party tokens at rest (AES-256-GCM) and signs short-lived values such as the
 * OAuth {@code state}. Keys are derived from the server's JWT secret, so nothing new has to be
 * configured; an optional {@code TOKEN_ENCRYPTION_KEY} takes over encryption when set.
 */
@Component
public class TokenCipher {

	private static final SecureRandom RANDOM = new SecureRandom();
	/** Key new values are encrypted with: the dedicated key when set, otherwise the JWT-derived one. */
	private final SecretKeySpec aesKey;
	/** The JWT-derived key, still tried when reading, so values saved before a dedicated key was set keep working. */
	private final SecretKeySpec legacyAesKey;
	private final SecretKeySpec macKey;

	public TokenCipher(String secret) {
		this(secret, "");
	}

	/**
	 * @param encryptionKey optional {@code TOKEN_ENCRYPTION_KEY}. When set, tokens no longer depend on the JWT
	 *                      secret, so rotating the JWT secret doesn't make stored tokens unreadable.
	 */
	@Autowired
	public TokenCipher(@Value("${app.jwt.secret}") String secret, @Value("${app.token-encryption-key:}") String encryptionKey) {
		this.legacyAesKey = new SecretKeySpec(sha256("utessa-token-enc:" + secret), "AES");
		this.macKey = new SecretKeySpec(sha256("utessa-token-mac:" + secret), "HmacSHA256");
		this.aesKey = encryptionKey == null || encryptionKey.isBlank()
				? legacyAesKey
				: new SecretKeySpec(sha256("utessa-token-enc-v2:" + encryptionKey.trim()), "AES");
	}

	private static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		} catch (Exception ex) {
			throw new IllegalStateException("Could not set up token encryption", ex);
		}
	}

	public String encrypt(String plain) {
		if (plain == null) {
			return null;
		}
		try {
			byte[] iv = new byte[12];
			RANDOM.nextBytes(iv);
			Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
			c.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(128, iv));
			byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
			byte[] out = new byte[iv.length + ct.length];
			System.arraycopy(iv, 0, out, 0, iv.length);
			System.arraycopy(ct, 0, out, iv.length, ct.length);
			return Base64.getEncoder().encodeToString(out);
		} catch (Exception ex) {
			throw new IllegalStateException("Could not encrypt token", ex);
		}
	}

	public String decrypt(String stored) {
		if (stored == null || stored.isBlank()) {
			return null;
		}
		byte[] all;
		try {
			all = Base64.getDecoder().decode(stored);
		} catch (IllegalArgumentException ex) {
			return null;
		}
		String plain = decryptWith(aesKey, all);
		if (plain == null && aesKey != legacyAesKey) {
			plain = decryptWith(legacyAesKey, all);
		}
		return plain;
	}

	private static String decryptWith(SecretKeySpec key, byte[] all) {
		if (all.length <= 12) {
			return null;
		}
		try {
			Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
			c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, all, 0, 12));
			return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
		} catch (Exception ex) {
			return null;
		}
	}

	/** Returns {@code payload.signature}, URL-safe. */
	public String sign(String payload) {
		String body = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
		return body + "." + mac(body);
	}

	/** Returns the payload when the signature matches, otherwise null. */
	public String verify(String signed) {
		if (signed == null) {
			return null;
		}
		int dot = signed.lastIndexOf('.');
		if (dot <= 0) {
			return null;
		}
		String body = signed.substring(0, dot);
		String sig = signed.substring(dot + 1);
		if (!MessageDigest.isEqual(sig.getBytes(StandardCharsets.UTF_8), mac(body).getBytes(StandardCharsets.UTF_8))) {
			return null;
		}
		try {
			return new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	private String mac(String body) {
		try {
			Mac m = Mac.getInstance("HmacSHA256");
			m.init(macKey);
			return Base64.getUrlEncoder().withoutPadding().encodeToString(m.doFinal(body.getBytes(StandardCharsets.UTF_8)));
		} catch (Exception ex) {
			throw new IllegalStateException("Could not sign value", ex);
		}
	}
}
