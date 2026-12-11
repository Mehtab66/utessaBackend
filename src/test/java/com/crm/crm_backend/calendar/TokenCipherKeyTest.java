package com.crm.crm_backend.calendar;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.crm.application.TokenCipher;

/** The optional TOKEN_ENCRYPTION_KEY: new values use it, values saved before it was set still open. */
class TokenCipherKeyTest {

	private static final String JWT = "unit-test-secret-0123456789abcdef0123456789abcdef";

	@Test
	void dedicatedKeyStillReadsOlderTokens() {
		TokenCipher legacy = new TokenCipher(JWT);
		TokenCipher dedicated = new TokenCipher(JWT, "separate-token-key-0123456789");
		String old = legacy.encrypt("refresh-1");

		assertThat(dedicated.decrypt(old)).isEqualTo("refresh-1");
		String fresh = dedicated.encrypt("refresh-2");
		assertThat(dedicated.decrypt(fresh)).isEqualTo("refresh-2");
		// New values no longer depend on the JWT secret alone.
		assertThat(legacy.decrypt(fresh)).isNull();
		assertThat(new TokenCipher("another-jwt-secret-0123456789abcdef0123456789", "separate-token-key-0123456789").decrypt(fresh))
				.isEqualTo("refresh-2");
	}

	@Test
	void garbageIsRejectedQuietly() {
		TokenCipher c = new TokenCipher(JWT, "k");
		assertThat(c.decrypt("not base64!")).isNull();
		assertThat(c.decrypt("AAAA")).isNull();
		assertThat(c.decrypt(null)).isNull();
	}
}
