package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A file, web link or document vault file on a task. */
@Getter
@Setter
@Entity
@Table(name = "pm_attachments")
public class PmAttachment extends PmEntity {

	@Column(name = "task_id", nullable = false)
	private UUID taskId;

	/** FILE, LINK, VAULT */
	@Column(nullable = false)
	private String kind;

	@Column(nullable = false)
	private String name;

	private String url;

	@Column(name = "content_type")
	private String contentType;

	@Column(name = "size_bytes")
	private Long sizeBytes;

	@Column(name = "vault_file_id")
	private UUID vaultFileId;

	@Column(name = "uploaded_by_user_id")
	private UUID uploadedByUserId;
}
