package com.crm.crm_backend.projects.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** End-of-shift handoff: open work summary with no patient details. */
@Getter
@Setter
@Entity
@Table(name = "pm_handovers")
public class PmHandover extends PmEntity {

	@Column(name = "from_user_id", nullable = false)
	private UUID fromUserId;

	@Column(name = "to_user_id")
	private UUID toUserId;

	@Column(name = "to_queue_id")
	private UUID toQueueId;

	@Column(name = "shift_date", nullable = false)
	private LocalDate shiftDate;

	@Column(nullable = false, columnDefinition = "TEXT")
	private String summary;

	@Column(name = "open_task_count", nullable = false)
	private int openTaskCount;

	@Column(columnDefinition = "TEXT")
	private String notes;

	@Column(name = "acknowledged_at")
	private Instant acknowledgedAt;

	@Column(name = "acknowledged_by_user_id")
	private UUID acknowledgedByUserId;
}
