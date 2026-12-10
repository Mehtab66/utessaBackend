package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A review request: private rating first, public review link for everyone. */
@Getter
@Setter
@Entity
@Table(name = "mkt_review_requests")
public class MktReviewRequest extends MktEntity {

	@Column(name = "patient_id")
	private UUID patientId;

	@Column(name = "appointment_id")
	private UUID appointmentId;

	@Column(name = "send_id")
	private UUID sendId;

	@Column(name = "channel")
	private String channel;

	@Column(name = "token")
	private String token;

	@Column(name = "status")
	private String status;

	@Column(name = "skip_reason")
	private String skipReason;

	@Column(name = "rating")
	private Integer rating;

	@Column(name = "feedback", columnDefinition = "TEXT")
	private String feedback;

	@Column(name = "rated_at")
	private Instant ratedAt;

	@Column(name = "clicked_review_at")
	private Instant clickedReviewAt;

	@Column(name = "follow_up")
	private String followUp = "NONE";

	@Column(name = "follow_up_note", columnDefinition = "TEXT")
	private String followUpNote;

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "created_by_name")
	private String createdByName;
}
