package com.crm.crm_backend.timeclock.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A person placed on a time off policy by hand, instead of the automatic match. */
@Getter
@Setter
@Entity
@Table(name = "tc_policy_assignments")
public class PolicyAssignment extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "policy_id", nullable = false)
	private UUID policyId;

	@Column(name = "created_by")
	private UUID createdBy;
}
