package com.crm.crm_backend.projects.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** How long a matching task may stay open before warn / breach / escalate. */
@Getter
@Setter
@Entity
@Table(name = "pm_sla_policies")
public class PmSlaPolicy extends PmEntity {

	@Column(nullable = false)
	private String name;

	@Column(name = "match_priority")
	private String matchPriority;

	@Column(name = "match_clinical")
	private Boolean matchClinical;

	@Column(name = "complete_hours", nullable = false)
	private int completeHours;

	@Column(name = "warn_hours_before", nullable = false)
	private int warnHoursBefore = 2;

	@Column(name = "escalate_queue_id")
	private UUID escalateQueueId;

	@Column(name = "escalate_role_key")
	private String escalateRoleKey;

	@Column(nullable = false)
	private boolean active = true;

	@Column(nullable = false)
	private int position;
}
