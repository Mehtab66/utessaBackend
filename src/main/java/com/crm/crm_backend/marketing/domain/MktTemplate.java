package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A reusable message. */
@Getter
@Setter
@Entity
@Table(name = "mkt_templates")
public class MktTemplate extends MktEntity {

	@Column(name = "name")
	private String name;

	@Column(name = "channel")
	private String channel;

	@Column(name = "purpose")
	private String purpose;

	@Column(name = "subject")
	private String subject;

	@Column(name = "body", columnDefinition = "TEXT")
	private String body;
}
