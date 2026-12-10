package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A planned social media post. */
@Getter
@Setter
@Entity
@Table(name = "mkt_social_posts")
public class MktSocialPost extends MktEntity {

	@Column(name = "body", columnDefinition = "TEXT")
	private String body;

	@Column(name = "networks")
	private String networks = "";

	@Column(name = "status")
	private String status = "DRAFT";

	@Column(name = "scheduled_for")
	private Instant scheduledFor;

	@Column(name = "posted_at")
	private Instant postedAt;

	@Column(name = "posted_url")
	private String postedUrl;

	@Column(name = "patient_photo_release")
	private boolean patientPhotoRelease;

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "created_by_name")
	private String createdByName;
}
