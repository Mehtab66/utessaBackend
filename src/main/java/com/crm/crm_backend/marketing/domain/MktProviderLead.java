package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A referring provider the practice is reaching out to. */
@Getter
@Setter
@Entity
@Table(name = "mkt_provider_leads")
public class MktProviderLead extends MktEntity {

	@Column(name = "npi")
	private String npi;

	@Column(name = "name")
	private String name;

	@Column(name = "credential")
	private String credential;

	@Column(name = "specialty")
	private String specialty;

	@Column(name = "organization_name")
	private String organizationName;

	@Column(name = "phone")
	private String phone;

	@Column(name = "fax")
	private String fax;

	@Column(name = "email")
	private String email;

	@Column(name = "street")
	private String street;

	@Column(name = "city")
	private String city;

	@Column(name = "state")
	private String state;

	@Column(name = "zip")
	private String zip;

	@Column(name = "stage")
	private String stage = "NEW";

	@Column(name = "owner_user_id")
	private UUID ownerUserId;

	@Column(name = "owner_name")
	private String ownerName;

	@Column(name = "next_step")
	private String nextStep;

	@Column(name = "next_step_date")
	private LocalDate nextStepDate;

	@Column(name = "last_touch_at")
	private Instant lastTouchAt;

	@Column(name = "referral_partner_id")
	private UUID referralPartnerId;

	@Column(name = "notes", columnDefinition = "TEXT")
	private String notes;
}
