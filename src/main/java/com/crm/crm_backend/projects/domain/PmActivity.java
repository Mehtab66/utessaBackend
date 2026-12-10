package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One line of history: who changed what on a task or project. */
@Getter
@Setter
@Entity
@Table(name = "pm_activity")
public class PmActivity extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(name = "task_id")
	private UUID taskId;

	@Column(name = "user_id")
	private UUID userId;

	@Column(nullable = false)
	private String text;
}
