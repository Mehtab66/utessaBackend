package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** The bytes of an uploaded task attachment, kept apart so lists never load them. */
@Getter
@Setter
@Entity
@Table(name = "pm_attachment_blobs")
public class PmAttachmentBlob {

	@Id
	@Column(name = "attachment_id")
	private UUID attachmentId;

	@JdbcTypeCode(SqlTypes.VARBINARY)
	@Column(nullable = false, columnDefinition = "bytea")
	private byte[] data;
}
