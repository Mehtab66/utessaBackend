package com.crm.crm_backend.operations.domain;

import java.util.UUID;

import com.crm.crm_backend.crm.domain.EncryptedFile;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "ops_file_blobs")
/** The bytes of one Operations file, encrypted in the database. */
public class OpsFileBlob {

	@Id
	@Column(name = "file_id")
	private UUID fileId;

	@Convert(converter = EncryptedFile.class)
	@Column(nullable = false, columnDefinition = "bytea")
	private byte[] data;
}
