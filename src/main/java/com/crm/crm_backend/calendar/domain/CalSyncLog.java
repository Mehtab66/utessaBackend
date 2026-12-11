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

/** One sync run. Holds counts and errors only, never event titles. */
@Getter
@Setter
@Entity
@Table(name = "cal_sync_log")
public class CalSyncLog extends BaseTenantEntity {

	@Id
	private UUID id;

	@Column(name = "connection_id")
	private UUID connectionId;

	@Column(name = "calendar_id")
	private UUID calendarId;

	@Column(nullable = false)
	private String direction = "IN";

	@Column(nullable = false)
	private String action;

	@Column(nullable = false)
	private String result;

	private int changed;

	private int removed;

	private String error;

	@Column(name = "duration_ms")
	private Integer durationMs;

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
