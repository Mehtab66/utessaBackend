package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A practice's pay period, overtime and rounding rules. */
@Getter
@Setter
@Entity
@Table(name = "tc_settings")
public class TcSettings {

	@Id
	@Column(name = "organization_id")
	private UUID organizationId;

	@Column(nullable = false)
	private String timezone = "America/New_York";

	@Column(name = "pay_period", nullable = false)
	private String payPeriod = "BIWEEKLY";

	@Column(name = "period_anchor", nullable = false)
	private LocalDate periodAnchor;

	@Column(name = "week_start", nullable = false)
	private String weekStart = "MONDAY";

	@Column(name = "daily_ot_hours")
	private BigDecimal dailyOtHours;

	@Column(name = "weekly_ot_hours")
	private BigDecimal weeklyOtHours = BigDecimal.valueOf(40);

	@Column(name = "rounding_minutes", nullable = false)
	private int roundingMinutes;

	@Column(name = "allow_manual_entries", nullable = false)
	private boolean allowManualEntries = true;

	@Column(name = "rest_break_minutes", nullable = false)
	private int restBreakMinutes = 10;

	@Column(name = "rest_break_paid", nullable = false)
	private boolean restBreakPaid = true;

	@Column(name = "meal_break_minutes", nullable = false)
	private int mealBreakMinutes = 30;

	/** Ask about a meal break at clock-out when the shift is longer than this; null = never ask. */
	@Column(name = "meal_break_after_hours")
	private BigDecimal mealBreakAfterHours = BigDecimal.valueOf(6);

	/** Close a forgotten shift after this many hours; null = never. */
	@Column(name = "auto_clock_out_hours")
	private BigDecimal autoClockOutHours = BigDecimal.valueOf(12);

	@Column(name = "ot_multiplier", nullable = false)
	private BigDecimal otMultiplier = new BigDecimal("1.5");

	@Column(name = "late_grace_minutes", nullable = false)
	private int lateGraceMinutes = 5;

	/** How early staff may clock in before a scheduled shift; null = any time. */
	@Column(name = "early_clock_in_minutes")
	private Integer earlyClockInMinutes;

	@Column(name = "track_balances", nullable = false)
	private boolean trackBalances;

	@Column(name = "pto_accrual_per_hours")
	private BigDecimal ptoAccrualPerHours;

	@Column(name = "pto_cap_hours")
	private BigDecimal ptoCapHours;

	@Column(name = "sick_accrual_per_hours")
	private BigDecimal sickAccrualPerHours = BigDecimal.valueOf(30);

	@Column(name = "sick_cap_hours")
	private BigDecimal sickCapHours = BigDecimal.valueOf(40);

	@Column(name = "email_alerts", nullable = false)
	private boolean emailAlerts = true;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	@PrePersist
	@PreUpdate
	void touch() {
		updatedAt = Instant.now();
	}
}
