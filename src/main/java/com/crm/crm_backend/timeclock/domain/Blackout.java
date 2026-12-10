package com.crm.crm_backend.timeclock.domain;

import java.time.LocalDate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Days when vacation and personal time off can't be requested (busy season, audits, …). */
@Getter
@Setter
@Entity
@Table(name = "tc_blackouts")
public class Blackout extends TcEntity {

	@Column(name = "start_date", nullable = false)
	private LocalDate startDate;

	@Column(name = "end_date", nullable = false)
	private LocalDate endDate;

	@Column(nullable = false)
	private String name;
}
