package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Someone a task is given to (ASSIGNEE) or who follows it (WATCHER). */
@Getter
@Setter
@Entity
@Table(name = "pm_task_people")
public class PmTaskPerson extends PmEntity {

	public static final String ASSIGNEE = "ASSIGNEE";
	public static final String WATCHER = "WATCHER";

	@Column(name = "task_id", nullable = false)
	private UUID taskId;

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(nullable = false)
	private String kind;
}
