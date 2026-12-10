package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** An automation: one message (or review request) when a rule matches a lead or patient. */
@Getter
@Setter
@Entity
@Table(name = "mkt_automations")
public class MktAutomation extends MktEntity {

	@Column(name = "name")
	private String name;

	@Column(name = "trigger_type")
	private String triggerType;

	@Column(name = "trigger_days")
	private int triggerDays = 3;

	@Column(name = "action")
	private String action = "MESSAGE";

	@Column(name = "channel")
	private String channel;

	@Column(name = "purpose")
	private String purpose;

	@Column(name = "subject")
	private String subject;

	@Column(name = "body", columnDefinition = "TEXT")
	private String body = "";

	@Column(name = "active")
	private boolean active;

	@Column(name = "last_run_at")
	private Instant lastRunAt;

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "created_by_name")
	private String createdByName;
}
