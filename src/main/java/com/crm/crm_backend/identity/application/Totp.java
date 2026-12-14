package com.crm.crm_backend.identity.application;

import java.nio.ByteBuffer;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Time-based one-time codes (RFC 6238: SHA-1, 6 digits, 30-second steps), as authenticator apps make them. */
public final class Totp {

	static final int STEP_SECONDS = 30;
	private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
	private static final SecureRandom RANDOM = new SecureRandom();

	private Totp() {
	}

	/** A new 160-bit key, in Base32 as authenticator apps expect it. */
	public static String newSecret() {
		byte[] key = new byte[20];
		RANDOM.nextBytes(key);
		return base32(key);
	}

	public static long step(long epochSeconds) {
		return Math.floorDiv(epochSeconds, STEP_SECONDS);
	}

	/** The 6-digit code for one 30-second step. */
	public static String code(String base32Secret, long step) {
		try {
			Mac mac = Mac.getInstance("HmacSHA1");
			mac.init(new SecretKeySpec(unbase32(base32Secret), "HmacSHA1"));
			byte[] h = mac.doFinal(ByteBuffer.allocate(8).putLong(step).array());
			int off = h[h.length - 1] & 0x0f;
			int bin = ((h[off] & 0x7f) << 24) | ((h[off + 1] & 0xff) << 16) | ((h[off + 2] & 0xff) << 8) | (h[off + 3] & 0xff);
			return String.format("%06d", bin % 1_000_000);
		} catch (Exception e) {
			throw new IllegalStateException("Could not make a code", e);
		}
	}

	/**
	 * The step a code matches, allowing one step of clock drift either way; -1 when it matches none.
	 * Steps at or before {@code lastUsed} are refused so a code can't be used twice.
	 */
	public static long match(String base32Secret, String code, long nowStep, long lastUsed) {
		if (code == null || !code.matches("\\d{6}")) {
			return -1;
		}
		for (long s = nowStep - 1; s <= nowStep + 1; s++) {
			if (s > lastUsed && constantEquals(code(base32Secret, s), code)) {
				return s;
			}
		}
		return -1;
	}

	static String base32(byte[] data) {
		StringBuilder sb = new StringBuilder();
		int buffer = 0;
		int bits = 0;
		for (byte b : data) {
			buffer = (buffer << 8) | (b & 0xff);
			bits += 8;
			while (bits >= 5) {
				sb.append(ALPHABET.charAt((buffer >>> (bits - 5)) & 31));
				bits -= 5;
			}
		}
		if (bits > 0) {
			sb.append(ALPHABET.charAt((buffer << (5 - bits)) & 31));
		}
		return sb.toString();
	}

	static byte[] unbase32(String s) {
		String clean = s.replaceAll("[\\s=-]", "").toUpperCase();
		ByteBuffer out = ByteBuffer.allocate(clean.length() * 5 / 8);
		int buffer = 0;
		int bits = 0;
		for (char c : clean.toCharArray()) {
			int v = ALPHABET.indexOf(c);
			if (v < 0) {
				throw new IllegalArgumentException("Not Base32");
			}
			buffer = (buffer << 5) | v;
			bits += 5;
			if (bits >= 8) {
				out.put((byte) (buffer >>> (bits - 8)));
				bits -= 8;
			}
		}
		return out.array();
	}

	private static boolean constantEquals(String a, String b) {
		return java.security.MessageDigest.isEqual(a.getBytes(), b.getBytes());
	}
}
