package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One audit trail entry. Rows are never changed. */
@Getter
@Setter
@Entity
@Table(name = "mkt_audit")
public class MktAudit extends MktEntity {

	@Column(name = "action")
	private String action;

	@Column(name = "entity_type")
	private String entityType;

	@Column(name = "entity_id")
	private UUID entityId;

	@Column(name = "patient_id")
	private UUID patientId;

	@Column(name = "detail", columnDefinition = "TEXT")
	private String detail;

	@Column(name = "actor_user_id")
	private UUID actorUserId;

	@Column(name = "actor_name")
	private String actorName;
}
