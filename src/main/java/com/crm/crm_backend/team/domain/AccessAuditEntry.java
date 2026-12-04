package com.crm.crm_backend.team.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One line of the practice's access history: who invited, changed or removed whom. */
@Getter
@Setter
@Entity
@Table(name = "access_audit")
public class AccessAuditEntry {

	@Id
	private UUID id;

	@Column(name = "organization_id", nullable = false, updatable = false)
	private UUID organizationId;

	@Column(name = "actor_user_id")
	private UUID actorUserId;

	@Column(name = "actor_name")
	private String actorName;

	@Column(name = "subject_user_id")
	private UUID subjectUserId;

	@Column(name = "subject_email")
	private String subjectEmail;

	@Column(nullable = false)
	private String action;

	@Column(columnDefinition = "TEXT")
	private String detail;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@PrePersist
	void onCreate() {
		if (id == null) {
			id = UUID.randomUUID();
		}
		createdAt = Instant.now();
	}
}
