package com.crm.crm_backend.timeclock.domain;

import java.time.LocalDate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A company holiday: paid to everyone whose policy pays holidays, and added again each year when recurring. */
@Getter
@Setter
@Entity
@Table(name = "tc_holidays")
public class Holiday extends TcEntity {

	@Column(name = "holiday_date", nullable = false)
	private LocalDate holidayDate;

	@Column(nullable = false)
	private String name;

	/** How to find next year's date, for example US_THANKSGIVING or FIXED_12_25. */
	@Column(name = "rule_key")
	private String ruleKey;

	@Column(nullable = false)
	private boolean recurring = true;
}
