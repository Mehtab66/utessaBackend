package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A practice's Projects settings: time zone and reminders. */
@Getter
@Setter
@Entity
@Table(name = "pm_settings")
public class PmSettings {

	@Id
	@Column(name = "organization_id")
	private UUID organizationId;

	@Column(nullable = false)
	private String timezone = "America/New_York";

	/** Due-soon and overdue reminders to the person a task is assigned to. */
	@Column(nullable = false)
	private boolean reminders = true;

	/** "Due soon" means due within this many days (1 = due tomorrow). */
	@Column(name = "due_soon_days", nullable = false)
	private int dueSoonDays = 1;

	@Column(name = "email_alerts", nullable = false)
	private boolean emailAlerts = true;

	@Column(name = "categories_seeded", nullable = false)
	private boolean categoriesSeeded;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	@PrePersist
	void onCreate() {
		createdAt = Instant.now();
		updatedAt = createdAt;
	}

	@PreUpdate
	void onUpdate() {
		updatedAt = Instant.now();
	}
}
