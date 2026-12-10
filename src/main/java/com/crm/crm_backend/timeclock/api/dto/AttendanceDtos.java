package com.crm.crm_backend.timeclock.api.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.crm.crm_backend.timeclock.domain.AttendanceStep;

/** Phase 4: attendance points. */
public final class AttendanceDtos {

	private AttendanceDtos() {
	}

	public record EventView(
			UUID id,
			UUID userId,
			String userName,
			LocalDate date,
			String kind,                // LATE | LEFT_EARLY | NO_SHOW | MISSED_PUNCH | MANUAL | EARN_BACK
			BigDecimal points,
			Integer minutes,
			String note,
			boolean automatic,
			String createdByName,
			boolean excused,
			String excusedByName,
			Instant excusedAt,
			String excuseNote,
			boolean counts,             // still counts toward their points today
			LocalDate expiresOn,
			boolean canExcuse
	) {
	}

	public record NoticeView(
			UUID id,
			UUID userId,
			String userName,
			BigDecimal stepPoints,
			String label,
			BigDecimal pointsAt,
			Instant createdAt,
			Instant clearedAt,
			Instant acknowledgedAt,
			boolean canAcknowledge
	) {
	}

	public record PersonView(
			UUID userId,
			String name,
			boolean enabled,
			BigDecimal points,
			String currentStep,         // highest step reached, null = none
			AttendanceStep nextStep,    // the next step up, null = none
			LocalDate nextEarnBackOn,   // when a point comes back if nothing else happens; null = none due
			List<EventView> events,
			List<NoticeView> notices,
			List<AttendanceStep> steps,
			int expireDays,
			boolean canManage
	) {
	}

	public record TeamRow(
			UUID userId,
			String name,
			String roleName,
			BigDecimal points,
			String currentStep,
			int late,
			int leftEarly,
			int noShow,
			int missedPunch,
			LocalDate lastEventOn,
			boolean unacknowledged      // reached a step and hasn't acknowledged it
	) {
	}

	public record TeamView(boolean enabled, List<AttendanceStep> steps, int expireDays, List<TeamRow> rows, List<EventView> recent) {
	}

	public record ManualRequest(UUID userId, LocalDate date, BigDecimal points, String note) {
	}

	public record ExcuseRequest(String note) {
	}

	public record AttendanceRulesView(
			boolean enabled,
			LocalDate since,
			int lateGraceMinutes,
			BigDecimal latePoints,
			BigDecimal leftEarlyPoints,
			BigDecimal noShowPoints,
			BigDecimal missedPunchPoints,
			int pointsExpireDays,
			Integer earnBackDays,
			BigDecimal earnBackPoints,
			boolean tellStaff,
			List<AttendanceStep> steps
	) {
	}

	public record AttendanceRulesRequest(
			Boolean enabled,
			BigDecimal latePoints,
			BigDecimal leftEarlyPoints,
			BigDecimal noShowPoints,
			BigDecimal missedPunchPoints,
			Integer pointsExpireDays,
			Integer earnBackDays,
			BigDecimal earnBackPoints,
			Boolean tellStaff,
			List<AttendanceStep> steps
	) {
	}
}
