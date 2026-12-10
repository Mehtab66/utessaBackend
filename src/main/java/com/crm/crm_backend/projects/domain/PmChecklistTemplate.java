package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A daily practice checklist (opening, closing, room turnover, …). */
@Getter
@Setter
@Entity
@Table(name = "pm_checklist_templates")
public class PmChecklistTemplate extends PmEntity {

	@Column(nullable = false)
	private String name;

	@Column(name = "location_id")
	private UUID locationId;

	@Column(nullable = false)
	private boolean active = true;

	@Column(nullable = false)
	private int position;
}
