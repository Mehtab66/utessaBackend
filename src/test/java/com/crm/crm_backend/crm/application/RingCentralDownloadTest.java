package com.crm.crm_backend.crm.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.crm.crm_backend.crm.application.RingCentralClient.RcApiException;

class RingCentralDownloadTest {

	/** The access token must never leave for another host, whatever address a message contains. */
	@ParameterizedTest
	@ValueSource(strings = { "http://media.ringcentral.com/x", "https://example.com/x", "https://ringcentral.com.example.com/x",
			"https://evilringcentral.com/x", "https://media.ringcentral.com@example.com/x", "file:///etc/passwd", "not an address" })
	void refusesEveryOtherHost(String uri) {
		assertThatThrownBy(() -> new RingCentralClient(null).download("secret", uri, 10))
				.isInstanceOfSatisfying(RcApiException.class, ex -> assertThat(ex.status()).isEqualTo(400));
	}

	@Test
	void knowsFilesByTheirFirstBytes() {
		assertThat(ReferralPdf.typeOf("%PDF-1.4 hello".getBytes())).isEqualTo("application/pdf");
		assertThat(ReferralPdf.typeOf(new byte[] { 'I', 'I', 42, 0, 8, 0, 0, 0 })).isEqualTo("image/tiff");
		assertThat(ReferralPdf.typeOf(new byte[] { 'M', 'M', 0, 42, 0, 0, 0, 8 })).isEqualTo("image/tiff");
		assertThat(ReferralPdf.typeOf(new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0, 0, 0, 0, 0 })).isEqualTo("image/jpeg");
		assertThat(ReferralPdf.typeOf(new byte[] { (byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10 })).isEqualTo("image/png");
		assertThat(ReferralPdf.typeOf("<html></html>".getBytes())).isNull();
		assertThat(ReferralPdf.typeOf(null)).isNull();
	}
}
