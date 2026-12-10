package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * A time off policy: how PTO and sick time are earned, capped and carried over, and how company holidays
 * are paid. People are placed on a policy automatically (by employment type, then role, then the default).
 */
@Getter
@Setter
@Entity
@Table(name = "tc_pto_policies")
public class PtoPolicy extends TcEntity {

	public static final String NONE = "NONE";
	public static final String PER_HOUR = "PER_HOUR";
	public static final String PER_PERIOD = "PER_PERIOD";
	public static final String YEARLY = "YEARLY";
	public static final List<String> METHODS = List.of(NONE, PER_HOUR, PER_PERIOD, YEARLY);

	public static final String JAN1 = "JAN1";
	public static final String HIRE_DATE = "HIRE_DATE";

	/** A higher earning rate after some years of service. */
	public record Tier(int afterYears, BigDecimal rate) {
	}

	@Column(nullable = false)
	private String name;

	@Column(name = "is_default", nullable = false)
	private boolean defaultPolicy;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "employment_types", nullable = false, columnDefinition = "jsonb")
	private List<String> employmentTypes = new ArrayList<>();

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "role_keys", nullable = false, columnDefinition = "jsonb")
	private List<String> roleKeys = new ArrayList<>();

	@Column(name = "sort_order", nullable = false)
	private int sortOrder;

	@Column(name = "year_start", nullable = false)
	private String yearStart = JAN1;

	@Column(name = "pto_method", nullable = false)
	private String ptoMethod = NONE;

	@Column(name = "pto_rate")
	private BigDecimal ptoRate;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "pto_tiers", nullable = false, columnDefinition = "jsonb")
	private List<Tier> ptoTiers = new ArrayList<>();

	@Column(name = "pto_cap")
	private BigDecimal ptoCap;

	@Column(name = "pto_carryover")
	private BigDecimal ptoCarryover;

	@Column(name = "pto_waiting_days", nullable = false)
	private int ptoWaitingDays;

	@Column(name = "sick_method", nullable = false)
	private String sickMethod = NONE;

	@Column(name = "sick_rate")
	private BigDecimal sickRate;

	@Column(name = "sick_cap")
	private BigDecimal sickCap;

	@Column(name = "sick_carryover")
	private BigDecimal sickCarryover;

	@Column(name = "sick_waiting_days", nullable = false)
	private int sickWaitingDays;

	@Column(name = "prorate_first_year", nullable = false)
	private boolean prorateFirstYear = true;

	@Column(name = "holiday_hours", nullable = false)
	private BigDecimal holidayHours = BigDecimal.valueOf(8);

	@Column(name = "holiday_work_multiplier")
	private BigDecimal holidayWorkMultiplier;

	/* ── Per bank ───────────────────────────────────────────────────── */

	public String method(String bank) {
		return BalanceEntry.SICK.equals(bank) ? sickMethod : ptoMethod;
	}

	public BigDecimal rate(String bank) {
		return BalanceEntry.SICK.equals(bank) ? sickRate : ptoRate;
	}

	public BigDecimal cap(String bank) {
		return BalanceEntry.SICK.equals(bank) ? sickCap : ptoCap;
	}

	public BigDecimal carryover(String bank) {
		return BalanceEntry.SICK.equals(bank) ? sickCarryover : ptoCarryover;
	}

	public int waitingDays(String bank) {
		return BalanceEntry.SICK.equals(bank) ? sickWaitingDays : ptoWaitingDays;
	}

	public List<Tier> tiers(String bank) {
		return BalanceEntry.SICK.equals(bank) || ptoTiers == null ? List.of() : ptoTiers;
	}

	public boolean earns(String bank) {
		String m = method(bank);
		BigDecimal r = rate(bank);
		return m != null && !NONE.equals(m) && r != null && r.signum() > 0;
	}
}
