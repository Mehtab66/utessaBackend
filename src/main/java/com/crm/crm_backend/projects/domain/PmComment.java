package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A comment on a task. */
@Getter
@Setter
@Entity
@Table(name = "pm_comments")
public class PmComment extends PmEntity {

	@Column(name = "task_id", nullable = false)
	private UUID taskId;

	@Column(name = "author_user_id")
	private UUID authorUserId;

	@Column(nullable = false, columnDefinition = "TEXT")
	private String body;
}
