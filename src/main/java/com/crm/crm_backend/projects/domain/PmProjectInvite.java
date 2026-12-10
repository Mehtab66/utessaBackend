package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Someone invited to a project by email who has not joined the practice yet. */
@Getter
@Setter
@Entity
@Table(name = "pm_project_invites")
public class PmProjectInvite extends PmEntity {

	@Column(name = "project_id", nullable = false)
	private UUID projectId;

	@Column(nullable = false)
	private String email;

	/** LEAD, EDITOR, MEMBER, VIEWER */
	@Column(nullable = false)
	private String role = "MEMBER";

	@Column(name = "invited_by_user_id")
	private UUID invitedByUserId;
}
