package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.util.List;

/** A point level and what it means, e.g. 5 points = "Written warning". */
public record AttendanceStep(BigDecimal points, String label) {

	public static final List<AttendanceStep> DEFAULTS = List.of(
			new AttendanceStep(BigDecimal.valueOf(3), "Coaching talk"),
			new AttendanceStep(BigDecimal.valueOf(5), "Written warning"),
			new AttendanceStep(BigDecimal.valueOf(7), "Final warning"));
}
