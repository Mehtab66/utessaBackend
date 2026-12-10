package com.crm.crm_backend.projects.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A task status (board column), shared by every project in the practice. */
@Getter
@Setter
@Entity
@Table(name = "pm_statuses")
public class PmStatus extends PmEntity {

	@Column(nullable = false)
	private String name;

	/** gray, blue, amber, green, red, ink, teal */
	@Column(nullable = false)
	private String tone = "gray";

	@Column(nullable = false)
	private int position;

	/** Tasks in this status count as finished. */
	@Column(name = "is_done", nullable = false)
	private boolean done;
}
