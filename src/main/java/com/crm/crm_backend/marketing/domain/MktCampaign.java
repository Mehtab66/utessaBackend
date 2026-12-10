package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** An email or text campaign to an audience. */
@Getter
@Setter
@Entity
@Table(name = "mkt_campaigns")
public class MktCampaign extends MktEntity {

	@Column(name = "name")
	private String name;

	@Column(name = "channel")
	private String channel;

	@Column(name = "purpose")
	private String purpose;

	@Column(name = "audience_id")
	private UUID audienceId;

	@Column(name = "subject")
	private String subject;

	@Column(name = "body", columnDefinition = "TEXT")
	private String body = "";

	@Column(name = "status")
	private String status = "DRAFT";

	@Column(name = "scheduled_at")
	private Instant scheduledAt;

	@Column(name = "sent_at")
	private Instant sentAt;

	@Column(name = "attribution_days")
	private int attributionDays = 30;

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "created_by_name")
	private String createdByName;
}
