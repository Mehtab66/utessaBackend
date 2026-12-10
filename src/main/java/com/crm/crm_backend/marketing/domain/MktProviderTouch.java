package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A call, email, visit or note logged on a provider lead. */
@Getter
@Setter
@Entity
@Table(name = "mkt_provider_touches")
public class MktProviderTouch extends MktEntity {

	@Column(name = "lead_id")
	private UUID leadId;

	@Column(name = "kind")
	private String kind;

	@Column(name = "note", columnDefinition = "TEXT")
	private String note;

	@Column(name = "actor_user_id")
	private UUID actorUserId;

	@Column(name = "actor_name")
	private String actorName;
}
