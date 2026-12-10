package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Finish-to-start (default) dependency between two tasks in the same project. */
@Getter
@Setter
@Entity
@Table(name = "pm_task_deps")
public class PmTaskDep extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(name = "predecessor_id", nullable = false)
	private UUID predecessorId;

	@Column(name = "successor_id", nullable = false)
	private UUID successorId;

	/** FS, SS, FF, SF */
	@Column(nullable = false)
	private String kind = "FS";
}
