package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A person on a project, with their role in it. */
@Getter
@Setter
@Entity
@Table(name = "pm_project_members")
public class PmProjectMember extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	/** LEAD, EDITOR, MEMBER, VIEWER */
	@Column(nullable = false)
	private String role = "MEMBER";
}
