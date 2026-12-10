package com.crm.crm_backend.timeclock.api.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Time off policies, company holidays, blackout dates, time off rules and the team calendar. */
public final class TimeOffDtos {

	private TimeOffDtos() {
	}

	/* ── Policies ───────────────────────────────────────────────────── */

	public record TierView(int afterYears, BigDecimal rate) {
	}

	public record PolicyView(UUID id, String name, boolean isDefault, List<String> employmentTypes, List<String> roleKeys, int sortOrder,
			String yearStart, String ptoMethod, BigDecimal ptoRate, List<TierView> ptoTiers, BigDecimal ptoCap, BigDecimal ptoCarryover,
			int ptoWaitingDays, String sickMethod, BigDecimal sickRate, BigDecimal sickCap, BigDecimal sickCarryover, int sickWaitingDays,
			boolean prorateFirstYear, BigDecimal holidayHours, BigDecimal holidayWorkMultiplier, int people) {
	}

	public record PolicyRequest(String name, Boolean isDefault, List<String> employmentTypes, List<String> roleKeys, Integer sortOrder,
			String yearStart, String ptoMethod, BigDecimal ptoRate, List<TierView> ptoTiers, BigDecimal ptoCap, BigDecimal ptoCarryover,
			Integer ptoWaitingDays, String sickMethod, BigDecimal sickRate, BigDecimal sickCap, BigDecimal sickCarryover,
			Integer sickWaitingDays, Boolean prorateFirstYear, BigDecimal holidayHours, BigDecimal holidayWorkMultiplier) {
	}

	/** Who is on which policy, and why. {@code source}: MANUAL, EMPLOYMENT_TYPE, ROLE or DEFAULT. */
	public record PersonPolicy(UUID userId, String name, String roleName, String roleKey, String employmentType, LocalDate hireDate,
			UUID policyId, String policyName, String source) {
	}

	public record RoleOption(String key, String name) {
	}

	public record PoliciesView(List<PolicyView> policies, List<PersonPolicy> people, List<String> employmentTypes, List<RoleOption> roles,
			boolean canEdit) {
	}

	public record AssignRequest(UUID userId, UUID policyId) {
	}

	/* ── Holidays and blackouts ─────────────────────────────────────── */

	public record HolidayView(UUID id, LocalDate date, String name, String ruleKey, boolean recurring) {
	}

	public record HolidayRequest(String name, LocalDate date, Boolean recurring) {
	}

	public record PresetView(String key, String name, LocalDate date, boolean common, boolean added) {
	}

	public record HolidaysView(int year, List<HolidayView> holidays, List<PresetView> presets, boolean canEdit) {
	}

	public record PresetRequest(Integer year, List<String> keys) {
	}

	public record BlackoutView(UUID id, LocalDate startDate, LocalDate endDate, String name) {
	}

	public record BlackoutRequest(String name, LocalDate startDate, LocalDate endDate) {
	}

	/* ── Rules ──────────────────────────────────────────────────────── */

	public record RulesView(boolean autoApprove, Integer maxOffPerDay, Integer minNoticeDays, boolean removeShifts, boolean trackBalances,
			List<BlackoutView> blackouts, boolean canEdit) {
	}

	public record RulesRequest(Boolean autoApprove, Integer maxOffPerDay, Integer minNoticeDays, Boolean removeShifts,
			Boolean trackBalances) {
	}

	/* ── Calendar ───────────────────────────────────────────────────── */

	/** One request on the calendar. Staff see only their own requests; managers see everyone's. */
	public record CalendarItem(UUID id, UUID userId, String name, String type, String status, LocalDate startDate, LocalDate endDate,
			BigDecimal hours) {
	}

	/** {@code offCount}: people with approved time off each day (everyone, also for staff). */
	public record CalendarView(LocalDate from, LocalDate to, Integer maxOffPerDay, List<HolidayView> holidays, List<BlackoutView> blackouts,
			List<CalendarItem> items, Map<LocalDate, Integer> offCount, boolean team) {
	}
}
