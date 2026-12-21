package com.crm.crm_backend.crm.domain;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.shared.security.FileCipher;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/** A file column that is encrypted in the database and plain in Java. */
@Component
@Converter
public class EncryptedFile implements AttributeConverter<byte[], byte[]> {

	private final FileCipher cipher;

	public EncryptedFile(FileCipher cipher) {
		this.cipher = cipher;
	}

	@Override
	public byte[] convertToDatabaseColumn(byte[] plain) {
		return cipher.encrypt(plain);
	}

	@Override
	public byte[] convertToEntityAttribute(byte[] stored) {
		return cipher.decrypt(stored);
	}
}
