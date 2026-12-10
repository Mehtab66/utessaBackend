package com.crm.crm_backend.marketing.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A saved list of leads/patients defined by filters (JSON). */
@Getter
@Setter
@Entity
@Table(name = "mkt_audiences")
public class MktAudience extends MktEntity {

	@Column(name = "name")
	private String name;

	@Column(name = "description")
	private String description;

	@Column(name = "filters", columnDefinition = "TEXT")
	private String filters = "{}";

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "created_by_name")
	private String createdByName;
}
