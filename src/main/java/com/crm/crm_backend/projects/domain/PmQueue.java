package com.crm.crm_backend.projects.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A role queue: unassigned work waiting for anyone in a practice role (or listed members). */
@Getter
@Setter
@Entity
@Table(name = "pm_queues")
public class PmQueue extends PmEntity {

	@Column(nullable = false)
	private String name;

	/** Practice role key (FRONT, CLINICAL, …) whose members can claim from this queue. */
	@Column(name = "role_key")
	private String roleKey;

	@Column(columnDefinition = "TEXT")
	private String description;

	@Column(nullable = false)
	private boolean active = true;

	@Column(nullable = false)
	private int position;
}
