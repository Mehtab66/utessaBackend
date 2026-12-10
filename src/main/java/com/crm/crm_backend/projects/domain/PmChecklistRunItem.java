package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "pm_checklist_run_items")
public class PmChecklistRunItem extends PmEntity {

	@Column(name = "run_id", nullable = false)
	private UUID runId;

	@Column(nullable = false)
	private String text;

	@Column(name = "requires_sign_off", nullable = false)
	private boolean requiresSignOff;

	@Column(nullable = false)
	private boolean done;

	@Column(name = "signed_off_by_user_id")
	private UUID signedOffByUserId;

	@Column(name = "signed_off_at")
	private Instant signedOffAt;

	@Column(nullable = false)
	private int position;
}
