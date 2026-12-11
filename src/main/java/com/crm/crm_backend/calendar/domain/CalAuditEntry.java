package com.crm.crm_backend.calendar.domain;

import java.time.Instant;
import java.util.UUID;

import com.crm.crm_backend.shared.tenant.BaseTenantEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Read-only history: connects, disconnects and settings changes. */
@Getter
@Setter
@Entity
@Table(name = "cal_audit")
public class CalAuditEntry extends BaseTenantEntity {

	@Id
	private UUID id;

	@Column(name = "actor_user_id")
	private UUID actorUserId;

	@Column(name = "actor_name")
	private String actorName;

	@Column(name = "subject_user_id")
	private UUID subjectUserId;

	@Column(nullable = false)
	private String action;

	private String detail;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@PrePersist
	void onCreate() {
		assignTenant();
		if (id == null) {
			id = UUID.randomUUID();
		}
		createdAt = Instant.now();
	}
}
