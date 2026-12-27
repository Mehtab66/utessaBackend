package com.crm.crm_backend.shared.security;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts patient files in the database (AES-256-GCM). It needs its own key, FILE_ENCRYPTION_KEY. It never
 * falls back to the sign-in secret: changing that secret would then destroy every file. Without a key, files
 * are stored as they are. Files saved before the key was set still open.
 *
 * <pre>stored = "UTXF1" | key id (4) | iv (12) | encrypted file + tag</pre>
 */
@Component
public class FileCipher {

	private static final Logger log = LoggerFactory.getLogger(FileCipher.class);
	public static final byte[] MAGIC = "UTXF1".getBytes(StandardCharsets.US_ASCII);
	private static final int HEADER = MAGIC.length + 4;
	private static final int IV = 12;
	private static final SecureRandom RANDOM = new SecureRandom();

	private final SecretKeySpec key;
	private final byte[] keyId;

	public FileCipher(@Value("${app.file-encryption-key:}") String secret) {
		String s = secret == null ? "" : secret.trim();
		if (s.isEmpty()) {
			log.warn("FILE_ENCRYPTION_KEY is not set: referral, fax and Operations files are stored without encryption.");
			key = null;
			keyId = null;
			return;
		}
		if (s.length() < 32) {
			throw new IllegalStateException("FILE_ENCRYPTION_KEY must have at least 32 characters.");
		}
		key = new SecretKeySpec(sha256("utessa-file-enc:" + s), "AES");
		keyId = Arrays.copyOf(sha256("utessa-file-key-id:" + s), 4);
	}

	public boolean enabled() {
		return key != null;
	}

	public static boolean isEncrypted(byte[] data) {
		return data != null && data.length > HEADER + IV && Arrays.equals(data, 0, MAGIC.length, MAGIC, 0, MAGIC.length);
	}

	public byte[] encrypt(byte[] plain) {
		if (plain == null || key == null) {
			return plain;
		}
		try {
			byte[] header = ByteBuffer.allocate(HEADER).put(MAGIC).put(keyId).array();
			byte[] iv = new byte[IV];
			RANDOM.nextBytes(iv);
			Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
			c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
			c.updateAAD(header);
			byte[] body = c.doFinal(plain);
			return ByteBuffer.allocate(HEADER + IV + body.length).put(header).put(iv).put(body).array();
		} catch (GeneralSecurityException ex) {
			throw new IllegalStateException("Could not encrypt a file", ex);
		}
	}

	public byte[] decrypt(byte[] stored) {
		if (!isEncrypted(stored)) {
			return stored;
		}
		if (key == null || !Arrays.equals(stored, MAGIC.length, HEADER, keyId, 0, 4)) {
			throw new IllegalStateException("A file was encrypted with another FILE_ENCRYPTION_KEY. Put that key back to open it.");
		}
		try {
			Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
			c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, stored, HEADER, IV));
			c.updateAAD(stored, 0, HEADER);
			return c.doFinal(stored, HEADER + IV, stored.length - HEADER - IV);
		} catch (GeneralSecurityException ex) {
			throw new IllegalStateException("A stored file is damaged or was changed", ex);
		}
	}

	private static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		} catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
