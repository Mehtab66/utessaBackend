package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One consent change for a patient, channel and purpose. Rows are never changed. */
@Getter
@Setter
@Entity
@Table(name = "mkt_consents")
public class MktConsent extends MktEntity {

	@Column(name = "patient_id")
	private UUID patientId;

	@Column(name = "channel")
	private String channel;

	@Column(name = "purpose")
	private String purpose;

	@Column(name = "status")
	private String status;

	@Column(name = "source")
	private String source;

	@Column(name = "contact")
	private String contact;

	@Column(name = "wording", columnDefinition = "TEXT")
	private String wording;

	@Column(name = "evidence", columnDefinition = "TEXT")
	private String evidence;

	@Column(name = "recorded_by")
	private UUID recordedBy;

	@Column(name = "recorded_by_name")
	private String recordedByName;
}
