package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Pending or decided approval for an automation action. */
@Getter
@Setter
@Entity
@Table(name = "pm_approval_requests")
public class PmApprovalRequest extends PmEntity {

	@Column(name = "rule_id")
	private UUID ruleId;

	@Column(name = "task_id")
	private UUID taskId;

	@Column(name = "project_id")
	private UUID projectId;

	@Column(nullable = false)
	private String status = "PENDING";

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "payload_json", nullable = false, columnDefinition = "jsonb")
	private String payloadJson = "{}";

	@Column(name = "requested_by_user_id")
	private UUID requestedByUserId;

	@Column(name = "decided_by_user_id")
	private UUID decidedByUserId;

	@Column(name = "decided_at")
	private Instant decidedAt;

	@Column
	private String note;
}
