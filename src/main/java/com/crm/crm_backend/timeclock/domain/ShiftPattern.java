package com.crm.crm_backend.timeclock.domain;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A repeating shift ("Mon–Fri 8:00–4:00, every week"). A job turns it into real shifts a few weeks ahead. */
@Getter
@Setter
@Entity
@Table(name = "tc_shift_patterns")
public class ShiftPattern extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	/** ISO day numbers, 1 = Monday … 7 = Sunday. */
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(nullable = false, columnDefinition = "jsonb")
	private List<Integer> weekdays = new ArrayList<>();

	@Column(name = "start_time", nullable = false)
	private LocalTime startTime;

	/** At or before the start time = the shift ends the next day. */
	@Column(name = "end_time", nullable = false)
	private LocalTime endTime;

	@Column(name = "every_weeks", nullable = false)
	private int everyWeeks = 1;

	@Column(name = "starts_on", nullable = false)
	private LocalDate startsOn;

	@Column(name = "ends_on")
	private LocalDate endsOn;

	@Column(columnDefinition = "TEXT")
	private String note;

	/** Shifts have been made up to and including this day. */
	@Column(name = "generated_until")
	private LocalDate generatedUntil;

	@Column(name = "created_by")
	private UUID createdBy;
}
