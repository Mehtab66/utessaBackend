package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A closed pay period: its timesheets are locked and the totals are kept as sent to payroll. */
@Getter
@Setter
@Entity
@Table(name = "tc_pay_periods")
public class PayPeriod extends TcEntity {

	@Column(name = "period_start", nullable = false)
	private LocalDate periodStart;

	@Column(name = "period_end", nullable = false)
	private LocalDate periodEnd;

	@Column(name = "closed_at", nullable = false)
	private Instant closedAt;

	@Column(name = "closed_by")
	private UUID closedBy;

	@Column(name = "closed_by_name")
	private String closedByName;

	@Column(name = "auto_closed", nullable = false)
	private boolean autoClosed;

	@Column(nullable = false)
	private int people;

	@Column(name = "regular_minutes", nullable = false)
	private long regularMinutes;

	@Column(name = "overtime_minutes", nullable = false)
	private long overtimeMinutes;

	@Column(name = "double_minutes", nullable = false)
	private long doubleMinutes;

	@Column(name = "pto_minutes", nullable = false)
	private long ptoMinutes;

	@Column(name = "gross_pay")
	private BigDecimal grossPay;

	@Column(name = "exported_at")
	private Instant exportedAt;
}
