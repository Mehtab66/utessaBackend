package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * A task status (board column). When {@code projectId} is null it is a practice default;
 * otherwise it belongs only to that project's board.
 */
@Getter
@Setter
@Entity
@Table(name = "pm_statuses")
public class PmStatus extends PmEntity {

	@Column(name = "project_id")
	private UUID projectId;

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
