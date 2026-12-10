package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Practice-level "when this, do that" rule. */
@Getter
@Setter
@Entity
@Table(name = "pm_automation_rules")
public class PmAutomationRule extends PmEntity {

	@Column(nullable = false)
	private String name;

	@Column(nullable = false)
	private boolean active = true;

	@Column(name = "trigger_type", nullable = false)
	private String triggerType;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "trigger_json", nullable = false, columnDefinition = "jsonb")
	private String triggerJson = "{}";

	@Column(name = "action_type", nullable = false)
	private String actionType;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "action_json", nullable = false, columnDefinition = "jsonb")
	private String actionJson = "{}";

	@Column(name = "require_approval", nullable = false)
	private boolean requireApproval;

	@Column(nullable = false)
	private int position;

	@Column(name = "created_by_user_id")
	private UUID createdByUserId;
}
