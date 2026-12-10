package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A phone or email that must not get messages (opted out). */
@Getter
@Setter
@Entity
@Table(name = "mkt_suppressions")
public class MktSuppression extends MktEntity {

	@Column(name = "channel")
	private String channel;

	@Column(name = "contact")
	private String contact;

	@Column(name = "scope")
	private String scope = "ALL";

	@Column(name = "reason")
	private String reason;

	@Column(name = "source")
	private String source;

	@Column(name = "patient_id")
	private UUID patientId;

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "created_by_name")
	private String createdByName;
}
