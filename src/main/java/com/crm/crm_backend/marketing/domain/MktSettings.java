package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** The practice's marketing settings: sender, physical address (CAN-SPAM), quiet hours, review link. */
@Getter
@Setter
@Entity
@Table(name = "mkt_settings")
public class MktSettings {

	@Id
	@Column(name = "organization_id")
	private UUID organizationId;

	@Column(name = "sender_name")
	private String senderName;

	@Column(name = "reply_to_email")
	private String replyToEmail;

	private String street;
	private String city;
	private String state;
	private String zip;

	@Column(nullable = false)
	private String timezone = "America/New_York";

	@Column(name = "quiet_start_hour", nullable = false)
	private int quietStartHour = 8;

	@Column(name = "quiet_end_hour", nullable = false)
	private int quietEndHour = 21;

	@Column(name = "review_url")
	private String reviewUrl;

	@Column(name = "sms_help_text")
	private String smsHelpText;

	@Column(name = "consent_text_sms", columnDefinition = "TEXT")
	private String consentTextSms;

	@Column(name = "consent_text_email", columnDefinition = "TEXT")
	private String consentTextEmail;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	@PrePersist
	void onCreate() {
		Instant now = Instant.now();
		createdAt = now;
		updatedAt = now;
	}

	@PreUpdate
	void onUpdate() {
		updatedAt = Instant.now();
	}

	/** One-line physical address, or null when any part is missing. */
	public String addressLine() {
		if (isBlank(street) || isBlank(city) || isBlank(state) || isBlank(zip)) {
			return null;
		}
		return street.trim() + ", " + city.trim() + ", " + state.trim() + " " + zip.trim();
	}

	private static boolean isBlank(String s) {
		return s == null || s.isBlank();
	}
}
