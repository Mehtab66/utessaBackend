package com.crm.crm_backend.timeclock.domain;

import java.time.LocalTime;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A weekly time someone can't work. No times = the whole day. */
@Getter
@Setter
@Entity
@Table(name = "tc_availability")
public class Availability extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	/** 1 = Monday … 7 = Sunday. */
	@Column(nullable = false)
	private int weekday;

	@Column(name = "start_time")
	private LocalTime startTime;

	@Column(name = "end_time")
	private LocalTime endTime;

	@Column(columnDefinition = "TEXT")
	private String note;

	public boolean wholeDay() {
		return startTime == null || endTime == null;
	}
}
