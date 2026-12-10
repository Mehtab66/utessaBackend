package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Someone reached an attendance step. Kept as a record; open until their points fall below it again. */
@Getter
@Setter
@Entity
@Table(name = "tc_attendance_notices")
public class AttendanceNotice extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "step_points", nullable = false)
	private BigDecimal stepPoints;

	@Column(nullable = false, length = 100)
	private String label;

	@Column(name = "points_at", nullable = false)
	private BigDecimal pointsAt;

	@Column(name = "cleared_at")
	private Instant clearedAt;

	@Column(name = "acknowledged_at")
	private Instant acknowledgedAt;
}
