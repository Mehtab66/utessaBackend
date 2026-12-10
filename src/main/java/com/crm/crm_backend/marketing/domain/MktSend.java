package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One outbound marketing message to one person, with its result. */
@Getter
@Setter
@Entity
@Table(name = "mkt_sends")
public class MktSend extends MktEntity {

	@Column(name = "source_type")
	private String sourceType;

	@Column(name = "source_id")
	private UUID sourceId;

	@Column(name = "patient_id")
	private UUID patientId;

	@Column(name = "channel")
	private String channel;

	@Column(name = "purpose")
	private String purpose;

	@Column(name = "contact")
	private String contact;

	@Column(name = "status")
	private String status = "PENDING";

	@Column(name = "skip_reason")
	private String skipReason;

	@Column(name = "token")
	private String token;

	@Column(name = "subject")
	private String subject;

	@Column(name = "body", columnDefinition = "TEXT")
	private String body;

	@Column(name = "error")
	private String error;

	@Column(name = "phone_message_id")
	private UUID phoneMessageId;

	@Column(name = "send_after")
	private Instant sendAfter;

	@Column(name = "sent_at")
	private Instant sentAt;
}
