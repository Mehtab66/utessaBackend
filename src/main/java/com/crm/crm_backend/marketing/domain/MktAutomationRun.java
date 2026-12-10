package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One automation result for one patient (one per run key). */
@Getter
@Setter
@Entity
@Table(name = "mkt_automation_runs")
public class MktAutomationRun extends MktEntity {

	@Column(name = "automation_id")
	private UUID automationId;

	@Column(name = "patient_id")
	private UUID patientId;

	@Column(name = "run_key")
	private String runKey;

	@Column(name = "send_id")
	private UUID sendId;

	@Column(name = "status")
	private String status;

	@Column(name = "skip_reason")
	private String skipReason;
}
