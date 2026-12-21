package com.crm.crm_backend.crm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.DataInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.crm.application.FileGuard;
import com.crm.crm_backend.crm.application.ReferralPdf;
import com.crm.crm_backend.shared.security.FileCipher;

/** File encryption and the conversation with the virus scanner, without a server. */
class FileSafetyTest {

	private static final String KEY = "0123456789abcdef0123456789abcdef";

	@Test
	void encryptsAndRefusesChangesAndOtherKeys() {
		FileCipher cipher = new FileCipher(KEY);
		byte[] plain = "%PDF-1.4 hello".getBytes();
		byte[] stored = cipher.encrypt(plain);
		assertThat(new String(stored)).doesNotContain("hello");
		assertThat(cipher.encrypt(plain)).isNotEqualTo(stored);
		assertThat(cipher.decrypt(stored)).isEqualTo(plain);
		assertThat(cipher.decrypt(plain)).isEqualTo(plain);
		byte[] changed = stored.clone();
		changed[changed.length - 20] ^= 1;
		assertThatThrownBy(() -> cipher.decrypt(changed)).hasMessageContaining("damaged");
		assertThatThrownBy(() -> new FileCipher(KEY + "x").decrypt(stored)).hasMessageContaining("another FILE_ENCRYPTION_KEY");
		assertThatThrownBy(() -> new FileCipher("").decrypt(stored)).hasMessageContaining("another FILE_ENCRYPTION_KEY");
		assertThat(new FileCipher("").encrypt(plain)).isEqualTo(plain);
		assertThatThrownBy(() -> new FileCipher("short")).hasMessageContaining("32");
	}

	@Test
	void virusScannerDecides() throws Exception {
		assertThatCode(() -> scan("stream: OK")).doesNotThrowAnyException();
		assertThatThrownBy(() -> scan("stream: Eicar-Test-Signature FOUND")).hasMessageContaining("virus");
		assertThatThrownBy(() -> scan("INSTREAM size limit exceeded. ERROR")).hasMessageContaining("try again later");
		int closed;
		try (ServerSocket s = new ServerSocket(0)) {
			closed = s.getLocalPort();
		}
		assertThatThrownBy(() -> new FileGuard(new ReferralPdf(), "127.0.0.1", closed).scan(new byte[10])).hasMessageContaining("try again later");
		assertThatCode(() -> new FileGuard(new ReferralPdf(), "", 3310).scan(new byte[10])).doesNotThrowAnyException();
	}

	/** A stand-in for clamd: checks that the whole file arrives, then gives one answer. */
	private static void scan(String answer) throws Exception {
		byte[] file = new byte[150_000];
		Arrays.fill(file, (byte) 7);
		try (ServerSocket server = new ServerSocket(0)) {
			int[] got = { 0 };
			Thread t = new Thread(() -> {
				try (Socket s = server.accept()) {
					DataInputStream in = new DataInputStream(s.getInputStream());
					in.readNBytes(10);
					for (int n = in.readInt(); n > 0; n = in.readInt()) {
						got[0] += in.readNBytes(n).length;
					}
					s.getOutputStream().write((answer + "\0").getBytes());
				} catch (Exception ex) {
					got[0] = -1;
				}
			});
			t.start();
			try {
				new FileGuard(new ReferralPdf(), "127.0.0.1", server.getLocalPort()).scan(file);
			} finally {
				t.join(5000);
				assertThat(got[0]).isEqualTo(file.length);
			}
		}
	}
}
